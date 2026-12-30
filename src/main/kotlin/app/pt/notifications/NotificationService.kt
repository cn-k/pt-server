package app.pt.notifications

import app.pt.api.badRequest
import app.pt.db.generated.Tables.NOTIFICATION_OUTBOX
import app.pt.db.generated.Tables.PUSH_TOKENS
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.TRAINER_SETTINGS
import app.pt.db.generated.Tables.USERS
import app.pt.sessions.SessionRules
import app.pt.users.User
import org.jooq.Condition
import org.jooq.DSLContext
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

data class PushTokenRequest(val token: String?, val platform: String? = null)

/** Hocanın bildirim ayarları (kendi dersleri ve öğrencilerinin paketleri için). */
data class NotificationSettings(
    /** evening: dersten önceki akşam `eveningHour`'da; hours: dersten `hoursBefore` saat önce; off: hatırlatma yok. */
    val reminderMode: String,
    val eveningHour: Int,
    val hoursBefore: Int,
    /** Kalan hak bu sayıya düşünce haber verilir; 0 = sadece hak bitince. */
    val lowCreditThreshold: Int,
)

data class UpdateNotificationSettingsRequest(
    val reminderMode: String? = null,
    val eveningHour: Int? = null,
    val hoursBefore: Int? = null,
    val lowCreditThreshold: Int? = null,
)

/** Bildirim listesinin satırı; dokununca açılacak yer en fazla bir kimlikle belirtilir. */
data class NotificationView(
    val id: UUID,
    val title: String,
    val body: String,
    val createdAt: OffsetDateTime,
    val read: Boolean,
    val sessionId: UUID?,
    val classId: UUID?,
    val parqRelationshipId: UUID?,
    /** Beslenme hedefi: hocada öğrencinin beslenme ekranı, öğrencide kendi Beslenme ekranı açılır. */
    val nutritionRelationshipId: UUID?,
)

data class UnreadCount(val count: Int)

/** until: listede görülen en yeni bildirimin zamanı; ondan sonra gelenler okunmamış kalır. */
data class ReadNotificationsRequest(val until: OffsetDateTime?, val profile: String? = null)

/**
 * Push bildirimleri. Olaylar bildirimi işlem içinde `enqueue` ile kuyruğa yazar; arka plandaki iş (`Jobs`)
 * kuyruğu Expo'ya gönderir. Böylece Expo'ya ulaşılamasa da ders işlemleri bozulmaz, bildirim kaybolmaz.
 */
