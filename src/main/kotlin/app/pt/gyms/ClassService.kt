package app.pt.gyms

import app.pt.api.SqlState
import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.api.sqlStateOrNull
import app.pt.db.generated.Tables.CLASS_SERIES
import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.GYM_STUDENTS
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.SessionsRecord
import app.pt.notifications.NotificationService
import app.pt.sessions.SessionRules
import app.pt.sessions.SessionStatus
import app.pt.users.User
import app.pt.users.UserRef
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/** trainerId: dersi verecek hoca. Hoca kendi adına açar (boş bırakır), yönetici salondaki hocayı seçer. */
data class CreateClassRequest(
    val title: String?,
    val description: String? = null,
    val startsAt: OffsetDateTime?,
    val durationMinutes: Int? = null,
    val capacity: Int?,
    val trainerId: UUID? = null,
    /** Doluysa ders her hafta tekrarlar. */
    val repeat: ClassRepeat? = null,
    /** true: şubenin üyelerine tek bir "Yeni grup dersi" bildirimi gider. */
    val announce: Boolean = false,
)

/** weekdays: 1 (Pazartesi) - 7; ilk dersin günü her zaman dahildir. until: son gün (dahil), boşsa süresiz. */
data class ClassRepeat(val weekdays: List<Int>? = null, val until: LocalDate? = null)

/** Bütün alanlar gönderilir. scope: "one" (varsayılan) yalnızca bu ders, "following" bu ders ve serideki sonrakiler. */
data class UpdateClassRequest(
    val title: String?,
    val description: String? = null,
    val startsAt: OffsetDateTime?,
    val durationMinutes: Int?,
    val capacity: Int?,
    val trainerId: UUID?,
    val scope: String? = null,
)

data class CancelClassRequest(val reason: String? = null, val scope: String? = null)

data class AddClassParticipantRequest(val studentId: UUID?)

data class ClassAttendanceRequest(val studentId: UUID?, val attended: Boolean?)

data class GymRef(val id: UUID, val name: String)

/** status: confirmed, attended, no_show. Ayrılanlar listede yer almaz. */
data class ClassParticipantView(val userId: UUID, val displayName: String, val status: String)

data class ClassView(
    val id: UUID,
    val title: String,
    /** Hocanın ya da yöneticinin yazdığı açıklama; dersi gören herkese açık. */
    val description: String?,
    val gym: GymRef,
    val trainer: UserRef,
    val startsAt: OffsetDateTime,
    val endsAt: OffsetDateTime,
    /** scheduled, completed, cancelled */
    val status: String,
    /** İptal edenin yazdığı neden; dersi gören herkese açık. */
    val cancelReason: String?,
    val capacity: Int,
    val enrolled: Int,
    /** Benim katılımım: confirmed, attended, no_show ya da null. */
    val myStatus: String?,
    val isTrainer: Boolean,
    val canJoin: Boolean,
    val canLeave: Boolean,
    /** Dersin hocası ya da salon yöneticisi: iptal, yoklama ve katılımcı listesi. */
    val canManage: Boolean,
    val canCancel: Boolean,
    val canMarkAttendance: Boolean,
    /** Her hafta tekrarlayan bir serinin dersi. */
    val repeats: Boolean,
    val canEdit: Boolean,
    /** Üyeyi elle ekleme ve çıkarma; ders bitene kadar (kapıda gelen de eklenebilir). */
    val canEditParticipants: Boolean,
    /** Sadece canManage ise dolu; öğrenci diğer katılanları görmez. */
    val participants: List<ClassParticipantView>,
    /** Sadece ekleme yanıtında: hocanın başka dersi olduğu için eklenmeyen haftalar. */
    val skipped: List<OffsetDateTime> = emptyList(),
)

/**
 * Kontenjanlı açık ders: şubede hoca ya da yönetici açar, şubenin üyeleri kendileri katılır. `sessions` satırıdır
 * (`capacity` dolu), böylece hocanın ve öğrencinin çakışma kontrolü diğer derslerle ortaktır; ama `/api/sessions`
 * uçlarında görünmez. Katılımcıda relationship_id boş kalır: paketten hak düşmez, birebir istatistiklere karışmaz.
 */