class NotificationService(
    private val dsl: DSLContext,
    private val sender: PushSender,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(NotificationService::class.java)

    /** Cihazın bildirim adresini kaydeder; adres başka hesaba aitse bu hesaba geçer. */
    fun registerToken(me: User, body: PushTokenRequest) {
        val token = validToken(body.token)
        val now = OffsetDateTime.now(clock)
        dsl.insertInto(PUSH_TOKENS)
            .set(PUSH_TOKENS.TOKEN, token)
            .set(PUSH_TOKENS.USER_ID, me.id)
            .set(PUSH_TOKENS.PLATFORM, body.platform?.take(20))
            .set(PUSH_TOKENS.LAST_SEEN_AT, now)
            .onConflict(PUSH_TOKENS.TOKEN)
            .doUpdate()
            .set(PUSH_TOKENS.USER_ID, me.id)
            .set(PUSH_TOKENS.PLATFORM, body.platform?.take(20))
            .set(PUSH_TOKENS.LAST_SEEN_AT, now)
            .execute()
    }

    /** Çıkış yapılınca cihaz bu hesaba bildirim almasın. */
    fun removeToken(me: User, body: PushTokenRequest) {
        val token = validToken(body.token)
        dsl.deleteFrom(PUSH_TOKENS).where(PUSH_TOKENS.TOKEN.eq(token)).and(PUSH_TOKENS.USER_ID.eq(me.id)).execute()
    }

    /**
     * Son 30 günün bildirimleri, en yeni üstte. `profile` ("manager" / "trainer") yönetici hesabının iki profilini ayırır;
     * verilmezse hepsi.
     */
    fun list(me: User, profile: String?): List<NotificationView> {
        val rows = dsl.selectFrom(NOTIFICATION_OUTBOX)
            .where(listed(me, profile))
            .orderBy(NOTIFICATION_OUTBOX.CREATED_AT.desc(), NOTIFICATION_OUTBOX.ID)
            .limit(LIST_LIMIT)
            .fetch()
        val classIds = classIdsAmong(rows.mapNotNull { it.sessionId })
        return rows.map {
            NotificationView(
                id = it.id, title = it.title, body = it.body, createdAt = it.createdAt, read = it.readAt != null,
                sessionId = it.sessionId?.takeIf { id -> id !in classIds },
                classId = it.sessionId?.takeIf { id -> id in classIds },
                parqRelationshipId = it.relationshipId,
                nutritionRelationshipId = it.nutritionRelationshipId,
            )
        }
    }

    fun unread(me: User, profile: String?) =
        UnreadCount(dsl.fetchCount(NOTIFICATION_OUTBOX, listed(me, profile).and(NOTIFICATION_OUTBOX.READ_AT.isNull)))

    fun markRead(me: User, body: ReadNotificationsRequest) {
        val until = body.until ?: throw badRequest("invalid_until", "Zaman gerekli")
        dsl.update(NOTIFICATION_OUTBOX)
            .set(NOTIFICATION_OUTBOX.READ_AT, OffsetDateTime.now(clock))
            .where(listed(me, body.profile))
            .and(NOTIFICATION_OUTBOX.READ_AT.isNull)
            .and(NOTIFICATION_OUTBOX.CREATED_AT.le(until))
            .execute()
    }

    private fun listed(me: User, profile: String?): Condition {
        val mine = NOTIFICATION_OUTBOX.USER_ID.eq(me.id)
            .and(NOTIFICATION_OUTBOX.CREATED_AT.gt(OffsetDateTime.now(clock).minusDays(LIST_DAYS)))
        return when (profile) {
            null -> mine
            "manager" -> mine.and(NOTIFICATION_OUTBOX.FOR_MANAGER.isTrue)
            "trainer" -> mine.and(NOTIFICATION_OUTBOX.FOR_MANAGER.isFalse)
            else -> throw badRequest("invalid_profile", "Profil 'manager' veya 'trainer' olmalı")
        }
    }

    /** Açık ders kendi ekranında açılır. */
    private fun classIdsAmong(sessionIds: Collection<UUID>): Set<UUID> =
        dsl.select(SESSIONS.ID).from(SESSIONS)
            .where(SESSIONS.ID.`in`(sessionIds.distinct())).and(SESSIONS.CAPACITY.isNotNull)
            .fetchSet(SESSIONS.ID).filterNotNull().toSet()

    fun settings(trainerId: UUID, tx: DSLContext = dsl): NotificationSettings = settingsOf(tx, trainerId)

    fun updateSettings(me: User, body: UpdateNotificationSettingsRequest): NotificationSettings {
        val current = settings(me.id)
        val next = NotificationSettings(
            reminderMode = body.reminderMode ?: current.reminderMode,
            eveningHour = body.eveningHour ?: current.eveningHour,
            hoursBefore = body.hoursBefore ?: current.hoursBefore,
            lowCreditThreshold = body.lowCreditThreshold ?: current.lowCreditThreshold,
        )
        if (next.reminderMode !in REMINDER_MODES) throw badRequest("invalid_reminder_mode", "Hatırlatma türü geçersiz")
        if (next.eveningHour !in 0..23) throw badRequest("invalid_evening_hour", "Saat 0 ile 23 arasında olmalı")
        if (next.hoursBefore !in 1..24) throw badRequest("invalid_hours_before", "Hatırlatma 1 ile 24 saat önce olmalı")
        if (next.lowCreditThreshold !in 0..10) throw badRequest("invalid_threshold", "Paket uyarısı 0 ile 10 hak arasında olmalı")
        dsl.insertInto(TRAINER_SETTINGS)
            .set(TRAINER_SETTINGS.TRAINER_ID, me.id)
            .set(TRAINER_SETTINGS.REMINDER_MODE, next.reminderMode)
            .set(TRAINER_SETTINGS.REMINDER_EVENING_HOUR, next.eveningHour)
            .set(TRAINER_SETTINGS.REMINDER_HOURS_BEFORE, next.hoursBefore)
            .set(TRAINER_SETTINGS.LOW_CREDIT_THRESHOLD, next.lowCreditThreshold)
            .onConflict(TRAINER_SETTINGS.TRAINER_ID)
            .doUpdate()
            .set(TRAINER_SETTINGS.REMINDER_MODE, next.reminderMode)
            .set(TRAINER_SETTINGS.REMINDER_EVENING_HOUR, next.eveningHour)
            .set(TRAINER_SETTINGS.REMINDER_HOURS_BEFORE, next.hoursBefore)
            .set(TRAINER_SETTINGS.LOW_CREDIT_THRESHOLD, next.lowCreditThreshold)
            .execute()
        return next
    }

    /**
     * Hatırlatma zamanı gelmiş planlı dersler için iki tarafa bir kez hatırlatma yazar. Zamanı dersin hocasının ayarı belirler
     * (varsayılan: önceki akşam 22:00). Zamanı geçtikten sonra kabul edilen ders için hatırlatma hemen gider.
     */
    fun enqueueReminders(): Int {
        val now = OffsetDateTime.now(clock)
        return dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            val upcoming = tx.selectFrom(SESSIONS)
                .where(SESSIONS.STATUS.eq("scheduled"))
                .and(SESSIONS.REMINDER_SENT_AT.isNull)
                .and(SESSIONS.STARTS_AT.gt(now))
                .and(SESSIONS.STARTS_AT.le(now.plusHours(LOOKAHEAD_HOURS)))
                .forUpdate().skipLocked()
                .fetch()
            val settingsByTrainer = upcoming.map { it.trainerId }.distinct().associateWith { settings(it, tx) }
            var count = 0
            upcoming.forEach { s ->
                val st = settingsByTrainer.getValue(s.trainerId)
                val own = reminderTime(st, s.startsAt)
                // Hocanın hatırlatmayı kapatması yalnızca kendi öğrencilerini etkiler; salon dersinin üyelerine varsayılan saatte gider.
                val remindAt = own ?: (if (s.capacity != null) reminderTime(DEFAULT_SETTINGS, s.startsAt) else null) ?: return@forEach
                if (now.isBefore(remindAt)) return@forEach
                val students = studentIdsOf(tx, s.id)
                val names = namesOf(tx, students + s.trainerId)
                val start = s.startsAt.atZoneSameInstant(SessionRules.ZONE)
                val tomorrow = start.toLocalDate() == now.atZoneSameInstant(SessionRules.ZONE).toLocalDate().plusDays(1)
                val title = if (tomorrow) "Yarın dersin var" else "Dersin ${start.format(HOUR)}'da"
                val time = if (tomorrow) "${start.format(HOUR)} · " else ""
                // Açık derste katılanların adı yerine ders adı ve sayı yazılır.
                val forTrainer = s.title?.let { "$it · ${students.size} kişi" } ?: students.joinToString { names[it] ?: "Öğrenci" }
                val forStudent = listOfNotNull(s.title, names[s.trainerId] ?: "Hocan").joinToString(" · ")
                if (own != null) enqueue(tx, s.trainerId, title, time + forTrainer, s.id)
                students.forEach { enqueue(tx, it, title, time + forStudent, s.id) }
                tx.update(SESSIONS).set(SESSIONS.REMINDER_SENT_AT, now).where(SESSIONS.ID.eq(s.id)).execute()
                count++
            }
            count
        }
    }

    /** Kuyruktaki bildirimleri gönderir. Gönderilen sayısını döner. */
    fun sendPending(limit: Int = 100): Int {
        val pending = dsl.selectFrom(NOTIFICATION_OUTBOX)
            .where(NOTIFICATION_OUTBOX.SENT_AT.isNull)
            .and(NOTIFICATION_OUTBOX.ATTEMPTS.lt(MAX_ATTEMPTS))
            .orderBy(NOTIFICATION_OUTBOX.CREATED_AT)
            .limit(limit)
            .fetch()
        if (pending.isEmpty()) return 0
        val tokens = dsl.selectFrom(PUSH_TOKENS)
            .where(PUSH_TOKENS.USER_ID.`in`(pending.map { it.userId }.distinct()))
            .fetchGroups(PUSH_TOKENS.USER_ID, PUSH_TOKENS.TOKEN)
        val classIds = classIdsAmong(pending.mapNotNull { it.sessionId })
        val messages = pending.flatMap { n ->
            val data = buildMap {
                n.sessionId?.let { put(if (it in classIds) "classId" else "sessionId", it.toString()) }
                n.relationshipId?.let { put("parqRelationshipId", it.toString()) }
                n.nutritionRelationshipId?.let { put("nutritionRelationshipId", it.toString()) }
            }
            tokens[n.userId].orEmpty().map { PushMessage(it, n.title, n.body, data) }
        }
        val now = OffsetDateTime.now(clock)
        try {
            val results = if (messages.isEmpty()) emptyList() else sender.send(messages)
            val dead = results.filter { it.deviceNotRegistered }.map { it.token }
            if (dead.isNotEmpty()) dsl.deleteFrom(PUSH_TOKENS).where(PUSH_TOKENS.TOKEN.`in`(dead)).execute()
            // Cihazı olmayan kullanıcının bildirimi de gönderilmiş sayılır; sonradan cihaz eklenince eski bildirim gelmez.
            dsl.update(NOTIFICATION_OUTBOX)
                .set(NOTIFICATION_OUTBOX.SENT_AT, now)
                .set(NOTIFICATION_OUTBOX.ATTEMPTS, NOTIFICATION_OUTBOX.ATTEMPTS.plus(1))
                .where(NOTIFICATION_OUTBOX.ID.`in`(pending.map { it.id }))
                .execute()
            return pending.size
        } catch (e: Exception) {
            log.warn("Bildirimler gönderilemedi, sonra tekrar denenecek: {}", e.message)
            dsl.update(NOTIFICATION_OUTBOX)
                .set(NOTIFICATION_OUTBOX.ATTEMPTS, NOTIFICATION_OUTBOX.ATTEMPTS.plus(1))
                .set(NOTIFICATION_OUTBOX.LAST_ERROR, (e.message ?: e.javaClass.simpleName).take(500))
                .where(NOTIFICATION_OUTBOX.ID.`in`(pending.map { it.id }))
                .execute()
            return 0
        }
    }

    private fun validToken(token: String?): String {
        val t = token?.trim()
        if (t == null || t.length > 255 || !TOKEN_PATTERN.matches(t)) throw badRequest("invalid_token", "Geçersiz bildirim adresi")
        return t
    }

    companion object {
        private const val MAX_ATTEMPTS = 5
        private const val LIST_DAYS = 30L
        private const val LIST_LIMIT = 100
        private const val LOOKAHEAD_HOURS = 48L
        private val REMINDER_MODES = setOf("evening", "hours", "off")
        val DEFAULT_SETTINGS = NotificationSettings(reminderMode = "evening", eveningHour = 22, hoursBefore = 2, lowCreditThreshold = 1)

        /** Dersin hatırlatma anı; `null`: hatırlatma kapalı. */
        fun reminderTime(st: NotificationSettings, startsAt: OffsetDateTime): OffsetDateTime? = when (st.reminderMode) {
            "evening" -> startsAt.atZoneSameInstant(SessionRules.ZONE).toLocalDate().minusDays(1)
                .atTime(st.eveningHour, 0).atZone(SessionRules.ZONE).toOffsetDateTime()
            "hours" -> startsAt.minusHours(st.hoursBefore.toLong())
            else -> null
        }
        private val TOKEN_PATTERN = Regex("^Expo(nent)?PushToken\\[[A-Za-z0-9_-]+]$")
        private val TR = Locale.forLanguageTag("tr-TR")
        private val HOUR: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", TR)
        private val DAY_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM EEEE, HH:mm", TR)

        fun settingsOf(tx: DSLContext, trainerId: UUID): NotificationSettings {
            val row = tx.selectFrom(TRAINER_SETTINGS).where(TRAINER_SETTINGS.TRAINER_ID.eq(trainerId)).fetchOne()
                ?: return DEFAULT_SETTINGS
            return NotificationSettings(row.reminderMode, row.reminderEveningHour, row.reminderHoursBefore, row.lowCreditThreshold)
        }

        /**
         * Kabulden sonra kalan hak hocanın eşiğine düştüyse (veya hak bittiyse) öğrenciye ve hocaya haber verir.
         * `before`: kabulden önceki kalan haklar; eşik zaten aşılmışsa tekrar haber verilmez.
         */
        fun notifyLowCredits(dsl: DSLContext, before: Map<UUID, Int>, after: Map<UUID, Int>) {
            after.forEach { (relId, left) ->
                val prev = before[relId] ?: return@forEach
                val rel = dsl.selectFrom(RELATIONSHIPS).where(RELATIONSHIPS.ID.eq(relId)).fetchOne() ?: return@forEach
                val threshold = settingsOf(dsl, rel.trainerId).lowCreditThreshold
                val crossed = prev > threshold && left <= threshold
                val ranOut = prev > 0 && left == 0
                if (!crossed && !ranOut) return@forEach
                val studentName = nameOf(dsl, rel.studentId)
                val text = if (left == 0) "Pakette ders hakkı kalmadı" else "Pakette $left ders hakkı kaldı"
                enqueue(dsl, rel.studentId, "Paketin bitiyor", "$text. Yenilemek için hocanla konuş.")
                enqueue(dsl, rel.trainerId, "Paketi bitiyor: $studentName", "$text.")
            }
        }

        /**
         * Bildirimi kuyruğa yazar; çağıranın işlemi içinde çalışır. `push` false ise yalnızca uygulamadaki listede görünür.
         * `forManager`: yönetici hesabında yönetici profilinin bildirimi.
         */
        fun enqueue(
            tx: DSLContext,
            userId: UUID,
            title: String,
            body: String,
            sessionId: UUID? = null,
            relationshipId: UUID? = null,
            push: Boolean = true,
            forManager: Boolean = false,
            nutritionRelationshipId: UUID? = null,
        ) {
            tx.insertInto(NOTIFICATION_OUTBOX)
                .set(NOTIFICATION_OUTBOX.ID, UUID.randomUUID())
                .set(NOTIFICATION_OUTBOX.USER_ID, userId)
                .set(NOTIFICATION_OUTBOX.TITLE, title.take(200))
                .set(NOTIFICATION_OUTBOX.BODY, body.take(500))
                .set(NOTIFICATION_OUTBOX.SESSION_ID, sessionId)
                .set(NOTIFICATION_OUTBOX.RELATIONSHIP_ID, relationshipId)
                .set(NOTIFICATION_OUTBOX.NUTRITION_RELATIONSHIP_ID, nutritionRelationshipId)
                .set(NOTIFICATION_OUTBOX.SENT_AT, if (push) null else OffsetDateTime.now())
                .set(NOTIFICATION_OUTBOX.FOR_MANAGER, forManager)
                .execute()
        }

        fun dayTime(at: OffsetDateTime): String = at.atZoneSameInstant(SessionRules.ZONE).format(DAY_TIME)

        fun nameOf(tx: DSLContext, userId: UUID): String =
            tx.select(USERS.DISPLAY_NAME).from(USERS).where(USERS.ID.eq(userId)).fetchOne(USERS.DISPLAY_NAME) ?: "Biri"

        private fun namesOf(tx: DSLContext, ids: Collection<UUID>): Map<UUID, String> =
            tx.select(USERS.ID, USERS.DISPLAY_NAME).from(USERS).where(USERS.ID.`in`(ids)).fetchMap(USERS.ID, USERS.DISPLAY_NAME)

        private fun studentIdsOf(tx: DSLContext, sessionId: UUID): List<UUID> =
            tx.select(app.pt.db.generated.Tables.SESSION_PARTICIPANTS.STUDENT_ID)
                .from(app.pt.db.generated.Tables.SESSION_PARTICIPANTS)
                .where(app.pt.db.generated.Tables.SESSION_PARTICIPANTS.SESSION_ID.eq(sessionId))
                .and(app.pt.db.generated.Tables.SESSION_PARTICIPANTS.STATUS.notIn("cancelled", "invited"))
                .fetch(app.pt.db.generated.Tables.SESSION_PARTICIPANTS.STUDENT_ID)
    }
}