class ClassService(
    private val dsl: DSLContext,
    private val gyms: GymService,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val zone = SessionRules.ZONE
    private val log = LoggerFactory.getLogger(ClassService::class.java)

    /** Bağlı olduğum salonların ve katıldığım / verdiğim açık dersler. İptal edilen, sadece ilgilisine görünür. */
    fun list(me: User, from: OffsetDateTime?, to: OffsetDateTime?): List<ClassView> {
        val start = from ?: throw badRequest("invalid_range", "from parametresi gerekli")
        val end = to ?: throw badRequest("invalid_range", "to parametresi gerekli")
        if (!end.isAfter(start)) throw badRequest("invalid_range", "to, from'dan sonra olmalı")
        if (Duration.between(start, end).toDays() > SessionRules.MAX_LIST_RANGE_DAYS) {
            throw badRequest("invalid_range", "En fazla ${SessionRules.MAX_LIST_RANGE_DAYS} günlük aralık istenebilir")
        }
        val myEnrolments = DSL.select(SESSION_PARTICIPANTS.SESSION_ID).from(SESSION_PARTICIPANTS)
            .where(SESSION_PARTICIPANTS.STUDENT_ID.eq(me.id))
        return query(
            me,
            SESSIONS.STARTS_AT.lt(end).and(SESSIONS.ENDS_AT.gt(start)).and(
                SESSIONS.STATUS.ne(SessionStatus.CANCELLED)
                    .or(SESSIONS.TRAINER_ID.eq(me.id))
                    .or(SESSIONS.ID.`in`(myEnrolments)),
            ),
        )
    }

    fun get(me: User, id: UUID): ClassView =
        query(me, SESSIONS.ID.eq(id)).singleOrNull() ?: throw notFound("Ders bulunamadı")

    fun create(me: User, gymId: UUID, body: CreateClassRequest): ClassView {
        val gym = gyms.requireStaff(me, gymId)
        val trainerId = body.trainerId ?: me.id
        if (trainerId != me.id && GymRole.MANAGER !in gym.roles) throw forbidden("Başka bir hoca adına sadece yönetici ders açabilir")
        val plan = plan(
            gymId, gym.name, trainerId, body.title, body.description, body.capacity,
            body.durationMinutes ?: SessionRules.DEFAULT_DURATION_MINUTES, body.startsAt,
        )
        val startsAt = body.startsAt!!
        val local = startsAt.atZoneSameInstant(zone)
        val firstDate = local.toLocalDate()
        val weekdays = body.repeat?.let { (it.weekdays.orEmpty() + local.dayOfWeek.value).distinct() }.orEmpty()
        if (weekdays.any { it !in 1..7 }) throw badRequest("invalid_weekdays", "Günler 1 ile 7 arasında olmalı")
        val until = body.repeat?.until
        if (until != null && until.isBefore(firstDate)) {
            throw badRequest("invalid_repeat_until", "Tekrar bitiş tarihi ilk dersten önce olamaz")
        }

        val id = UUID.randomUUID()
        val skipped = mutableListOf<OffsetDateTime>()
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUser(tx, trainerId)
            requireTeaches(tx, gymId, trainerId)
            requireTrainerFree(tx, trainerId, startsAt, plan.end(startsAt), emptyList())
            guardOverlap(startsAt) {
                if (body.repeat == null) {
                    insert(tx, id, plan, startsAt, me.id, seriesId = null)
                } else {
                    for (weekday in weekdays) {
                        val first = firstDate.plusDays(Math.floorMod(weekday - local.dayOfWeek.value, 7).toLong())
                        if (until != null && first.isAfter(until)) continue
                        val generated = listOfNotNull(until, maxOf(horizon(), first)).min()
                        val seriesId = UUID.randomUUID()
                        tx.insertInto(CLASS_SERIES)
                            .set(CLASS_SERIES.ID, seriesId)
                            .set(CLASS_SERIES.GYM_ID, gymId)
                            .set(CLASS_SERIES.TRAINER_ID, trainerId)
                            .set(CLASS_SERIES.TITLE, plan.title)
                            .set(CLASS_SERIES.DESCRIPTION, plan.description)
                            .set(CLASS_SERIES.CAPACITY, plan.capacity)
                            .set(CLASS_SERIES.LOCAL_START_TIME, local.toLocalTime())
                            .set(CLASS_SERIES.DURATION_MINUTES, plan.duration)
                            .set(CLASS_SERIES.STARTS_ON, first)
                            .set(CLASS_SERIES.ENDS_ON, until)
                            .set(CLASS_SERIES.GENERATED_UNTIL, generated)
                            .set(CLASS_SERIES.STATUS, SERIES_ACTIVE)
                            .set(CLASS_SERIES.CREATED_BY, me.id)
                            .execute()
                        skipped += generate(tx, seriesId, plan, first, local.toLocalTime(), generated, me.id, firstId = id.takeIf { first == firstDate })
                    }
                }
            }
            if (trainerId != me.id) {
                val weekly = if (body.repeat != null) " · her hafta" else ""
                NotificationService.enqueue(
                    tx, trainerId, "Sana grup dersi eklendi",
                    "${plan.title} · ${gym.name} · ${NotificationService.dayTime(startsAt)}$weekly", sessionId = id,
                )
            }
            if (body.announce) {
                val days = weekdays.filter { until == null || !firstDate.plusDays(Math.floorMod(it - local.dayOfWeek.value, 7).toLong()).isAfter(until) }
                val time = if (days.isEmpty()) NotificationService.dayTime(startsAt) else "her ${weekdayNames(days)} ${local.format(HOUR)}"
                announce(tx, gymId, trainerId, me.id, "Yeni grup dersi: ${plan.title}", "${gym.name} · $time · ${NotificationService.nameOf(tx, trainerId)}", id)
            }
        }
        return get(me, id).copy(skipped = skipped.sortedBy { it.toInstant() })
    }

    /** Şubenin üyelerine duyuru; salon duyurularını kapatan üye bunu yalnızca uygulamadaki listede görür. */
    private fun announce(tx: DSLContext, gymId: UUID, trainerId: UUID, byUserId: UUID, title: String, text: String, classId: UUID) {
        val members = tx.select(USERS.ID, USERS.GYM_ANNOUNCEMENTS).from(GYM_STUDENTS)
            .join(USERS).on(USERS.ID.eq(GYM_STUDENTS.STUDENT_ID))
            .where(GYM_STUDENTS.GYM_ID.eq(gymId)).and(USERS.ID.notIn(trainerId, byUserId))
            .fetch { it.value1()!! to it.value2()!! }
        tx.batched { cfg ->
            members.forEach { (userId, push) -> NotificationService.enqueue(cfg.dsl(), userId, title, text, sessionId = classId, push = push) }
        }
    }

    /**
     * Başlamamış dersi değiştirir; katılanlar yerinde kalır. Seride "following" ile yalnızca değişen alanlar sonraki derslere de
     * geçer; saat, tek başına başka saate alınmış derslere uygulanmaz. Hocayı sadece yönetici değiştirir.
     */
    fun update(me: User, id: UUID, body: UpdateClassRequest): ClassView {
        val before = get(me, id)
        requireManage(me, id)
        val following = isFollowing(body.scope)
        val trainerId = body.trainerId ?: before.trainer.id
        if (trainerId != before.trainer.id && GymRole.MANAGER !in gyms.rolesByGym(me.id)[before.gym.id].orEmpty()) {
            throw forbidden("Dersin hocasını sadece yönetici değiştirebilir")
        }
        val startsAt = body.startsAt
        val plan = plan(
            before.gym.id, before.gym.name, trainerId, body.title, body.description, body.capacity,
            body.durationMinutes ?: throw badRequest("invalid_duration", "Süre gerekli"), startsAt,
        )
        val target = startsAt!!.atZoneSameInstant(zone)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            listOf(before.trainer.id, trainerId).distinct().sorted().forEach { lockUser(tx, it) }
            val pivot = lockClass(tx, id)
            if (pivot.trainerId != before.trainer.id) throw conflict("class_changed", "Ders bu arada değişti, yeniden deneyin")
            if (pivot.status != SessionStatus.SCHEDULED || !isFuture(pivot.startsAt)) {
                throw conflict("not_editable", "Başlamış veya iptal edilmiş ders değiştirilemez")
            }
            val seriesId = pivot.classSeriesId.takeIf { following }
            val affected = if (seriesId == null) listOf(pivot) else lockFollowing(tx, seriesId, pivot)

            val pivotSlot = pivot.originalStartsAt ?: pivot.startsAt
            val duration = Duration.between(pivot.startsAt, pivot.endsAt).toMinutes().toInt()
            val moved = !pivot.startsAt.isEqual(startsAt) || duration != plan.duration
            val dayShift = ChronoUnit.DAYS.between(pivotSlot.atZoneSameInstant(zone).toLocalDate(), target.toLocalDate())
            val newTrainer = trainerId.takeIf { it != pivot.trainerId }
            if (newTrainer != null) requireTeaches(tx, before.gym.id, newTrainer)
            val titleChanged = plan.title != pivot.title
            val descriptionChanged = plan.description != pivot.description
            val capacityChanged = plan.capacity != pivot.capacity

            data class Change(val session: SessionsRecord, val start: OffsetDateTime, val end: OffsetDateTime, val moves: Boolean, val trainer: UUID)
            val changes = affected.map { s ->
                val slot = s.originalStartsAt ?: s.startsAt
                val moves = moved && (s.id == id || s.startsAt.isEqual(slot))
                val start = when {
                    !moves -> s.startsAt
                    s.id == id -> startsAt
                    else -> ZonedDateTime.of(slot.atZoneSameInstant(zone).toLocalDate().plusDays(dayShift), target.toLocalTime(), zone).toOffsetDateTime()
                }
                Change(s, start, if (moves) plan.end(start) else s.endsAt, moves, newTrainer ?: s.trainerId)
            }
            // Serideki dersler birbirinin yerine geçerken çakışmasın: ileri alınırken sondan, geri alınırken baştan işlenir.
            val ordered = if (dayShift > 0) changes.reversed() else changes
            val ids = affected.map { it.id }
            ordered.forEach { change ->
                val s = change.session
                if (capacityChanged && enrolledCount(tx, s.id) > plan.capacity) {
                    throw conflict(
                        "capacity_below_enrolled",
                        "${NotificationService.dayTime(s.startsAt)} dersine ${enrolledCount(tx, s.id)} kişi katılıyor; kontenjan bundan az olamaz",
                    )
                }
                if (change.moves || change.trainer != s.trainerId) requireTrainerFree(tx, change.trainer, change.start, change.end, ids)
                guardOverlap(change.start) {
                    tx.update(SESSIONS)
                        .set(SESSIONS.TITLE, if (titleChanged) plan.title else s.title)
                        .set(SESSIONS.DESCRIPTION, if (descriptionChanged) plan.description else s.description)
                        .set(SESSIONS.CAPACITY, if (capacityChanged) plan.capacity else s.capacity)
                        .set(SESSIONS.TRAINER_ID, change.trainer)
                        .set(SESSIONS.STARTS_AT, change.start)
                        .set(SESSIONS.ENDS_AT, change.end)
                        // Seriyle birlikte taşınan dersin serideki yeri de taşınır; tek başına taşınanınki kalır.
                        .set(SESSIONS.ORIGINAL_STARTS_AT, if (seriesId != null && change.moves) change.start else s.originalStartsAt)
                        .set(SESSIONS.REMINDER_SENT_AT, if (change.moves || change.trainer != s.trainerId) null else s.reminderSentAt)
                        .set(SESSIONS.UPDATED_AT, now())
                        .where(SESSIONS.ID.eq(s.id))
                        .execute()
                }
            }
            if (seriesId != null) {
                val series = tx.selectFrom(CLASS_SERIES).where(CLASS_SERIES.ID.eq(seriesId)).forUpdate().fetchSingle()
                if (titleChanged) series.title = plan.title
                if (descriptionChanged) series.description = plan.description
                if (capacityChanged) series.capacity = plan.capacity
                if (newTrainer != null) series.trainerId = newTrainer
                if (moved) {
                    series.localStartTime = target.toLocalTime()
                    series.durationMinutes = plan.duration
                    series.startsOn = series.startsOn.plusDays(dayShift)
                    series.endsOn = series.endsOn?.plusDays(dayShift)
                    series.generatedUntil = series.generatedUntil.plusDays(dayShift)
                }
                series.update()
            }
            notifyChange(
                tx, me, plan.title, id, startsAt, before.trainer.id, trainerId, moved, weekly = seriesId != null,
                changedIds = changes.filter { it.moves || it.trainer != it.session.trainerId }.map { it.session.id },
            )
        }
        return get(me, id)
    }

    /**
     * Katılanlara tek bildirim gider, seride kaç derse katılıyor olursa olsun. Ad, açıklama ve kontenjan değişikliği bildirilmez.
     * Yeni saatte başka dersi olan üye dersten çıkarılmaz; bildirimde uyarılır ve bildirim çakışan derse götürür.
     */
    private fun notifyChange(
        tx: DSLContext, me: User, title: String, id: UUID, startsAt: OffsetDateTime, oldTrainer: UUID, newTrainer: UUID,
        moved: Boolean, weekly: Boolean, changedIds: List<UUID>,
    ) {
        val trainerChanged = oldTrainer != newTrainer
        if (!moved && !trainerChanged) return
        val rest = if (weekly) " · sonraki haftalar da" else ""
        val text = "$title · ${NotificationService.dayTime(startsAt)}$rest"
        fun send(to: UUID, heading: String, sessionId: UUID, body: String = text) {
            if (to != me.id) NotificationService.enqueue(tx, to, heading, body, sessionId = sessionId)
        }
        val heading = if (moved) "Grup dersinin saati değişti" else "Grup dersinin hocası değişti"
        tx.select(SESSION_PARTICIPANTS.STUDENT_ID, SESSION_PARTICIPANTS.SESSION_ID, SESSIONS.STARTS_AT, DSL.field(hasOtherLesson()))
            .from(SESSION_PARTICIPANTS)
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_PARTICIPANTS.SESSION_ID))
            .where(SESSIONS.ID.`in`(changedIds)).and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
            .orderBy(SESSIONS.STARTS_AT)
            .fetch()
            .groupBy { it.value1()!! }
            .forEach { (studentId, rows) ->
                val clash = rows.firstOrNull { moved && it.value4() }
                val warning = when {
                    clash == null -> ""
                    clash.value3().isEqual(startsAt) -> ". Bu saatte başka bir dersin var"
                    else -> ". ${NotificationService.dayTime(clash.value3())} saatinde başka bir dersin var"
                }
                send(studentId, heading, (clash ?: rows.first()).value2()!!, text + warning)
            }
        if (trainerChanged) {
            send(newTrainer, "Sana grup dersi eklendi", id)
            send(oldTrainer, "Grup dersin başka hocaya verildi", id)
        } else {
            send(newTrainer, heading, id)
        }
    }

    /** Süresiz ve uzun serilerin derslerini ileriye doğru üretir. Hoca artık salonda değilse seri biter. */
    fun extendSeries(): Int {
        val horizon = horizon()
        val due = dsl.select(CLASS_SERIES.ID).from(CLASS_SERIES)
            .where(CLASS_SERIES.STATUS.eq(SERIES_ACTIVE))
            .and(CLASS_SERIES.GENERATED_UNTIL.lt(horizon))
            .and(CLASS_SERIES.ENDS_ON.isNull.or(CLASS_SERIES.GENERATED_UNTIL.lt(CLASS_SERIES.ENDS_ON)))
            .fetch(CLASS_SERIES.ID)
        var created = 0
        for (seriesId in due) {
            // Bir serideki hata diğerlerini durdurmasın; sonraki turda yeniden denenir.
            try {
                created += dsl.transactionResult { cfg -> extendOne(cfg.dsl(), seriesId, horizon) }
            } catch (e: Exception) {
                log.warn("Grup dersi serisi uzatılamadı: {}", seriesId, e)
            }
        }
        return created
    }

    private fun extendOne(tx: DSLContext, seriesId: UUID, horizon: LocalDate): Int {
        // Kilit sırası düzenlemeyle aynı: önce hoca, sonra seri.
        val trainerId = tx.select(CLASS_SERIES.TRAINER_ID).from(CLASS_SERIES).where(CLASS_SERIES.ID.eq(seriesId))
            .fetchSingle(CLASS_SERIES.TRAINER_ID)!!
        lockUser(tx, trainerId)
        val series = tx.selectFrom(CLASS_SERIES).where(CLASS_SERIES.ID.eq(seriesId)).forUpdate().fetchSingle()
        if (series.status != SERIES_ACTIVE || series.trainerId != trainerId) return 0
        if (!teaches(tx, series.gymId, trainerId)) {
            series.status = SERIES_ENDED
            series.update()
            return 0
        }
        val until = listOfNotNull(series.endsOn, horizon).min()
        if (!series.generatedUntil.isBefore(until)) return 0
        var first = series.startsOn
        while (!first.isAfter(series.generatedUntil)) first = first.plusWeeks(1)
        val gymName = tx.select(GYMS.NAME).from(GYMS).where(GYMS.ID.eq(series.gymId)).fetchSingle(GYMS.NAME)!!
        val plan = Plan(series.gymId, gymName, trainerId, series.title, series.description, series.capacity, series.durationMinutes)
        val skipped = generate(tx, seriesId, plan, first, series.localStartTime, until, series.createdBy, firstId = null)
        skipped.forEach {
            NotificationService.enqueue(
                tx, series.createdBy, "Grup dersi eklenemedi", "${series.title} · ${NotificationService.dayTime(it)} · hocanın başka dersi var",
                forManager = GymRole.MANAGER in gyms.rolesByGym(series.createdBy)[series.gymId].orEmpty(),
            )
        }
        series.generatedUntil = until
        series.update()
        return occurrences(first, series.localStartTime, until).size - skipped.size
    }

    /** Serinin derslerini yazar; hocanın dolu olduğu haftaları atlayıp döner. firstId: ilk dersin kimliği. */
    private fun generate(
        tx: DSLContext, seriesId: UUID, plan: Plan, first: LocalDate, time: LocalTime, until: LocalDate, by: UUID, firstId: UUID?,
    ): List<OffsetDateTime> = occurrences(first, time, until).filterIndexed { i, start ->
        val busy = isTrainerBusy(tx, plan.trainerId, start, plan.end(start), emptyList())
        if (!busy) insert(tx, firstId.takeIf { i == 0 } ?: UUID.randomUUID(), plan, start, by, seriesId)
        busy
    }

    private fun occurrences(first: LocalDate, time: LocalTime, until: LocalDate): List<OffsetDateTime> =
        generateSequence(first) { it.plusWeeks(1) }.takeWhile { !it.isAfter(until) }
            .map { ZonedDateTime.of(it, time, zone).toOffsetDateTime() }.toList()

    private fun horizon(): LocalDate = clock.instant().atZone(zone).toLocalDate().plusWeeks(SessionRules.HORIZON_WEEKS)

    private data class Plan(
        val gymId: UUID, val gymName: String, val trainerId: UUID, val title: String, val description: String?,
        val capacity: Int, val duration: Int,
    ) {
        fun end(start: OffsetDateTime): OffsetDateTime = start.plusMinutes(duration.toLong())
    }

    /** Ekleme ve düzenlemenin ortak alan kontrolü; geçerse `startsAt` doludur ve gelecektedir. */
    private fun plan(
        gymId: UUID, gymName: String, trainerId: UUID, rawTitle: String?, rawDescription: String?, capacity: Int?, duration: Int,
        startsAt: OffsetDateTime?,
    ): Plan {
        val title = rawTitle?.trim().orEmpty()
        if (title.isEmpty() || title.length > MAX_TITLE) throw badRequest("invalid_title", "Ders adı 1-$MAX_TITLE karakter olmalı")
        val description = rawDescription?.trim()?.ifEmpty { null }
        if ((description?.length ?: 0) > MAX_DESCRIPTION) {
            throw badRequest("invalid_description", "Açıklama en fazla $MAX_DESCRIPTION karakter olabilir")
        }
        if (capacity == null) throw badRequest("invalid_capacity", "Kontenjan gerekli")
        if (capacity !in 1..MAX_CAPACITY) throw badRequest("invalid_capacity", "Kontenjan 1 ile $MAX_CAPACITY arasında olmalı")
        if (startsAt == null) throw badRequest("invalid_start", "Başlangıç zamanı gerekli")
        SessionRules.validateSlot(startsAt, duration)
        if (!isFuture(startsAt)) throw badRequest("start_in_past", "Geçmiş bir saate ders eklenemez")
        return Plan(gymId, gymName, trainerId, title, description, capacity, duration)
    }

    private fun insert(tx: DSLContext, id: UUID, plan: Plan, startsAt: OffsetDateTime, by: UUID, seriesId: UUID?) {
        tx.insertInto(SESSIONS)
            .set(SESSIONS.ID, id)
            .set(SESSIONS.TRAINER_ID, plan.trainerId)
            .set(SESSIONS.GYM_ID, plan.gymId)
            .set(SESSIONS.CLASS_SERIES_ID, seriesId)
            .set(SESSIONS.ORIGINAL_STARTS_AT, seriesId?.let { startsAt })
            .set(SESSIONS.STARTS_AT, startsAt)
            .set(SESSIONS.ENDS_AT, plan.end(startsAt))
            .set(SESSIONS.STATUS, SessionStatus.SCHEDULED)
            .set(SESSIONS.LOCATION_TYPE, "gym")
            .set(SESSIONS.LOCATION_TEXT, plan.gymName)
            .set(SESSIONS.REQUESTED_BY, by)
            .set(SESSIONS.TITLE, plan.title)
            .set(SESSIONS.DESCRIPTION, plan.description)
            .set(SESSIONS.CAPACITY, plan.capacity)
            .set(SESSIONS.CREDIT_MODE, CREDIT_INCLUDED)
            .execute()
    }

    /** Aynı anda eklenen çakışan ders veritabanı kısıtıyla yakalanır; yönetici dersin ayrıntısını görmez. */
    private fun guardOverlap(at: OffsetDateTime, write: () -> Unit) {
        try {
            write()
        } catch (e: DataAccessException) {
            if (e.sqlStateOrNull() == SqlState.EXCLUSION_VIOLATION) throw trainerBusy(at)
            throw e
        }
    }

    /** Şube açık ve kişi hocası mı; şube satırı kilitlenir ki ders eklenirken şube kapanmasın. */
    private fun teaches(tx: DSLContext, gymId: UUID, trainerId: UUID): Boolean =
        tx.select(GYMS.ID).from(GYMS).where(GYMS.ID.eq(gymId)).and(GYMS.CLOSED_AT.isNull).forShare().fetch().isNotEmpty &&
            tx.fetchExists(
                GYM_MEMBERS,
                GYM_MEMBERS.GYM_ID.eq(gymId).and(GYM_MEMBERS.USER_ID.eq(trainerId)).and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER)),
            )

    private fun requireTeaches(tx: DSLContext, gymId: UUID, trainerId: UUID) {
        if (!teaches(tx, gymId, trainerId)) throw badRequest("invalid_trainer", "Dersi verecek kişi bu salonun hocası olmalı")
    }

    private fun isTrainerBusy(tx: DSLContext, id: UUID, start: OffsetDateTime, end: OffsetDateTime, ignore: List<UUID>): Boolean =
        isBusyAsStudent(tx, id, start, end) ||
            tx.fetchExists(SESSIONS, SESSIONS.TRAINER_ID.eq(id).and(overlaps(start, end)).and(SESSIONS.ID.notIn(ignore)))

    private fun requireTrainerFree(tx: DSLContext, id: UUID, start: OffsetDateTime, end: OffsetDateTime, ignore: List<UUID>) {
        if (isTrainerBusy(tx, id, start, end, ignore)) throw trainerBusy(start)
    }

    /** Serinin bu dersten başlayan, iptal edilmemiş gelecek dersleri; bu ders de dahil, eskiden yeniye. */
    private fun lockFollowing(tx: DSLContext, seriesId: UUID, pivot: SessionsRecord): List<SessionsRecord> =
        tx.selectFrom(SESSIONS)
            .where(SESSIONS.CLASS_SERIES_ID.eq(seriesId))
            .and(SESSIONS.ORIGINAL_STARTS_AT.ge(pivot.originalStartsAt))
            .and(SESSIONS.STATUS.eq(SessionStatus.SCHEDULED))
            .and(SESSIONS.STARTS_AT.gt(now()))
            .orderBy(SESSIONS.ORIGINAL_STARTS_AT)
            .forUpdate()
            .fetch()

    private fun isFollowing(scope: String?): Boolean = when (scope) {
        null, "one" -> false
        "following" -> true
        else -> throw badRequest("invalid_scope", "scope 'one' ya da 'following' olmalı")
    }

    private fun now(): OffsetDateTime = OffsetDateTime.now(clock)

    /**
     * Derse elle eklenebilecek üyeler. Yönetici şubenin bütün üyelerini görür; hoca yalnızca kendi öğrencilerini ve daha önce
     * onun grup dersine katılmış olanları (üye listesi hocaya açık değildir).
     */
    fun candidates(me: User, id: UUID): List<UserRef> {
        requireManage(me, id)
        return dsl.select(USERS.ID, USERS.DISPLAY_NAME).from(GYM_STUDENTS)
            .join(USERS).on(USERS.ID.eq(GYM_STUDENTS.STUDENT_ID))
            .where(candidate(me, get(me, id)))
            .orderBy(USERS.DISPLAY_NAME, USERS.ID)
            .fetch { UserRef(it.value1(), it.value2()) }
    }

    private fun candidate(me: User, view: ClassView): Condition {
        val member = GYM_STUDENTS.GYM_ID.eq(view.gym.id)
            .and(GYM_STUDENTS.STUDENT_ID.ne(view.trainer.id))
            .and(GYM_STUDENTS.STUDENT_ID.notIn(view.participants.map { it.userId }))
        if (GymRole.MANAGER in gyms.rolesByGym(me.id)[view.gym.id].orEmpty()) return member
        val ownStudents = DSL.select(RELATIONSHIPS.STUDENT_ID).from(RELATIONSHIPS)
            .where(RELATIONSHIPS.TRAINER_ID.eq(me.id)).and(RELATIONSHIPS.STATUS.eq("active"))
        val past = DSL.select(SESSION_PARTICIPANTS.STUDENT_ID).from(SESSION_PARTICIPANTS)
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_PARTICIPANTS.SESSION_ID))
            .where(SESSIONS.TRAINER_ID.eq(me.id)).and(SESSIONS.CAPACITY.isNotNull)
        return member.and(GYM_STUDENTS.STUDENT_ID.`in`(ownStudents).or(GYM_STUDENTS.STUDENT_ID.`in`(past)))
    }

    fun addParticipant(me: User, id: UUID, body: AddClassParticipantRequest): ClassView {
        val studentId = body.studentId ?: throw badRequest("invalid_body", "studentId gerekli")
        requireManage(me, id)
        val view = get(me, id)
        if (view.participants.any { it.userId == studentId }) throw conflict("already_joined", "Bu üye derse zaten katılıyor")
        if (!dsl.fetchExists(GYM_STUDENTS, candidate(me, view).and(GYM_STUDENTS.STUDENT_ID.eq(studentId)))) {
            throw notFound("Üye bulunamadı")
        }
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUser(tx, studentId)
            val session = lockClass(tx, id)
            requireParticipantsOpen(session)
            enrol(tx, session, studentId, "Üyenin bu saatte başka bir dersi var")
            NotificationService.enqueue(
                tx, studentId, "Grup dersine eklendin", "${session.title} · ${NotificationService.dayTime(session.startsAt)}", sessionId = id,
            )
        }
        return get(me, id)
    }

    fun removeParticipant(me: User, id: UUID, studentId: UUID): ClassView {
        requireManage(me, id)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val session = lockClass(tx, id)
            requireParticipantsOpen(session)
            val removed = tx.update(SESSION_PARTICIPANTS)
                .set(SESSION_PARTICIPANTS.STATUS, "cancelled")
                .set(SESSION_PARTICIPANTS.CANCELLED_BY, me.id)
                .where(SESSION_PARTICIPANTS.SESSION_ID.eq(id)).and(SESSION_PARTICIPANTS.STUDENT_ID.eq(studentId))
                .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
                .execute()
            if (removed == 0) throw notFound("Öğrenci bu derste yok")
            if (isFuture(session.startsAt)) {
                NotificationService.enqueue(
                    tx, studentId, "Grup dersinden çıkarıldın",
                    "${session.title} · ${NotificationService.dayTime(session.startsAt)}", sessionId = id,
                )
            }
        }
        return get(me, id)
    }

    private fun requireParticipantsOpen(session: SessionsRecord) {
        if (session.status != SessionStatus.SCHEDULED || !isFuture(session.endsAt)) {
            throw conflict("class_over", "Bitmiş veya iptal edilmiş derste katılanlar değiştirilemez")
        }
    }

    /** Kişi ve ders satırı kilitlenmiş olmalı. */
    private fun enrol(tx: DSLContext, session: SessionsRecord, studentId: UUID, busyMessage: String) {
        val current = tx.select(SESSION_PARTICIPANTS.STATUS).from(SESSION_PARTICIPANTS)
            .where(SESSION_PARTICIPANTS.SESSION_ID.eq(session.id)).and(SESSION_PARTICIPANTS.STUDENT_ID.eq(studentId))
            .fetchOne(SESSION_PARTICIPANTS.STATUS)
        if (current != null && current != "cancelled") throw conflict("already_joined", "Bu derse zaten kayıtlı")
        if (enrolledCount(tx, session.id) >= session.capacity) throw conflict("class_full", "Kontenjan doldu")
        if (isBusy(tx, studentId, session.startsAt, session.endsAt)) throw conflict("student_busy", busyMessage)
        tx.insertInto(SESSION_PARTICIPANTS)
            .set(SESSION_PARTICIPANTS.SESSION_ID, session.id)
            .set(SESSION_PARTICIPANTS.STUDENT_ID, studentId)
            .set(SESSION_PARTICIPANTS.STATUS, "confirmed")
            .onConflict(SESSION_PARTICIPANTS.SESSION_ID, SESSION_PARTICIPANTS.STUDENT_ID)
            .doUpdate()
            .set(SESSION_PARTICIPANTS.STATUS, "confirmed")
            .setNull(SESSION_PARTICIPANTS.CANCELLED_BY)
            .execute()
    }

    fun join(me: User, id: UUID): ClassView {
        get(me, id)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUser(tx, me.id)
            // Son yere aynı anda basanlar ders satırında sıraya girer.
            val session = lockClass(tx, id)
            if (session.status != SessionStatus.SCHEDULED || !isFuture(session.startsAt)) {
                throw conflict("not_joinable", "Bu derse artık katılınamaz")
            }
            if (session.trainerId == me.id) throw conflict("own_class", "Kendi verdiğiniz derse katılamazsınız")
            val member = tx.fetchExists(
                GYM_STUDENTS, GYM_STUDENTS.GYM_ID.eq(session.gymId).and(GYM_STUDENTS.STUDENT_ID.eq(me.id)),
            )
            if (!member) throw forbidden("Derse katılmak için salona öğrenci olarak üye olmalısınız")
            enrol(tx, session, me.id, "Bu saatte başka bir dersiniz var")
        }
        return get(me, id)
    }

    fun leave(me: User, id: UUID): ClassView {
        get(me, id)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val session = lockClass(tx, id)
            if (session.status != SessionStatus.SCHEDULED || !isFuture(session.startsAt)) {
                throw conflict("not_leavable", "Ders başladıktan sonra ayrılamazsınız")
            }
            val left = tx.update(SESSION_PARTICIPANTS)
                .set(SESSION_PARTICIPANTS.STATUS, "cancelled")
                .set(SESSION_PARTICIPANTS.CANCELLED_BY, me.id)
                .where(SESSION_PARTICIPANTS.SESSION_ID.eq(id)).and(SESSION_PARTICIPANTS.STUDENT_ID.eq(me.id))
                .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
                .execute()
            if (left == 0) throw conflict("not_joined", "Bu derse katılmıyorsunuz")
        }
        return get(me, id)
    }

    fun cancel(me: User, id: UUID, body: CancelClassRequest): ClassView {
        requireManage(me, id)
        val reason = body.reason?.trim()?.take(500)?.ifEmpty { null }
        val following = isFollowing(body.scope)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val pivot = lockClass(tx, id)
            val seriesId = pivot.classSeriesId
            if (!following || seriesId == null) {
                gyms.cancelClass(tx, id, me.id, reason)
            } else {
                gyms.cancelClasses(tx, listOf(id) + lockFollowing(tx, seriesId, pivot).map { it.id }.filter { it != id }, me.id, reason)
                tx.update(CLASS_SERIES).set(CLASS_SERIES.STATUS, SERIES_ENDED).where(CLASS_SERIES.ID.eq(seriesId)).execute()
            }
        }
        return get(me, id)
    }

    /** Ders başladıktan sonra tek tek işaretlenir; işaretlenmeyenler ders bitince gelmiş sayılır. */
    fun attendance(me: User, id: UUID, body: ClassAttendanceRequest): ClassView {
        val studentId = body.studentId ?: throw badRequest("invalid_body", "studentId gerekli")
        val attended = body.attended ?: throw badRequest("invalid_body", "attended alanı gerekli")
        requireManage(me, id)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val session = lockClass(tx, id)
            if (session.status == SessionStatus.CANCELLED) throw conflict("not_markable", "İptal edilen derste yoklama alınamaz")
            if (isFuture(session.startsAt)) throw conflict("not_started", "Yoklama ders başladıktan sonra işaretlenebilir")
            val marked = tx.update(SESSION_PARTICIPANTS)
                .set(SESSION_PARTICIPANTS.STATUS, if (attended) "attended" else "no_show")
                .where(SESSION_PARTICIPANTS.SESSION_ID.eq(id)).and(SESSION_PARTICIPANTS.STUDENT_ID.eq(studentId))
                .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
                .execute()
            if (marked == 0) throw notFound("Öğrenci bu derste yok")
        }
        return get(me, id)
    }

    private fun requireManage(me: User, id: UUID) {
        if (!get(me, id).canManage) throw forbidden("Bunu sadece dersin hocası ya da salon yöneticisi yapabilir")
    }

    private fun query(me: User, filter: Condition): List<ClassView> {
        val roles = gyms.rolesByGym(me.id)
        val visible = SESSIONS.GYM_ID.`in`(roles.keys)
            .or(SESSIONS.TRAINER_ID.eq(me.id))
            .or(
                SESSIONS.ID.`in`(
                    DSL.select(SESSION_PARTICIPANTS.SESSION_ID).from(SESSION_PARTICIPANTS)
                        .where(SESSION_PARTICIPANTS.STUDENT_ID.eq(me.id)),
                ),
            )
        val rows = dsl.select(SESSIONS.asterisk(), GYMS.NAME, USERS.DISPLAY_NAME)
            .from(SESSIONS)
            .join(GYMS).on(GYMS.ID.eq(SESSIONS.GYM_ID))
            .join(USERS).on(USERS.ID.eq(SESSIONS.TRAINER_ID))
            .where(SESSIONS.CAPACITY.isNotNull).and(visible).and(filter)
            .orderBy(SESSIONS.STARTS_AT, SESSIONS.ID)
            .fetch()
        if (rows.isEmpty()) return emptyList()
        val participants = dsl.select(
            SESSION_PARTICIPANTS.SESSION_ID, SESSION_PARTICIPANTS.STUDENT_ID, USERS.DISPLAY_NAME, SESSION_PARTICIPANTS.STATUS,
        )
            .from(SESSION_PARTICIPANTS)
            .join(USERS).on(USERS.ID.eq(SESSION_PARTICIPANTS.STUDENT_ID))
            .where(SESSION_PARTICIPANTS.SESSION_ID.`in`(rows.map { it.get(SESSIONS.ID) }))
            .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
            .orderBy(USERS.DISPLAY_NAME)
            .fetch()
            .groupBy({ it.value1() }, { ClassParticipantView(it.value2(), it.value3(), it.value4()) })

        return rows.map { row ->
            val s = row.into(SESSIONS)
            val joined = participants[s.id].orEmpty()
            val mine = joined.firstOrNull { it.userId == me.id }?.status
            val myRoles = roles[s.gymId].orEmpty()
            val isTrainer = s.trainerId == me.id
            val canManage = isTrainer || GymRole.MANAGER in myRoles
            val open = s.status == SessionStatus.SCHEDULED && isFuture(s.startsAt)
            ClassView(
                id = s.id,
                title = s.title,
                description = s.description,
                gym = GymRef(s.gymId, row.get(GYMS.NAME)),
                trainer = UserRef(s.trainerId, row.get(USERS.DISPLAY_NAME)),
                startsAt = s.startsAt.atZoneSameInstant(zone).toOffsetDateTime(),
                endsAt = s.endsAt.atZoneSameInstant(zone).toOffsetDateTime(),
                status = s.status,
                cancelReason = s.cancelReason,
                capacity = s.capacity,
                enrolled = joined.size,
                myStatus = mine,
                isTrainer = isTrainer,
                canJoin = open && mine == null && !isTrainer && GymRole.STUDENT in myRoles && joined.size < s.capacity,
                canLeave = open && mine != null,
                canManage = canManage,
                canCancel = canManage && open,
                repeats = s.classSeriesId != null,
                canEdit = canManage && open,
                canEditParticipants = canManage && s.status == SessionStatus.SCHEDULED && isFuture(s.endsAt),
                canMarkAttendance = canManage && s.status != SessionStatus.CANCELLED && !isFuture(s.startsAt),
                participants = if (canManage) joined else emptyList(),
            )
        }
    }

    private fun lockClass(tx: DSLContext, id: UUID): SessionsRecord =
        tx.selectFrom(SESSIONS).where(SESSIONS.ID.eq(id)).and(SESSIONS.CAPACITY.isNotNull).forUpdate().fetchOne()
            ?: throw notFound("Ders bulunamadı")

    private fun lockUser(tx: DSLContext, id: UUID) {
        tx.select(USERS.ID).from(USERS).where(USERS.ID.eq(id)).forUpdate().fetch()
    }

    private fun enrolledCount(tx: DSLContext, id: UUID): Int = tx.fetchCount(
        SESSION_PARTICIPANTS,
        SESSION_PARTICIPANTS.SESSION_ID.eq(id).and(SESSION_PARTICIPANTS.STATUS.ne("cancelled")),
    )

    /** Kişinin bu aralıkta öğrenci ya da hoca olarak başka bir dersi var mı? */
    private fun isBusy(tx: DSLContext, userId: UUID, start: OffsetDateTime, end: OffsetDateTime): Boolean =
        isBusyAsStudent(tx, userId, start, end) || tx.fetchExists(SESSIONS, SESSIONS.TRAINER_ID.eq(userId).and(overlaps(start, end)))

    private fun isBusyAsStudent(tx: DSLContext, userId: UUID, start: OffsetDateTime, end: OffsetDateTime): Boolean =
        tx.fetchExists(
            DSL.selectOne().from(SESSIONS)
                .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
                .where(SESSION_PARTICIPANTS.STUDENT_ID.eq(userId))
                .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
                .and(overlaps(start, end)),
        )

    /** `sessions` ve `session_participants` satırındaki kişinin o dersle çakışan, öğrenci ya da hoca olduğu başka bir dersi var mı? */
    private fun hasOtherLesson(): Condition {
        val other = SESSIONS.`as`("other")
        val enrolment = SESSION_PARTICIPANTS.`as`("enrolment")
        val attends = DSL.exists(
            DSL.selectOne().from(enrolment)
                .where(enrolment.SESSION_ID.eq(other.ID))
                .and(enrolment.STUDENT_ID.eq(SESSION_PARTICIPANTS.STUDENT_ID))
                .and(enrolment.STATUS.ne("cancelled")),
        )
        return DSL.exists(
            DSL.selectOne().from(other)
                .where(other.ID.ne(SESSIONS.ID))
                .and(other.STATUS.`in`(SessionStatus.OCCUPYING))
                .and(other.STARTS_AT.lt(SESSIONS.ENDS_AT)).and(other.ENDS_AT.gt(SESSIONS.STARTS_AT))
                .and(other.TRAINER_ID.eq(SESSION_PARTICIPANTS.STUDENT_ID).or(attends)),
        )
    }

    private fun overlaps(start: OffsetDateTime, end: OffsetDateTime): Condition =
        SESSIONS.STATUS.`in`(SessionStatus.OCCUPYING).and(SESSIONS.STARTS_AT.lt(end)).and(SESSIONS.ENDS_AT.gt(start))

    private fun isFuture(time: OffsetDateTime) = time.toInstant().isAfter(clock.instant())

    private fun trainerBusy(at: OffsetDateTime) =
        conflict("trainer_busy", "Hocanın ${NotificationService.dayTime(at)} saatinde başka bir dersi var")

    companion object {
        const val MAX_TITLE = 80
        const val MAX_DESCRIPTION = 1000
        const val MAX_CAPACITY = 100
        private const val CREDIT_INCLUDED = "included"
        internal const val SERIES_ACTIVE = "active"
        private val HOUR = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
        private val WEEKDAY_NAMES = listOf("pazartesi", "salı", "çarşamba", "perşembe", "cuma", "cumartesi", "pazar")

        /** "salı", "salı ve perşembe", "pazartesi, çarşamba ve cuma" */
        private fun weekdayNames(days: List<Int>): String {
            val names = days.sorted().map { WEEKDAY_NAMES[it - 1] }
            return if (names.size == 1) names[0] else names.dropLast(1).joinToString(", ") + " ve " + names.last()
        }
        internal const val SERIES_ENDED = "ended"
    }
}
