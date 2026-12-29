package app.pt.sessions

import app.pt.relationships.RelationshipStatus
import app.pt.api.SqlState
import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.api.sqlStateOrNull
import app.pt.credits.CreditPolicy
import app.pt.credits.CreditService
import app.pt.credits.CreditState
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.db.generated.Tables.SESSION_SERIES
import app.pt.db.generated.Tables.SESSION_WORKOUTS
import app.pt.db.generated.Tables.TRAINER_SETTINGS
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.SessionSeriesRecord
import app.pt.db.generated.tables.records.SessionsRecord
import app.pt.notifications.NotificationService
import app.pt.relationships.RelationshipService
import app.pt.users.User
import app.pt.users.UserRef
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

object SessionRules {
    val ZONE: ZoneId = ZoneId.of("Europe/Istanbul")
    const val SLOT_MINUTES = 30
    const val MIN_DURATION_MINUTES = 30
    const val MAX_DURATION_MINUTES = 240
    const val DEFAULT_DURATION_MINUTES = 60

    /** Tekrarlayan dersler bugünden itibaren bu kadar hafta ileriye kadar takvime üretilir. */
    const val HORIZON_WEEKS = 12L
    const val MAX_LIST_RANGE_DAYS = 62L

    fun validateSlot(startsAt: OffsetDateTime, durationMinutes: Int) {
        val local = startsAt.atZoneSameInstant(ZONE)
        if (local.minute % SLOT_MINUTES != 0 || local.second != 0 || local.nano != 0) {
            throw badRequest("invalid_slot", "Ders saati tam saat veya buçuk olmalı (ör. 13:00, 13:30)")
        }
        if (durationMinutes !in MIN_DURATION_MINUTES..MAX_DURATION_MINUTES ||
            durationMinutes % SLOT_MINUTES != 0
        ) {
            throw badRequest(
                "invalid_duration",
                "Ders süresi ${MIN_DURATION_MINUTES}-${MAX_DURATION_MINUTES} dakika arasında ve 30'un katı olmalı",
            )
        }
    }
}

object SessionStatus {
    const val REQUESTED = "requested"
    const val SCHEDULED = "scheduled"
    const val COMPLETED = "completed"
    const val CANCELLED = "cancelled"
    const val REJECTED = "rejected"
    const val NO_SHOW = "no_show"
    val OCCUPYING = listOf(REQUESTED, SCHEDULED)
}

object SeriesStatus {
    const val REQUESTED = "requested"
    const val ACTIVE = "active"
    const val REJECTED = "rejected"
    const val ENDED = "ended"
}

data class LocationDto(val type: String? = null, val text: String? = null)

data class CreateSessionRequest(
    val relationshipId: UUID?,
    val startsAt: OffsetDateTime?,
    val durationMinutes: Int? = null,
    val location: LocationDto? = null,
    val repeatWeekly: Boolean? = false,
    /** Haftalık tekrarın son günü (dahil). Boşsa süresiz tekrar eder. */
    val repeatUntil: LocalDate? = null,
    /** Grup dersi: birden fazla öğrenci. Sadece hoca oluşturur, her öğrenci ayrı onaylar, tekrarlanmaz. */
    val relationshipIds: List<UUID>? = null,
)

/** startsAt: yanıtlayanın gördüğü saat; istek bu arada taşındıysa yanıt reddedilir. */
data class SessionRespondRequest(val accept: Boolean?, val startsAt: OffsetDateTime? = null)

data class RescheduleRequest(val startsAt: OffsetDateTime?)

/** startsAt: yanıtlanan yeni saat. */
data class RescheduleRespondRequest(val accept: Boolean?, val startsAt: OffsetDateTime?)

/** Hoca dersten sonra (veya ders başladıktan sonra) öğrencinin gelip gelmediğini işaretler. */
/** Grup dersinde studentId zorunludur. */
data class AddParticipantRequest(val relationshipId: UUID?)

data class AttendanceRequest(val attended: Boolean?, val studentId: UUID? = null)

/** scope: "this" = sadece bu ders, "following" = bu ve sonraki tüm dersler (seri için). */
data class CancelSessionRequest(val scope: String? = "this", val reason: String? = null)

/** status: invited, confirmed, attended, no_show, cancelled. */
data class ParticipantView(
    val userId: UUID,
    val displayName: String,
    val relationshipId: UUID?,
    val status: String,
    val creditState: String,
    /** Gruptan ayrılan için: "trainer" (hoca çıkardı) ya da "self" (kendisi ayrıldı / reddetti); aksi hâlde null. */
    val leftBy: String? = null,
)

data class SessionView(
    val id: UUID,
    val seriesId: UUID?,
    val startsAt: OffsetDateTime,
    val endsAt: OffsetDateTime,
    val status: String,
    val location: LocationDto,
    val trainer: UserRef,
    val students: List<UserRef>,
    val myRole: String,
    val requestedByMe: Boolean,
    val canRespond: Boolean,
    /** true ise bu ders onay bekleyen bir tekrarlayan seri isteğinin parçasıdır; yanıt tüm seriye uygulanır. */
    val isSeriesRequest: Boolean,
    val relationshipId: UUID?,
    /** Derse bağlı antrenmanın adı (ör. "Pull Day"); yoksa null. */
    val workoutName: String?,
    /** Bu dersin paket hakkı durumu: none (paketsiz), reserved, consumed, burned. Hocaya ilk öğrencininki gösterilir. */
    val creditState: String,
    /** true ise öğrenci şimdi iptal ederse hocanın kuralı gereği hakkı yanar. */
    val lateCancelBurnsCredit: Boolean,
    /** Hoca, ders başladıktan sonra "geldi / gelmedi" işaretleyebilir. */
    val canMarkAttendance: Boolean,
    /** Onaylanmış derste karşı tarafın onayını bekleyen yeni saat; yoksa null. */
    val proposedStartsAt: OffsetDateTime?,
    val proposedEndsAt: OffsetDateTime?,
    val proposedByMe: Boolean,
    val canReschedule: Boolean,
    val canRespondReschedule: Boolean,
    val isGroup: Boolean,
    /** Hocaya tüm katılımcılar, öğrenciye sadece kendisi (`students` de öyle). */
    val participants: List<ParticipantView>,
    /** Öğrenci için: gruptan ayrıldıysa kimin çıkardığı ("trainer" / "self"), ders iptal olmadıysa. */
    val leftBy: String? = null,
)

const val HISTORY_LIMIT = 50

/** Hocanın dolu bir saat aralığı; ders ayrıntısı içermez. */
data class BusyView(val startsAt: OffsetDateTime, val endsAt: OffsetDateTime)

/** Bir bağlantının ders metrikleri; mevcut derslerden hesaplanır. */
data class RelationshipMetrics(
    val completedTotal: Int,
    val completedThisMonth: Int,
    val noShowTotal: Int,
    /** Hakkı yanan geç iptaller. */
    val lateCancelTotal: Int,
    /** Yapılan / (yapılan + gelmeyen + geç iptal); hiç ders yoksa null. 0..1 */
    val attendanceRate: Double?,
    /** Son 8 haftada haftalık ortalama yapılan ders. */
    val weeklyAverage: Double,
    val firstSessionAt: OffsetDateTime?,
    val lastSessionAt: OffsetDateTime?,
)

class SessionService(
    private val dsl: DSLContext,
    private val relationships: RelationshipService,
    private val credits: CreditService,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val zone = SessionRules.ZONE

    /**
     * Hocanın dolu saatleri (ders ayrıntısı olmadan). Hoca her zaman görür; öğrenci sadece hoca
     * takvimi paylaştıysa. [ignore]: saati değiştirilen ders kendini dolu saymasın.
     */
    fun trainerBusy(me: User, relationshipId: UUID, from: OffsetDateTime?, to: OffsetDateTime?, ignore: UUID?): List<BusyView> {
        val rel = relationships.requireActiveForParty(me, relationshipId)
        if (rel.trainerId != me.id && !rel.calendarShared) throw forbidden("Hocan takvimini paylaşmadı")
        val start = from ?: throw badRequest("invalid_range", "from parametresi gerekli")
        val end = to ?: throw badRequest("invalid_range", "to parametresi gerekli")
        if (!end.isAfter(start)) throw badRequest("invalid_range", "to, from'dan sonra olmalı")
        if (Duration.between(start, end).toDays() > SessionRules.MAX_LIST_RANGE_DAYS) {
            throw badRequest("invalid_range", "En fazla ${SessionRules.MAX_LIST_RANGE_DAYS} günlük aralık istenebilir")
        }
        return dsl.select(SESSIONS.STARTS_AT, SESSIONS.ENDS_AT).from(SESSIONS)
            .where(SESSIONS.TRAINER_ID.eq(rel.trainerId))
            .and(SESSIONS.STATUS.`in`(SessionStatus.OCCUPYING))
            .and(SESSIONS.STARTS_AT.lt(end))
            .and(SESSIONS.ENDS_AT.gt(start))
            .let { q -> if (ignore != null) q.and(SESSIONS.ID.ne(ignore)) else q }
            .orderBy(SESSIONS.STARTS_AT)
            .fetch { BusyView(it.value1(), it.value2()) }
    }

    /** Hocanın yanıtlamadığı, saati geçmiş birebir istekleri (son 30 gün, kapatılmayanlar); "Ders yapıldı" işaretlenebilir. */
    fun unanswered(me: User): List<SessionView> {
        val now = OffsetDateTime.now(clock)
        val ids = dsl.select(SESSIONS.ID).from(SESSIONS)
            .where(SESSIONS.TRAINER_ID.eq(me.id))
            .and(SESSIONS.STATUS.eq(SessionStatus.REQUESTED))
            .and(SESSIONS.ENDS_AT.lt(now))
            .and(SESSIONS.ENDS_AT.ge(now.minusDays(app.pt.credits.NOTICE_DAYS)))
            .and(SESSIONS.UNANSWERED_DISMISSED_AT.isNull)
            .orderBy(SESSIONS.STARTS_AT.desc())
            .fetch(SESSIONS.ID)
        return byIds(me, ids).filter { it.canMarkAttendance }
    }

    /** Hoca yanıtsız kalan isteği listeden kaldırır; ders takvimde "Süresi doldu" olarak durur. */
    fun dismissUnanswered(me: User, id: UUID): List<SessionView> {
        val s = loadForParty(me, id)
        if (s.trainerId != me.id) throw forbidden("Sadece hoca kaldırabilir")
        if (s.status != SessionStatus.REQUESTED || !s.endsAt.isBefore(OffsetDateTime.now(clock))) {
            throw conflict("not_expired", "Bu istek süresi dolmuş bir istek değil")
        }
        dsl.update(SESSIONS).set(SESSIONS.UNANSWERED_DISMISSED_AT, OffsetDateTime.now(clock)).where(SESSIONS.ID.eq(id)).execute()
        return unanswered(me)
    }

    fun list(me: User, from: OffsetDateTime?, to: OffsetDateTime?): List<SessionView> {
        val start = from ?: throw badRequest("invalid_range", "from parametresi gerekli")
        val end = to ?: throw badRequest("invalid_range", "to parametresi gerekli")
        if (!end.isAfter(start)) throw badRequest("invalid_range", "to, from'dan sonra olmalı")
        if (Duration.between(start, end).toDays() > SessionRules.MAX_LIST_RANGE_DAYS) {
            throw badRequest("invalid_range", "En fazla ${SessionRules.MAX_LIST_RANGE_DAYS} günlük aralık istenebilir")
        }
        return query(
            me,
            SESSIONS.STARTS_AT.lt(end)
                .and(SESSIONS.ENDS_AT.gt(start))
                .and(SESSIONS.STATUS.ne(SessionStatus.REJECTED)),
        )
    }

    /** Bir bağlantının geçmiş dersleri (yapılan ve gelinmeyen), en yeniden eskiye, en fazla [HISTORY_LIMIT]. */
    fun history(me: User, relationshipId: UUID): List<SessionView> {
        relationships.requireParty(me, relationshipId)
        val ids = dsl.select(SESSIONS.ID)
            .from(SESSIONS)
            .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .where(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(relationshipId))
            .and(SESSIONS.STARTS_AT.lt(OffsetDateTime.now(clock)))
            .and(SESSIONS.STATUS.`in`(SessionStatus.COMPLETED, SessionStatus.NO_SHOW))
            .and(SESSION_PARTICIPANTS.STATUS.notIn("cancelled", "invited"))
            .orderBy(SESSIONS.STARTS_AT.desc())
            .limit(HISTORY_LIMIT)
            .fetch(SESSIONS.ID)
        // Grup dersinde durum, bu öğrencinin katılımına göredir.
        return byIds(me, ids).sortedByDescending { it.startsAt }.map { view ->
            val missed = view.participants.any { it.relationshipId == relationshipId && it.status == "no_show" }
            if (missed) view.copy(status = SessionStatus.NO_SHOW) else view
        }
    }

    fun metrics(me: User, relationshipId: UUID): RelationshipMetrics {
        relationships.requireParty(me, relationshipId)
        val now = OffsetDateTime.now(clock)
        val rows = dsl.select(SESSIONS.STATUS, SESSIONS.STARTS_AT, SESSION_PARTICIPANTS.CREDIT_STATE, SESSION_PARTICIPANTS.STATUS)
            .from(SESSIONS)
            .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .where(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(relationshipId))
            .and(SESSIONS.STARTS_AT.lt(now))
            .fetch()
        fun statusOf(r: org.jooq.Record) =
            ownStatus(r.get(SESSIONS.STATUS), r.get(SESSION_PARTICIPANTS.STATUS))
        val completed = rows.filter { statusOf(it) == SessionStatus.COMPLETED }.map { it.get(SESSIONS.STARTS_AT) }
        val noShow = rows.count { statusOf(it) == SessionStatus.NO_SHOW }
        val lateCancel = rows.count {
            statusOf(it) == SessionStatus.CANCELLED && it.get(SESSION_PARTICIPANTS.CREDIT_STATE) == CreditState.BURNED
        }
        val monthStart = now.atZoneSameInstant(zone).toLocalDate().withDayOfMonth(1).atStartOfDay(zone).toOffsetDateTime()
        val eightWeeksAgo = now.minusWeeks(8)
        val attended = completed.size + noShow + lateCancel
        return RelationshipMetrics(
            completedTotal = completed.size,
            completedThisMonth = completed.count { !it.isBefore(monthStart) },
            noShowTotal = noShow,
            lateCancelTotal = lateCancel,
            attendanceRate = if (attended == 0) null else completed.size.toDouble() / attended,
            weeklyAverage = completed.count { it.isAfter(eightWeeksAgo) } / 8.0,
            firstSessionAt = completed.minOrNull(),
            lastSessionAt = completed.maxOrNull(),
        )
    }

    fun get(me: User, id: UUID): SessionView {
        loadForParty(me, id)
        return byIds(me, listOf(id)).single()
    }

    fun create(me: User, body: CreateSessionRequest): List<SessionView> {
        val group = body.relationshipIds?.distinct().orEmpty()
        if (group.size > 1) return createGroup(me, body, group)
        val relationshipId = body.relationshipId ?: group.singleOrNull()
            ?: throw badRequest("invalid_body", "relationshipId gerekli")
        val rel = relationships.requireActiveForParty(me, relationshipId)
        val startsAt = body.startsAt ?: throw badRequest("invalid_start", "Başlangıç zamanı gerekli")
        val duration = body.durationMinutes ?: SessionRules.DEFAULT_DURATION_MINUTES
        SessionRules.validateSlot(startsAt, duration)
        if (!startsAt.toInstant().isAfter(clock.instant())) {
            throw badRequest("start_in_past", "Geçmiş bir saate ders eklenemez")
        }
        val location = validateLocation(body.location)
        val localStart = startsAt.atZoneSameInstant(zone)
        if (me.id == rel.studentId) {
            AvailabilityService.violation(dsl, rel.trainerId, localStart, duration)?.let { throw badRequest("outside_working_hours", it) }
        }

        val ids = dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            lockUsers(tx, rel.trainerId, rel.studentId)
            if (me.id == rel.studentId) requireCreditToRequest(tx, rel.id, localStart.toLocalDate())
            val plan = NewSession(
                trainerId = rel.trainerId,
                studentId = rel.studentId,
                relationshipId = rel.id,
                requestedBy = me.id,
                durationMinutes = duration,
                location = location,
            )
            val created = if (body.repeatWeekly == true) {
                val firstDate = localStart.toLocalDate()
                val until = body.repeatUntil
                if (until != null && until.isBefore(firstDate)) {
                    throw badRequest("invalid_repeat_until", "Tekrar bitiş tarihi ilk dersten önce olamaz")
                }
                val horizon = maxOf(horizonEnd(), firstDate)
                val generateUntil = if (until != null && until.isBefore(horizon)) until else horizon
                val seriesId = UUID.randomUUID()
                tx.insertInto(SESSION_SERIES)
                    .set(SESSION_SERIES.ID, seriesId)
                    .set(SESSION_SERIES.TRAINER_ID, rel.trainerId)
                    .set(SESSION_SERIES.RELATIONSHIP_ID, rel.id)
                    .set(SESSION_SERIES.LOCATION_TYPE, location.type)
                    .set(SESSION_SERIES.LOCATION_TEXT, location.text)
                    .set(SESSION_SERIES.WEEKDAY, localStart.dayOfWeek.value.toShort())
                    .set(SESSION_SERIES.LOCAL_START_TIME, localStart.toLocalTime())
                    .set(SESSION_SERIES.DURATION_MINUTES, duration)
                    .set(SESSION_SERIES.STARTS_ON, firstDate)
                    .set(SESSION_SERIES.ENDS_ON, until)
                    .set(SESSION_SERIES.GENERATED_UNTIL, generateUntil)
                    .set(SESSION_SERIES.STATUS, SeriesStatus.REQUESTED)
                    .set(SESSION_SERIES.REQUESTED_BY, me.id)
                    .execute()
                val starts = occurrences(firstDate, localStart.toLocalTime(), generateUntil)
                if (me.id == rel.studentId) requireWorkingHours(tx, rel.trainerId, starts, duration)
                starts.map { start -> insertSession(tx, plan, start, SessionStatus.REQUESTED, seriesId) }
            } else {
                listOf(insertSession(tx, plan, startsAt, SessionStatus.REQUESTED, seriesId = null))
            }
            val counterpart = if (me.id == rel.trainerId) rel.studentId else rel.trainerId
            val repeat = if (body.repeatWeekly == true) " · her hafta" else ""
            NotificationService.enqueue(
                tx, counterpart, "Yeni ders isteği",
                "${me.displayName} · ${NotificationService.dayTime(startsAt)}$repeat", sessionId = created.first(),
            )
            created
        }
        return byIds(me, ids)
    }

    /**
     * Grup dersi: hoca oluşturur, ders saati hemen dolu sayılır; her öğrenci kendi davetini ayrı yanıtlar
     * ve hak sadece kabul edenden ayrılır.
     */
    private fun createGroup(me: User, body: CreateSessionRequest, relationshipIds: List<UUID>): List<SessionView> {
        if (relationshipIds.size > MAX_GROUP_SIZE) {
            throw badRequest("group_too_large", "Bir derste en fazla $MAX_GROUP_SIZE öğrenci olabilir")
        }
        val rels = relationshipIds.map { relationships.requireActiveForParty(me, it) }
        if (rels.any { it.trainerId != me.id }) throw forbidden("Ortak dersi sadece hoca oluşturabilir")
        if (body.repeatWeekly == true) throw badRequest("group_no_repeat", "Ortak ders şimdilik tekrarlanamıyor")
        val startsAt = body.startsAt ?: throw badRequest("invalid_start", "Başlangıç zamanı gerekli")
        val duration = body.durationMinutes ?: SessionRules.DEFAULT_DURATION_MINUTES
        SessionRules.validateSlot(startsAt, duration)
        if (!isFuture(startsAt)) throw badRequest("start_in_past", "Geçmiş bir saate ders eklenemez")
        val location = validateLocation(body.location)
        val end = startsAt.plusMinutes(duration.toLong())

        val id = dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            lockUsers(tx, me.id, *rels.map { it.studentId }.toTypedArray())
            if (isTrainerBusy(tx, me.id, startsAt, end)) {
                throw conflict("trainer_busy", "Hocanın ${format(startsAt)} saatinde başka bir dersi var")
            }
            rels.firstOrNull { isStudentBusy(tx, it.studentId, startsAt, end) }?.let {
                val name = NotificationService.nameOf(tx, it.studentId)
                throw conflict("student_busy", "$name: ${format(startsAt)} saatinde başka bir dersi var")
            }
            val plan = NewSession(me.id, rels.first().studentId, rels.first().id, me.id, duration, location)
            val sessionId = UUID.randomUUID()
            try {
                tx.insertInto(SESSIONS)
                    .set(sessionValues(sessionId, plan, startsAt, SessionStatus.SCHEDULED, seriesId = null))
                    .execute()
            } catch (e: DataAccessException) {
                if (e.sqlStateOrNull() == SqlState.EXCLUSION_VIOLATION) {
                    throw conflict("trainer_busy", "Hocanın ${format(startsAt)} saatinde başka bir dersi var")
                }
                throw e
            }
            rels.forEach {
                insertParticipant(tx, sessionId, plan.copy(studentId = it.studentId, relationshipId = it.id), "invited")
            }
            rels.forEach {
                NotificationService.enqueue(
                    tx, it.studentId, "Ortak ders daveti",
                    "${me.displayName} · ${NotificationService.dayTime(startsAt)}", sessionId = sessionId,
                )
            }
            sessionId
        }
        return byIds(me, listOf(id))
    }

    /** Ders isteğini kabul veya ret eder. Ders onay bekleyen bir serinin parçasıysa yanıt tüm seriye uygulanır. */
    fun respond(me: User, id: UUID, body: SessionRespondRequest): List<SessionView> {
        val accept = body.accept ?: throw badRequest("invalid_body", "accept alanı gerekli")
        val session = loadForParty(me, id)
        if (isGroup(dsl, id)) return respondToInvite(me, session, accept, body.startsAt)
        if (session.status != SessionStatus.REQUESTED) throw conflict("not_pending", "Bu ders isteği artık beklemede değil")
        if (session.requestedBy == me.id) throw forbidden("Kendi gönderdiğiniz isteği yanıtlayamazsınız")
        if (body.startsAt != null && !body.startsAt.isEqual(session.startsAt)) throw timeChanged()

        val newStatus = if (accept) SessionStatus.SCHEDULED else SessionStatus.REJECTED
        val participantStatus = if (accept) "confirmed" else "cancelled"
        val now = OffsetDateTime.now(clock)
        val relIds = relationshipIdsOf(dsl, listOf(session.id)).filterNotNull()
        val creditsBefore = if (accept) credits.remainingByRelationship(relIds) else emptyMap()

        val ids = dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            val series = session.seriesId?.let {
                tx.selectFrom(SESSION_SERIES).where(SESSION_SERIES.ID.eq(it)).forUpdate().fetchSingle()
            }
            val affected = if (series != null && series.status == SeriesStatus.REQUESTED) {
                tx.update(SESSION_SERIES)
                    .set(SESSION_SERIES.STATUS, if (accept) SeriesStatus.ACTIVE else SeriesStatus.REJECTED)
                    .where(SESSION_SERIES.ID.eq(series.id))
                    .execute()
                // Yanıtlanmadan biten tekrarlar kabul edilmez (hak düşmesin), reddedilmiş sayılır.
                val open = SESSIONS.SERIES_ID.eq(series.id).and(SESSIONS.STATUS.eq(SessionStatus.REQUESTED))
                tx.update(SESSIONS)
                    .set(SESSIONS.STATUS, SessionStatus.REJECTED)
                    .set(SESSIONS.UPDATED_AT, now)
                    .where(open.and(SESSIONS.ENDS_AT.le(now)))
                    .execute()
                tx.select(SESSIONS.ID).from(SESSIONS).where(open).fetch(SESSIONS.ID)
            } else {
                listOf(session.id).filter { isFuture(session.endsAt) }
            }
            if (affected.isEmpty()) throw conflict("expired", "Bu isteğin saati geçti, artık yanıtlanamaz")
            tx.update(SESSIONS)
                .set(SESSIONS.STATUS, newStatus)
                .set(SESSIONS.UPDATED_AT, now)
                .where(SESSIONS.ID.`in`(affected))
                .execute()
            tx.update(SESSION_PARTICIPANTS)
                .set(SESSION_PARTICIPANTS.STATUS, participantStatus)
                .where(SESSION_PARTICIPANTS.SESSION_ID.`in`(affected))
                .execute()
            if (accept) credits.allocate(tx, relationshipIdsOf(tx, affected), me.id)
            val more = if (affected.size > 1) " (ve sonraki ${affected.size - 1} ders)" else ""
            NotificationService.enqueue(
                tx, session.requestedBy,
                if (accept) "Ders isteğin kabul edildi" else "Ders isteğin reddedildi",
                "${me.displayName} · ${NotificationService.dayTime(session.startsAt)}$more", sessionId = session.id,
            )
            affected
        }
        if (accept) NotificationService.notifyLowCredits(dsl, creditsBefore, credits.remainingByRelationship(relIds))
        return byIds(me, ids)
    }


    /** Öğrencinin grup dersi davetine yanıtı; reddetmek cezasızdır. */
    private fun respondToInvite(
        me: User, session: SessionsRecord, accept: Boolean, seen: OffsetDateTime?,
    ): List<SessionView> {
        if (me.id == session.trainerId) throw forbidden("Daveti sadece öğrenci yanıtlayabilir")
        val relIds = dsl.select(SESSION_PARTICIPANTS.RELATIONSHIP_ID).from(SESSION_PARTICIPANTS)
            .where(SESSION_PARTICIPANTS.SESSION_ID.eq(session.id).and(SESSION_PARTICIPANTS.STUDENT_ID.eq(me.id)))
            .fetch(SESSION_PARTICIPANTS.RELATIONSHIP_ID).filterNotNull()
        val creditsBefore = if (accept) credits.remainingByRelationship(relIds) else emptyMap()
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val locked = lockSession(tx, session.id)
            if (locked.status != SessionStatus.SCHEDULED || !isFuture(locked.endsAt)) {
                throw conflict("not_pending", "Bu davet artık yanıtlanamaz")
            }
            if (seen != null && !seen.isEqual(locked.startsAt)) throw timeChanged()
            val answered = tx.update(SESSION_PARTICIPANTS)
                .set(SESSION_PARTICIPANTS.STATUS, if (accept) "confirmed" else "cancelled")
                .set(SESSION_PARTICIPANTS.CANCELLED_BY, me.id.takeIf { !accept })
                .where(SESSION_PARTICIPANTS.SESSION_ID.eq(session.id))
                .and(SESSION_PARTICIPANTS.STUDENT_ID.eq(me.id))
                .and(SESSION_PARTICIPANTS.STATUS.eq("invited"))
                .execute()
            if (answered == 0) throw conflict("not_pending", "Bu daveti zaten yanıtladınız")
            if (accept) credits.allocate(tx, relIds, me.id) else cancelIfEmpty(tx, session.id, me.id)
            NotificationService.enqueue(
                tx, session.trainerId,
                if (accept) "Ortak derse katılacak" else "Ortak derse katılmayacak",
                "${me.displayName} · ${NotificationService.dayTime(locked.startsAt)}", sessionId = session.id,
            )
        }
        if (accept) NotificationService.notifyLowCredits(dsl, creditsBefore, credits.remainingByRelationship(relIds))
        return byIds(me, listOf(session.id))
    }

    /**
     * Öğrencinin ders istemesi için boşta hakkı olmalı. Hak onayda ayrıldığından, onay bekleyen istekler de sayılır
     * (seri tek istek). Hoca kısıtlanmaz.
     */
    private fun requireCreditToRequest(tx: DSLContext, relationshipId: UUID, date: LocalDate) {
        val free = credits.freeCredits(tx, relationshipId, date) ?: return
        if (free == 0) throw conflict("no_credit", "Paketinde bu tarih için ders hakkı kalmadı. Hocanla iletişime geç.")
        val pending = tx.select(SESSIONS.ID, SESSIONS.SERIES_ID).from(SESSIONS)
            .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .where(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(relationshipId))
            .and(SESSIONS.STATUS.eq(SessionStatus.REQUESTED))
            .and(SESSIONS.STARTS_AT.gt(OffsetDateTime.now(clock)))
            .fetch { it.value2() ?: it.value1() }
            .distinct().size
        if (pending >= free) {
            throw conflict("pending_requests", "Kalan hakkın kadar bekleyen isteğin var. Yanıtlanmasını bekle.")
        }
    }

    /** Grup dersinde kimse kalmadıysa ders iptal olur, hocanın saati boşalır. */
    private fun cancelIfEmpty(tx: DSLContext, sessionId: UUID, byUserId: UUID) {
        if (studentIds(tx, sessionId).isNotEmpty()) return
        tx.update(SESSIONS)
            .set(SESSIONS.STATUS, SessionStatus.CANCELLED)
            .set(SESSIONS.CANCELLED_BY, byUserId)
            .set(SESSIONS.UPDATED_AT, OffsetDateTime.now(clock))
            .where(SESSIONS.ID.eq(sessionId))
            .execute()
    }

    fun reschedule(me: User, id: UUID, body: RescheduleRequest): List<SessionView> {
        val startsAt = body.startsAt ?: throw badRequest("invalid_start", "Başlangıç zamanı gerekli")
        loadForParty(me, id)
        val ids = dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            val session = lockSession(tx, id)
            if (session.status !in SessionStatus.OCCUPYING || !isFuture(session.startsAt)) {
                throw conflict("not_reschedulable", "Bu dersin saati artık değiştirilemez")
            }
            val duration = Duration.between(session.startsAt, session.endsAt).toMinutes().toInt()
            SessionRules.validateSlot(startsAt, duration)
            if (!isFuture(startsAt)) throw badRequest("start_in_past", "Geçmiş bir saate ders taşınamaz")
            if (startsAt.isEqual(session.startsAt)) throw badRequest("same_time", "Ders zaten bu saatte")
            if (isGroup(tx, id)) return@transactionResult moveGroup(tx, me, session, startsAt)
            if (me.id != session.trainerId) {
                AvailabilityService.violation(tx, session.trainerId, startsAt.atZoneSameInstant(zone), duration)
                    ?.let { throw badRequest("outside_working_hours", it) }
            }
            if (session.status == SessionStatus.REQUESTED) {
                moveRequest(tx, me, session, startsAt)
            } else {
                proposeTime(tx, me, session, startsAt)
            }
        }
        return byIds(me, ids)
    }

    /** Grup dersinde hoca saati hemen taşır; öğrencilerin daveti sıfırlanır ve ayrılan haklar iade edilir. */
    private fun moveGroup(tx: DSLContext, me: User, session: SessionsRecord, startsAt: OffsetDateTime): List<UUID> {
        if (me.id != session.trainerId) throw forbidden("Ortak dersin saatini sadece hoca değiştirebilir")
        lockParticipants(tx, session)
        val end = startsAt.plus(Duration.between(session.startsAt, session.endsAt))
        requireFree(tx, session, startsAt, end, ignore = listOf(session.id))
        updateTime(tx, session.id, startsAt, end)
        val left = tx.select(SESSION_PARTICIPANTS.STUDENT_ID).from(SESSION_PARTICIPANTS)
            .where(SESSION_PARTICIPANTS.SESSION_ID.eq(session.id).and(SESSION_PARTICIPANTS.STATUS.eq("cancelled")))
            .fetch { session.id to it.value1() }.toSet()
        tx.update(SESSION_PARTICIPANTS)
            .set(SESSION_PARTICIPANTS.STATUS, "invited")
            .where(SESSION_PARTICIPANTS.SESSION_ID.eq(session.id).and(SESSION_PARTICIPANTS.STATUS.eq("confirmed")))
            .execute()
        credits.onCancelled(tx, listOf(session.id), cancelledBy = me.id, burnAllowed = false, skip = left, note = "Saat değişti")
        val change = "${NotificationService.dayTime(session.startsAt)} → ${NotificationService.dayTime(startsAt)}"
        notifyCounterpart(tx, me, session, "Ortak dersin saati değişti", change)
        return listOf(session.id)
    }

    /** Henüz onaylanmamış istek doğrudan taşınır; onay, taşıyanın karşısındaki tarafa geçer. */
    private fun moveRequest(tx: DSLContext, me: User, session: SessionsRecord, startsAt: OffsetDateTime): List<UUID> {
        val series = session.seriesId?.let {
            tx.selectFrom(SESSION_SERIES).where(SESSION_SERIES.ID.eq(it)).forUpdate().fetchSingle()
        }?.takeIf { it.status == SeriesStatus.REQUESTED }
        val rows = if (series == null) {
            listOf(session)
        } else {
            tx.selectFrom(SESSIONS)
                .where(SESSIONS.SERIES_ID.eq(series.id))
                .and(SESSIONS.STATUS.eq(SessionStatus.REQUESTED))
                .orderBy(SESSIONS.STARTS_AT)
                .forUpdate()
                .fetch()
        }
        val target = startsAt.atZoneSameInstant(zone)
        val days = ChronoUnit.DAYS.between(session.startsAt.atZoneSameInstant(zone).toLocalDate(), target.toLocalDate())
        val moves = rows.map { row ->
            val date = row.startsAt.atZoneSameInstant(zone).toLocalDate().plusDays(days)
            row to ZonedDateTime.of(date, target.toLocalTime(), zone).toOffsetDateTime()
        }
        if (me.id != session.trainerId) {
            requireWorkingHours(tx, session.trainerId, moves.map { it.second }, Duration.between(session.startsAt, session.endsAt).toMinutes().toInt())
        }
        lockParticipants(tx, session)
        val ids = rows.map { it.id }
        // Serinin dersleri birbirinin eski saatine taşınabilir; kısıta takılmamak için taşıma yönünün ucundan başlanır.
        for ((row, start) in if (startsAt.isAfter(session.startsAt)) moves.asReversed() else moves) {
            val end = start.plusMinutes(Duration.between(row.startsAt, row.endsAt).toMinutes())
            requireFree(tx, row, start, end, ignore = ids)
            updateTime(tx, row.id, start, end)
            tx.update(SESSIONS)
                .set(SESSIONS.REQUESTED_BY, me.id)
                .set(SESSIONS.ORIGINAL_STARTS_AT, row.seriesId?.let { start })
                .where(SESSIONS.ID.eq(row.id))
                .execute()
        }
        if (series != null) {
            tx.update(SESSION_SERIES)
                .set(SESSION_SERIES.WEEKDAY, target.dayOfWeek.value.toShort())
                .set(SESSION_SERIES.LOCAL_START_TIME, target.toLocalTime())
                .set(SESSION_SERIES.STARTS_ON, series.startsOn.plusDays(days))
                .set(SESSION_SERIES.ENDS_ON, series.endsOn?.plusDays(days))
                .set(SESSION_SERIES.GENERATED_UNTIL, series.generatedUntil.plusDays(days))
                .set(SESSION_SERIES.REQUESTED_BY, me.id)
                .where(SESSION_SERIES.ID.eq(series.id))
                .execute()
        }
        notifyCounterpart(tx, me, session, "Ders isteğinin saati değişti", NotificationService.dayTime(startsAt))
        return ids
    }

    /** Onaylanmış derste yeni saat önerilir; karşı taraf onaylayana kadar eski saat geçerlidir. */
    private fun proposeTime(tx: DSLContext, me: User, session: SessionsRecord, startsAt: OffsetDateTime): List<UUID> {
        if (hasOpenProposal(session) && session.proposedBy != me.id) {
            throw conflict("proposal_pending", "Önce karşı tarafın saat değişikliği isteğini yanıtlayın")
        }
        lockParticipants(tx, session)
        val end = startsAt.plus(Duration.between(session.startsAt, session.endsAt))
        requireFree(tx, session, startsAt, end, ignore = listOf(session.id))
        tx.update(SESSIONS)
            .set(SESSIONS.PROPOSED_STARTS_AT, startsAt)
            .set(SESSIONS.PROPOSED_BY, me.id)
            .set(SESSIONS.UPDATED_AT, OffsetDateTime.now(clock))
            .where(SESSIONS.ID.eq(session.id))
            .execute()
        val change = "${NotificationService.dayTime(session.startsAt)} → ${NotificationService.dayTime(startsAt)}"
        notifyCounterpart(tx, me, session, "Saat değişikliği isteği", change)
        return listOf(session.id)
    }

    fun respondReschedule(me: User, id: UUID, body: RescheduleRespondRequest): SessionView {
        val accept = body.accept ?: throw badRequest("invalid_body", "accept alanı gerekli")
        val seen = body.startsAt ?: throw badRequest("invalid_start", "Başlangıç zamanı gerekli")
        loadForParty(me, id)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val session = lockSession(tx, id)
            if (!hasOpenProposal(session)) throw conflict("not_pending", "Bekleyen bir saat değişikliği yok")
            val proposedBy = session.proposedBy!!
            if (proposedBy == me.id) throw forbidden("Kendi gönderdiğiniz isteği yanıtlayamazsınız")
            val start = session.proposedStartsAt!!
            if (!seen.isEqual(start)) throw timeChanged()
            if (accept) {
                lockParticipants(tx, session)
                val end = start.plus(Duration.between(session.startsAt, session.endsAt))
                requireFree(tx, session, start, end, ignore = listOf(id))
                updateTime(tx, id, start, end)
                if (session.seriesId != null) {
                    tx.update(SESSIONS).set(SESSIONS.IS_EXCEPTION, true).where(SESSIONS.ID.eq(id)).execute()
                }
                credits.releaseExpired(tx, id, me.id)
                credits.allocate(tx, relationshipIdsOf(tx, listOf(id)), me.id)
            } else {
                clearProposal(tx, id)
            }
            NotificationService.enqueue(
                tx, proposedBy,
                if (accept) "Saat değişikliği kabul edildi" else "Saat değişikliği reddedildi",
                "${me.displayName} · ${NotificationService.dayTime(if (accept) start else session.startsAt)}", sessionId = id,
            )
        }
        return byIds(me, listOf(id)).single()
    }

    fun withdrawReschedule(me: User, id: UUID): SessionView {
        loadForParty(me, id)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val session = lockSession(tx, id)
            if (!hasOpenProposal(session)) throw conflict("not_pending", "Bekleyen bir saat değişikliği yok")
            if (session.proposedBy != me.id) throw forbidden("Sadece isteği gönderen geri çekebilir")
            clearProposal(tx, id)
            notifyCounterpart(
                tx, me, session, "Saat değişikliği isteği geri çekildi",
                "Ders ${NotificationService.dayTime(session.startsAt)} saatinde kalıyor",
            )
        }
        return byIds(me, listOf(id)).single()
    }

    /** Eski ya da önerilen saat geçtiyse teklif kendiliğinden düşer. */
    private fun hasOpenProposal(s: SessionsRecord): Boolean =
        s.status == SessionStatus.SCHEDULED && s.proposedStartsAt != null && isFuture(s.startsAt) && isFuture(s.proposedStartsAt)

    /**
     * Öğrencinin istediği her dersin hocanın çalışma saatine sığdığını kontrol eder. Seride haftaya özel çalışma düzeni
     * olan haftalar farklı olabileceği için her hafta ayrı bakılır; birden fazla dersse hata mesajı tarihi söyler.
     */
    private fun requireWorkingHours(tx: DSLContext, trainerId: UUID, starts: List<OffsetDateTime>, durationMinutes: Int) {
        for (start in starts) {
            val local = start.atZoneSameInstant(zone)
            val problem = AvailabilityService.violation(tx, trainerId, local, durationMinutes) ?: continue
            val prefix = if (starts.size > 1) "${local.format(DATE)} dersi: " else ""
            throw badRequest("outside_working_hours", prefix + problem)
        }
    }

    private fun isFuture(time: OffsetDateTime) = time.toInstant().isAfter(clock.instant())

    private fun timeChanged() = conflict("time_changed", "Dersin saati bu arada değişti. Ekranı yenileyip tekrar bakın.")

    private fun lockSession(tx: DSLContext, id: UUID): SessionsRecord =
        tx.selectFrom(SESSIONS).where(SESSIONS.ID.eq(id)).forUpdate().fetchSingle()

    private fun studentIds(tx: DSLContext, sessionId: UUID): List<UUID> =
        tx.select(SESSION_PARTICIPANTS.STUDENT_ID).from(SESSION_PARTICIPANTS)
            .where(SESSION_PARTICIPANTS.SESSION_ID.eq(sessionId))
            .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
            .fetch { it.value1() }

    private fun isGroup(tx: DSLContext, sessionId: UUID): Boolean =
        tx.fetchCount(SESSION_PARTICIPANTS, SESSION_PARTICIPANTS.SESSION_ID.eq(sessionId)) > 1

    private fun lockParticipants(tx: DSLContext, session: SessionsRecord) =
        lockUsers(tx, session.trainerId, *studentIds(tx, session.id).toTypedArray())

    private fun requireFree(tx: DSLContext, session: SessionsRecord, start: OffsetDateTime, end: OffsetDateTime, ignore: List<UUID>) {
        if (isTrainerBusy(tx, session.trainerId, start, end, ignore)) {
            throw conflict("trainer_busy", "Hocanın ${format(start)} saatinde başka bir dersi var")
        }
        if (studentIds(tx, session.id).any { isStudentBusy(tx, it, start, end, ignore) }) {
            throw conflict("student_busy", "Öğrencinin ${format(start)} saatinde başka bir dersi var")
        }
    }

    /** Dersi taşır, bekleyen teklifi siler; hatırlatma yeni saate göre yeniden gider. */
    private fun updateTime(tx: DSLContext, id: UUID, start: OffsetDateTime, end: OffsetDateTime) {
        tx.update(SESSIONS)
            .set(SESSIONS.STARTS_AT, start)
            .set(SESSIONS.ENDS_AT, end)
            .setNull(SESSIONS.REMINDER_SENT_AT)
            .setNull(SESSIONS.PROPOSED_STARTS_AT)
            .setNull(SESSIONS.PROPOSED_BY)
            .set(SESSIONS.UPDATED_AT, OffsetDateTime.now(clock))
            .where(SESSIONS.ID.eq(id))
            .execute()
    }

    private fun clearProposal(tx: DSLContext, id: UUID) {
        tx.update(SESSIONS)
            .setNull(SESSIONS.PROPOSED_STARTS_AT)
            .setNull(SESSIONS.PROPOSED_BY)
            .set(SESSIONS.UPDATED_AT, OffsetDateTime.now(clock))
            .where(SESSIONS.ID.eq(id))
            .execute()
    }

    private fun notifyCounterpart(tx: DSLContext, me: User, session: SessionsRecord, title: String, detail: String) {
        val others = if (me.id == session.trainerId) studentIds(tx, session.id) else listOf(session.trainerId)
        others.forEach { NotificationService.enqueue(tx, it, title, "${me.displayName} · $detail", sessionId = session.id) }
    }

    fun cancel(me: User, id: UUID, body: CancelSessionRequest): List<SessionView> {
        val scope = body.scope ?: "this"
        if (scope != "this" && scope != "following") {
            throw badRequest("invalid_scope", "scope 'this' veya 'following' olmalı")
        }
        val reason = body.reason?.trim()?.take(500)?.ifEmpty { null }
        val session = loadForParty(me, id)
        if (session.status !in SessionStatus.OCCUPYING) throw conflict("not_cancellable", "Bu ders iptal edilebilir durumda değil")
        if (!session.startsAt.toInstant().isAfter(clock.instant())) {
            throw badRequest("session_started", "Başlamış veya geçmiş bir ders iptal edilemez")
        }
        val now = OffsetDateTime.now(clock)
        if (me.id != session.trainerId && isGroup(dsl, session.id)) return cancelOwn(me, session, reason)

        val ids = dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            val affected = when (scope) {
                "this" -> listOf(session.id)
                else -> {
                    val seriesId = session.seriesId
                        ?: throw badRequest("not_series", "Bu ders tekrarlayan bir serinin parçası değil")
                    val series = tx.selectFrom(SESSION_SERIES).where(SESSION_SERIES.ID.eq(seriesId)).forUpdate().fetchSingle()
                    val fromDate = (session.originalStartsAt ?: session.startsAt).atZoneSameInstant(zone).toLocalDate()
                    val newEnd = fromDate.minusDays(1)
                    tx.update(SESSION_SERIES)
                        .set(SESSION_SERIES.ENDS_ON, newEnd)
                        .set(SESSION_SERIES.STATUS, if (newEnd.isBefore(series.startsOn)) SeriesStatus.ENDED else series.status)
                        .where(SESSION_SERIES.ID.eq(seriesId))
                        .execute()
                    tx.select(SESSIONS.ID).from(SESSIONS)
                        .where(SESSIONS.SERIES_ID.eq(seriesId))
                        .and(SESSIONS.ORIGINAL_STARTS_AT.ge(session.originalStartsAt ?: session.startsAt))
                        .and(SESSIONS.STATUS.`in`(SessionStatus.OCCUPYING))
                        .fetch(SESSIONS.ID)
                }
            }
            // Grup dersinden daha önce ayrılanların yanan hakkı, hoca dersi iptal edince geri dönmez.
            val alreadyLeft = tx.select(SESSION_PARTICIPANTS.SESSION_ID, SESSION_PARTICIPANTS.STUDENT_ID)
                .from(SESSION_PARTICIPANTS)
                .where(SESSION_PARTICIPANTS.SESSION_ID.`in`(affected))
                .and(SESSION_PARTICIPANTS.STATUS.eq("cancelled"))
                .fetch { it.value1() to it.value2() }.toSet()
            val notified = studentIds(tx, session.id)
            tx.update(SESSIONS)
                .set(SESSIONS.STATUS, SessionStatus.CANCELLED)
                .set(SESSIONS.CANCELLED_BY, me.id)
                .set(SESSIONS.CANCEL_REASON, reason)
                .set(SESSIONS.IS_EXCEPTION, DSL.`when`(SESSIONS.SERIES_ID.isNotNull, true).otherwise(false))
                .set(SESSIONS.UPDATED_AT, now)
                .where(SESSIONS.ID.`in`(affected))
                .execute()
            tx.update(SESSION_PARTICIPANTS)
                .set(SESSION_PARTICIPANTS.STATUS, "cancelled")
                .set(SESSION_PARTICIPANTS.CANCELLED_BY, me.id)
                .where(SESSION_PARTICIPANTS.SESSION_ID.`in`(affected))
                .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
                .execute()
            credits.onCancelled(tx, affected, cancelledBy = me.id, skip = alreadyLeft)
            val others = if (me.id == session.trainerId) notified else listOf(session.trainerId)
            val more = if (affected.size > 1) " (ve sonraki ${affected.size - 1} ders)" else ""
            val why = reason?.let { " · $it" } ?: ""
            others.forEach {
                NotificationService.enqueue(
                    tx, it, "Ders iptal edildi",
                    "${me.displayName} · ${NotificationService.dayTime(session.startsAt)}$more$why", sessionId = session.id,
                )
            }
            affected
        }
        return byIds(me, ids)
    }

    /** Grup dersinden ayrılma: ders diğerleriyle devam eder, hak kuralı sadece ayrılana uygulanır. */
    private fun cancelOwn(me: User, session: SessionsRecord, reason: String?): List<SessionView> {
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val locked = lockSession(tx, session.id)
            val left = tx.update(SESSION_PARTICIPANTS)
                .set(SESSION_PARTICIPANTS.STATUS, "cancelled")
                .set(SESSION_PARTICIPANTS.CANCELLED_BY, me.id)
                .where(SESSION_PARTICIPANTS.SESSION_ID.eq(session.id))
                .and(SESSION_PARTICIPANTS.STUDENT_ID.eq(me.id))
                .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
                .execute()
            if (left == 0) throw conflict("not_cancellable", "Bu dersten zaten ayrıldınız")
            credits.onCancelled(tx, listOf(session.id), cancelledBy = me.id, only = me.id)
            cancelIfEmpty(tx, session.id, me.id)
            val why = reason?.let { " · $it" } ?: ""
            NotificationService.enqueue(
                tx, session.trainerId, "Ortak dersten ayrılan var",
                "${me.displayName} · ${NotificationService.dayTime(locked.startsAt)}$why", sessionId = session.id,
            )
        }
        return byIds(me, listOf(session.id))
    }

    /**
     * Hoca, ders başladıktan sonra öğrencinin gelip gelmediğini işaretler.
     * Gelmedi: hak hocanın kuralına göre yanar veya iade edilir. Geldi: ders tamamlanır ve hak kullanılır
     * (yanlışlıkla "gelmedi" denmiş bir ders de böyle düzeltilir).
     */
    fun attendance(me: User, id: UUID, body: AttendanceRequest): SessionView {
        val attended = body.attended ?: throw badRequest("invalid_body", "attended alanı gerekli")
        val session = loadForParty(me, id)
        if (session.trainerId != me.id) throw forbidden("Yoklamayı sadece hoca işaretleyebilir")
        // Yanıtlanmadan biten isteği hoca "yapıldı" diye işleyebilir; onaylanmamış derse gelmeme cezası yoktur.
        val missedRequest = session.status == SessionStatus.REQUESTED && !isFuture(session.endsAt)
        if (session.status !in ATTENDANCE_STATUSES && !(missedRequest && attended)) {
            throw conflict("not_markable", "Bu ders için yoklama işaretlenemez")
        }
        if (missedRequest) requireActiveRelationships(id)
        if (session.startsAt.toInstant().isAfter(clock.instant())) {
            throw conflict("not_started", "Yoklama ders başladıktan sonra işaretlenebilir")
        }
        val now = OffsetDateTime.now(clock)
        if (isGroup(dsl, id)) {
            val studentId = body.studentId ?: throw badRequest("invalid_body", "Ortak derste studentId gerekli")
            markInGroup(id, session.trainerId, studentId, attended)
            return byIds(me, listOf(id)).single()
        }
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            tx.selectFrom(SESSIONS).where(SESSIONS.ID.eq(id)).forUpdate().fetchSingle()
            if (attended) {
                tx.update(SESSIONS)
                    .set(SESSIONS.STATUS, SessionStatus.COMPLETED)
                    .set(SESSIONS.UPDATED_AT, now)
                    .where(SESSIONS.ID.eq(id))
                    .execute()
                tx.update(SESSION_PARTICIPANTS)
                    .set(SESSION_PARTICIPANTS.STATUS, "attended")
                    .where(SESSION_PARTICIPANTS.SESSION_ID.eq(id))
                    .execute()
                credits.onCompleted(tx, listOf(id))
                if (missedRequest) {
                    val used = tx.fetchExists(
                        tx.selectFrom(SESSION_PARTICIPANTS).where(SESSION_PARTICIPANTS.SESSION_ID.eq(id))
                            .and(SESSION_PARTICIPANTS.CREDIT_STATE.eq(CreditState.CONSUMED)),
                    )
                    studentIds(tx, id).forEach {
                        NotificationService.enqueue(
                            tx, it, "Ders yapıldı olarak işaretlendi",
                            "${me.displayName} · ${NotificationService.dayTime(session.startsAt)}" +
                                if (used) " · paketinden 1 hak düştü" else "",
                            sessionId = id,
                        )
                    }
                }
            } else if (session.status != SessionStatus.NO_SHOW) {
                tx.update(SESSIONS)
                    .set(SESSIONS.STATUS, SessionStatus.NO_SHOW)
                    .set(SESSIONS.UPDATED_AT, now)
                    .where(SESSIONS.ID.eq(id))
                    .execute()
                tx.update(SESSION_PARTICIPANTS)
                    .set(SESSION_PARTICIPANTS.STATUS, "no_show")
                    .where(SESSION_PARTICIPANTS.SESSION_ID.eq(id))
                    .execute()
                credits.onNoShow(tx, id, session.trainerId)
            }
        }
        return byIds(me, listOf(id)).single()
    }

    private fun requireActiveRelationships(sessionId: UUID) {
        val ended = dsl.fetchExists(
            dsl.selectOne().from(SESSION_PARTICIPANTS)
                .join(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(SESSION_PARTICIPANTS.RELATIONSHIP_ID))
                .where(SESSION_PARTICIPANTS.SESSION_ID.eq(sessionId))
                .and(RELATIONSHIPS.STATUS.ne(RelationshipStatus.ACTIVE)),
        )
        if (ended) throw conflict("not_markable", "Bu öğrenciyle çalışma sona ermiş")
    }

    /** İlk işaretlemede ders tamamlanır ve herkes gelmiş sayılır; hoca gelmeyenleri tek tek işaretler. */
    private fun markInGroup(id: UUID, trainerId: UUID, studentId: UUID, attended: Boolean) {
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val session = lockSession(tx, id)
            val one = SESSION_PARTICIPANTS.SESSION_ID.eq(id).and(SESSION_PARTICIPANTS.STUDENT_ID.eq(studentId))
            val current = tx.select(SESSION_PARTICIPANTS.STATUS).from(SESSION_PARTICIPANTS).where(one)
                .fetchOne(SESSION_PARTICIPANTS.STATUS) ?: throw notFound("Öğrenci bu derste yok")
            if (current == "cancelled") throw conflict("not_markable", "Öğrenci bu dersten ayrılmış")
            if (current == "invited" && !attended) {
                throw conflict("not_markable", "Öğrenci daveti kabul etmedi; gelmediyse işaretlemeye gerek yok")
            }
            if (session.status == SessionStatus.SCHEDULED) {
                tx.update(SESSIONS)
                    .set(SESSIONS.STATUS, SessionStatus.COMPLETED)
                    .set(SESSIONS.UPDATED_AT, OffsetDateTime.now(clock))
                    .where(SESSIONS.ID.eq(id))
                    .execute()
                tx.update(SESSION_PARTICIPANTS)
                    .set(SESSION_PARTICIPANTS.STATUS, "attended")
                    .where(SESSION_PARTICIPANTS.SESSION_ID.eq(id))
                    .and(SESSION_PARTICIPANTS.STATUS.eq("confirmed"))
                    .execute()
            }
            tx.update(SESSION_PARTICIPANTS).set(SESSION_PARTICIPANTS.STATUS, if (attended) "attended" else "no_show").where(one).execute()
            if (!attended) credits.onNoShow(tx, id, trainerId, studentId)
            credits.onCompleted(tx, listOf(id))
        }
    }

    /**
     * Aktif serilerin derslerini görünür pencerenin sonuna kadar üretir. Zamanlanmış iş olarak düzenli çalışır.
     * Çakışan bir hafta varsa o hafta atlanır (dersi sonradan elle eklemek gerekir).
     */
    fun extendSeries(): Int {
        val horizon = horizonEnd()
        val due = dsl.selectFrom(SESSION_SERIES)
            .where(SESSION_SERIES.STATUS.eq(SeriesStatus.ACTIVE))
            .and(SESSION_SERIES.GENERATED_UNTIL.lt(horizon))
            .and(SESSION_SERIES.ENDS_ON.isNull.or(SESSION_SERIES.GENERATED_UNTIL.lt(SESSION_SERIES.ENDS_ON)))
            .fetch()
        var created = 0
        for (series in due) {
            created += dsl.transactionResult { cfg -> extendOne(cfg.dsl(), series, horizon) }
        }
        return created
    }

    /** Bitiş saati geçmiş planlı dersleri "tamamlandı" yapar. */
    fun completePastSessions(): Int {
        val now = OffsetDateTime.now(clock)
        return dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            val ids = tx.update(SESSIONS)
                .set(SESSIONS.STATUS, SessionStatus.COMPLETED)
                .set(SESSIONS.UPDATED_AT, now)
                .where(SESSIONS.STATUS.eq(SessionStatus.SCHEDULED))
                .and(SESSIONS.ENDS_AT.lt(now))
                .returning(SESSIONS.ID)
                .fetch(SESSIONS.ID)
            if (ids.isNotEmpty()) {
                tx.update(SESSION_PARTICIPANTS)
                    .set(SESSION_PARTICIPANTS.STATUS, "attended")
                    .where(SESSION_PARTICIPANTS.SESSION_ID.`in`(ids))
                    .and(SESSION_PARTICIPANTS.STATUS.eq("confirmed"))
                    .execute()
                credits.onCompleted(tx, ids)
            }
            ids.size
        }
    }

    private fun extendOne(tx: DSLContext, series: SessionSeriesRecord, horizon: LocalDate): Int {
        val locked = tx.selectFrom(SESSION_SERIES).where(SESSION_SERIES.ID.eq(series.id)).forUpdate().fetchSingle()
        val until = locked.endsOn?.takeIf { it.isBefore(horizon) } ?: horizon
        if (!locked.generatedUntil.isBefore(until)) return 0
        val rel = locked.relationshipId?.let {
            tx.selectFrom(RELATIONSHIPS).where(RELATIONSHIPS.ID.eq(it)).fetchOne()
        } ?: return 0

        var first = locked.startsOn
        while (!first.isAfter(locked.generatedUntil)) first = first.plusWeeks(1)

        val plan = NewSession(
            trainerId = locked.trainerId,
            studentId = rel.studentId,
            relationshipId = rel.id,
            requestedBy = locked.requestedBy,
            durationMinutes = locked.durationMinutes,
            location = LocationDto(locked.locationType, locked.locationText),
        )
        var created = 0
        for (start in occurrences(first, locked.localStartTime, until)) {
            val end = start.plusMinutes(plan.durationMinutes.toLong())
            if (isTrainerBusy(tx, plan.trainerId, start, end) || isStudentBusy(tx, plan.studentId, start, end)) continue
            val id = UUID.randomUUID()
            val inserted = tx.insertInto(SESSIONS)
                .set(sessionValues(id, plan, start, SessionStatus.SCHEDULED, locked.id))
                .onConflictDoNothing()
                .execute()
            if (inserted == 1) {
                insertParticipant(tx, id, plan, "confirmed")
                created++
            }
        }
        tx.update(SESSION_SERIES)
            .set(SESSION_SERIES.GENERATED_UNTIL, until)
            .where(SESSION_SERIES.ID.eq(locked.id))
            .execute()
        if (created > 0) credits.allocate(tx, listOf(rel.id), null)
        return created
    }

    private data class NewSession(
        val trainerId: UUID,
        val studentId: UUID,
        val relationshipId: UUID,
        val requestedBy: UUID,
        val durationMinutes: Int,
        val location: LocationDto,
    )

    private fun insertSession(
        tx: DSLContext,
        plan: NewSession,
        start: OffsetDateTime,
        status: String,
        seriesId: UUID?,
    ): UUID {
        val end = start.plusMinutes(plan.durationMinutes.toLong())
        if (isTrainerBusy(tx, plan.trainerId, start, end)) {
            throw conflict("trainer_busy", "Hocanın ${format(start)} saatinde başka bir dersi var")
        }
        if (isStudentBusy(tx, plan.studentId, start, end)) {
            throw conflict("student_busy", "Öğrencinin ${format(start)} saatinde başka bir dersi var")
        }
        val id = UUID.randomUUID()
        try {
            tx.insertInto(SESSIONS).set(sessionValues(id, plan, start, status, seriesId)).execute()
        } catch (e: DataAccessException) {
            // Aynı anda gelen iki istek ön kontrolü birlikte geçerse veritabanı kısıtı yakalar.
            if (e.sqlStateOrNull() == SqlState.EXCLUSION_VIOLATION) {
                throw conflict("trainer_busy", "Hocanın ${format(start)} saatinde başka bir dersi var")
            }
            throw e
        }
        insertParticipant(tx, id, plan, if (status == SessionStatus.SCHEDULED) "confirmed" else "invited")
        return id
    }

    private fun sessionValues(id: UUID, plan: NewSession, start: OffsetDateTime, status: String, seriesId: UUID?) =
        mapOf(
            SESSIONS.ID to id,
            SESSIONS.SERIES_ID to seriesId,
            SESSIONS.ORIGINAL_STARTS_AT to seriesId?.let { start },
            SESSIONS.TRAINER_ID to plan.trainerId,
            SESSIONS.STARTS_AT to start,
            SESSIONS.ENDS_AT to start.plusMinutes(plan.durationMinutes.toLong()),
            SESSIONS.STATUS to status,
            SESSIONS.LOCATION_TYPE to plan.location.type,
            SESSIONS.LOCATION_TEXT to plan.location.text,
            SESSIONS.REQUESTED_BY to plan.requestedBy,
        )

    /** Hoca grup dersine öğrenci ekler ya da ayrılanı yeniden davet eder; öğrenci yine onaylar. */
    fun addParticipant(me: User, id: UUID, body: AddParticipantRequest): SessionView {
        val relationshipId = body.relationshipId ?: throw badRequest("invalid_body", "relationshipId gerekli")
        val rel = relationships.requireActiveForParty(me, relationshipId)
        requireOwnGroup(me, id)
        if (rel.trainerId != me.id) throw forbidden("Sadece kendi öğrencinizi ekleyebilirsiniz")
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUsers(tx, me.id, rel.studentId)
            val session = lockSession(tx, id)
            if (session.status != SessionStatus.SCHEDULED || !isFuture(session.endsAt)) {
                throw conflict("not_editable", "Bu dersin katılımcıları artık değiştirilemez")
            }
            val own = SESSION_PARTICIPANTS.SESSION_ID.eq(id).and(SESSION_PARTICIPANTS.STUDENT_ID.eq(rel.studentId))
            val current = tx.select(SESSION_PARTICIPANTS.STATUS).from(SESSION_PARTICIPANTS).where(own)
                .fetchOne(SESSION_PARTICIPANTS.STATUS)
            if (current != null && current != "cancelled") throw conflict("already_added", "Öğrenci zaten bu derste")
            if (studentIds(tx, id).size >= MAX_GROUP_SIZE) {
                throw badRequest("group_too_large", "Bir derste en fazla $MAX_GROUP_SIZE öğrenci olabilir")
            }
            if (isStudentBusy(tx, rel.studentId, session.startsAt, session.endsAt, ignore = listOf(id))) {
                val name = NotificationService.nameOf(tx, rel.studentId)
                throw conflict("student_busy", "$name: ${format(session.startsAt)} saatinde başka bir dersi var")
            }
            if (current == null) {
                tx.insertInto(SESSION_PARTICIPANTS)
                    .set(SESSION_PARTICIPANTS.SESSION_ID, id)
                    .set(SESSION_PARTICIPANTS.STUDENT_ID, rel.studentId)
                    .set(SESSION_PARTICIPANTS.RELATIONSHIP_ID, rel.id)
                    .set(SESSION_PARTICIPANTS.STATUS, "invited")
                    .execute()
            } else {
                tx.update(SESSION_PARTICIPANTS)
                    .set(SESSION_PARTICIPANTS.STATUS, "invited")
                    .setNull(SESSION_PARTICIPANTS.CANCELLED_BY)
                    .set(SESSION_PARTICIPANTS.RELATIONSHIP_ID, rel.id)
                    .where(own)
                    .execute()
            }
            NotificationService.enqueue(
                tx, rel.studentId, "Ortak ders daveti",
                "${me.displayName} · ${NotificationService.dayTime(session.startsAt)}", sessionId = id,
            )
        }
        return byIds(me, listOf(id)).single()
    }

    /** Hoca öğrenciyi ders başlamadan çıkarır; ayrılan hak cezasız geri döner. Kimse kalmazsa ders iptal olur. */
    fun removeParticipant(me: User, id: UUID, studentId: UUID): SessionView {
        requireOwnGroup(me, id)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val session = lockSession(tx, id)
            if (session.status != SessionStatus.SCHEDULED || !isFuture(session.startsAt)) {
                throw conflict("not_editable", "Ders başladıktan sonra öğrenci çıkarılamaz")
            }
            val removed = tx.update(SESSION_PARTICIPANTS)
                .set(SESSION_PARTICIPANTS.STATUS, "cancelled")
                .set(SESSION_PARTICIPANTS.CANCELLED_BY, me.id)
                .where(SESSION_PARTICIPANTS.SESSION_ID.eq(id).and(SESSION_PARTICIPANTS.STUDENT_ID.eq(studentId)))
                .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
                .execute()
            if (removed == 0) throw notFound("Öğrenci bu derste yok")
            credits.onCancelled(
                tx, listOf(id), cancelledBy = me.id, burnAllowed = false, only = studentId, note = "Dersten çıkarıldı",
            )
            cancelIfEmpty(tx, id, me.id)
            NotificationService.enqueue(
                tx, studentId, "Ortak dersten çıkarıldın",
                "${me.displayName} · ${NotificationService.dayTime(session.startsAt)}", sessionId = id,
            )
        }
        return byIds(me, listOf(id)).single()
    }

    private fun requireOwnGroup(me: User, id: UUID) {
        val session = loadForParty(me, id)
        if (session.trainerId != me.id) throw forbidden("Katılımcıları sadece hoca değiştirebilir")
        if (!isGroup(dsl, id)) throw conflict("not_group", "Bu ders tek öğrencili")
    }

    private fun insertParticipant(tx: DSLContext, sessionId: UUID, plan: NewSession, status: String) {
        tx.insertInto(SESSION_PARTICIPANTS)
            .set(SESSION_PARTICIPANTS.SESSION_ID, sessionId)
            .set(SESSION_PARTICIPANTS.STUDENT_ID, plan.studentId)
            .set(SESSION_PARTICIPANTS.RELATIONSHIP_ID, plan.relationshipId)
            .set(SESSION_PARTICIPANTS.STATUS, status)
            .execute()
    }

    private fun isTrainerBusy(
        tx: DSLContext, trainerId: UUID, start: OffsetDateTime, end: OffsetDateTime, ignore: List<UUID> = emptyList(),
    ) =
        tx.fetchExists(
            DSL.selectOne().from(SESSIONS)
                .where(SESSIONS.TRAINER_ID.eq(trainerId))
                .and(SESSIONS.STATUS.`in`(SessionStatus.OCCUPYING))
                .and(SESSIONS.STARTS_AT.lt(end))
                .and(SESSIONS.ENDS_AT.gt(start))
                .and(SESSIONS.ID.notIn(ignore)),
        )

    private fun isStudentBusy(
        tx: DSLContext, studentId: UUID, start: OffsetDateTime, end: OffsetDateTime, ignore: List<UUID> = emptyList(),
    ) =
        tx.fetchExists(
            DSL.selectOne().from(SESSIONS)
                .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
                .where(SESSION_PARTICIPANTS.STUDENT_ID.eq(studentId))
                .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
                .and(SESSIONS.STATUS.`in`(SessionStatus.OCCUPYING))
                .and(SESSIONS.STARTS_AT.lt(end))
                .and(SESSIONS.ENDS_AT.gt(start))
                .and(SESSIONS.ID.notIn(ignore)),
        )

    private fun relationshipIdsOf(tx: DSLContext, sessionIds: List<UUID>): List<UUID?> =
        if (sessionIds.isEmpty()) emptyList()
        else tx.selectDistinct(SESSION_PARTICIPANTS.RELATIONSHIP_ID).from(SESSION_PARTICIPANTS)
            .where(SESSION_PARTICIPANTS.SESSION_ID.`in`(sessionIds))
            .fetch(SESSION_PARTICIPANTS.RELATIONSHIP_ID)

    /** Hoca ve öğrencinin satırlarını kilitler; aynı kişiler için eş zamanlı ders eklemeleri sıraya girer. */
    private fun lockUsers(tx: DSLContext, vararg ids: UUID) {
        tx.select(USERS.ID).from(USERS)
            .where(USERS.ID.`in`(*ids))
            .orderBy(USERS.ID)
            .forUpdate()
            .fetch()
    }

    private fun validateLocation(location: LocationDto?): LocationDto {
        val type = location?.type ?: "gym"
        if (type !in setOf("gym", "online", "other")) {
            throw badRequest("invalid_location", "Lokasyon türü 'gym', 'online' veya 'other' olmalı")
        }
        val text = location?.text?.trim()?.ifEmpty { null }
        if (text != null && text.length > 500) throw badRequest("invalid_location", "Lokasyon metni en fazla 500 karakter olabilir")
        return LocationDto(type, text)
    }

    private fun occurrences(firstDate: LocalDate, time: LocalTime, until: LocalDate): List<OffsetDateTime> =
        generateSequence(firstDate) { it.plusWeeks(1) }
            .takeWhile { !it.isAfter(until) }
            .map { ZonedDateTime.of(it, time, zone).toOffsetDateTime() }
            .toList()

    private fun horizonEnd(): LocalDate =
        clock.instant().atZone(zone).toLocalDate().plusWeeks(SessionRules.HORIZON_WEEKS)

    private fun format(time: OffsetDateTime): String = time.atZoneSameInstant(zone).format(FORMAT)

    private fun loadForParty(me: User, id: UUID): SessionsRecord {
        val session = dsl.selectFrom(SESSIONS).where(SESSIONS.ID.eq(id)).and(SESSIONS.CAPACITY.isNull).fetchOne()
            ?: throw notFound("Ders bulunamadı")
        val isParticipant = dsl.fetchExists(
            SESSION_PARTICIPANTS,
            SESSION_PARTICIPANTS.SESSION_ID.eq(id).and(SESSION_PARTICIPANTS.STUDENT_ID.eq(me.id)),
        )
        if (session.trainerId != me.id && !isParticipant) throw notFound("Ders bulunamadı")
        return session
    }

    private fun byIds(me: User, ids: List<UUID>): List<SessionView> =
        if (ids.isEmpty()) emptyList() else query(me, SESSIONS.ID.`in`(ids))

    private fun query(me: User, filter: Condition): List<SessionView> {
        val trainer = USERS.`as`("trainer")
        val student = USERS.`as`("student")
        val mine = SESSIONS.TRAINER_ID.eq(me.id).or(
            SESSIONS.ID.`in`(
                DSL.select(SESSION_PARTICIPANTS.SESSION_ID).from(SESSION_PARTICIPANTS)
                    .where(SESSION_PARTICIPANTS.STUDENT_ID.eq(me.id)),
            ),
        )
        val rows = dsl.select(
            SESSIONS.asterisk(),
            trainer.DISPLAY_NAME,
            SESSION_PARTICIPANTS.STUDENT_ID,
            SESSION_PARTICIPANTS.RELATIONSHIP_ID,
            student.DISPLAY_NAME,
            SESSION_SERIES.STATUS,
            SESSION_WORKOUTS.NAME,
            SESSION_PARTICIPANTS.CREDIT_STATE,
            SESSION_PARTICIPANTS.STATUS,
            SESSION_PARTICIPANTS.CANCELLED_BY,
            TRAINER_SETTINGS.CANCEL_WINDOW_HOURS,
            TRAINER_SETTINGS.LATE_CANCEL_BURNS,
            TRAINER_SETTINGS.NO_SHOW_BURNS,
        )
            .from(SESSIONS)
            .join(trainer).on(trainer.ID.eq(SESSIONS.TRAINER_ID))
            .leftJoin(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .leftJoin(student).on(student.ID.eq(SESSION_PARTICIPANTS.STUDENT_ID))
            .leftJoin(SESSION_SERIES).on(SESSION_SERIES.ID.eq(SESSIONS.SERIES_ID))
            .leftJoin(SESSION_WORKOUTS).on(
                SESSION_WORKOUTS.SESSION_ID.eq(SESSIONS.ID)
                    .and(SESSION_WORKOUTS.STUDENT_ID.eq(SESSION_PARTICIPANTS.STUDENT_ID)),
            )
            .leftJoin(TRAINER_SETTINGS).on(TRAINER_SETTINGS.TRAINER_ID.eq(SESSIONS.TRAINER_ID))
            // Salonun açık dersleri ayrı uçlardan verilir (gyms/ClassService).
            .where(mine).and(SESSIONS.CAPACITY.isNull).and(filter)
            .orderBy(SESSIONS.STARTS_AT, SESSIONS.ID)
            .fetch()

        return rows.groupBy { it.get(SESSIONS.ID) }.values.map { group ->
            val first = group.first()
            val s = first.into(SESSIONS)
            val requestedByMe = s.requestedBy == me.id
            val isTrainer = s.trainerId == me.id
            // Öğrenci kendi satırını, hoca ilk öğrencinin satırını görür.
            val mineRow = group.firstOrNull { it.get(SESSION_PARTICIPANTS.STUDENT_ID) == me.id } ?: first
            val isGroup = group.size > 1
            val participants = group
                .filter { isTrainer || it.get(SESSION_PARTICIPANTS.STUDENT_ID) == me.id }
                .mapNotNull { r ->
                    r.get(SESSION_PARTICIPANTS.STUDENT_ID)?.let {
                        ParticipantView(
                            userId = it,
                            displayName = r.get(student.DISPLAY_NAME),
                            relationshipId = r.get(SESSION_PARTICIPANTS.RELATIONSHIP_ID),
                            status = r.get(SESSION_PARTICIPANTS.STATUS),
                            creditState = r.get(SESSION_PARTICIPANTS.CREDIT_STATE),
                            leftBy = leftBy(s, r.get(SESSION_PARTICIPANTS.STATUS), r.get(SESSION_PARTICIPANTS.CANCELLED_BY)),
                        )
                    }
                }
                .sortedBy { it.displayName }
            // Grup dersinden ayrılan veya gelmeyen öğrenci dersi kendi durumuyla görür.
            val status = if (isGroup && !isTrainer) ownStatus(s.status, mineRow.get(SESSION_PARTICIPANTS.STATUS)) else s.status
            val creditState = mineRow.get(SESSION_PARTICIPANTS.CREDIT_STATE) ?: "none"
            val policy = first.get(TRAINER_SETTINGS.CANCEL_WINDOW_HOURS)?.let {
                CreditPolicy(it, first.get(TRAINER_SETTINGS.LATE_CANCEL_BURNS), first.get(TRAINER_SETTINGS.NO_SHOW_BURNS))
            } ?: CreditService.DEFAULT_POLICY
            val started = !s.startsAt.toInstant().isAfter(clock.instant())
            val ended = !s.endsAt.toInstant().isAfter(clock.instant())
            SessionView(
                id = s.id,
                seriesId = s.seriesId,
                startsAt = s.startsAt.atZoneSameInstant(zone).toOffsetDateTime(),
                endsAt = s.endsAt.atZoneSameInstant(zone).toOffsetDateTime(),
                status = status,
                location = LocationDto(s.locationType, s.locationText),
                trainer = UserRef(s.trainerId, first.get(trainer.DISPLAY_NAME)),
                students = participants.map { UserRef(it.userId, it.displayName) },
                myRole = if (isTrainer) "trainer" else "student",
                requestedByMe = requestedByMe,
                canRespond = if (isGroup) {
                    !isTrainer && !ended && s.status == SessionStatus.SCHEDULED &&
                        mineRow.get(SESSION_PARTICIPANTS.STATUS) == "invited"
                } else {
                    s.status == SessionStatus.REQUESTED && !requestedByMe && !ended
                },
                isSeriesRequest = first.get(SESSION_SERIES.STATUS) == SeriesStatus.REQUESTED,
                // Grup dersinde hocaya tek bir bağlantı yoktur; `participants` kullanılır.
                relationshipId = mineRow.get(SESSION_PARTICIPANTS.RELATIONSHIP_ID).takeUnless { isGroup && isTrainer },
                workoutName = if (isTrainer) {
                    group.firstNotNullOfOrNull { it.get(SESSION_WORKOUTS.NAME) }
                } else {
                    mineRow.get(SESSION_WORKOUTS.NAME)
                },
                creditState = creditState,
                lateCancelBurnsCredit = !isTrainer && status == SessionStatus.SCHEDULED &&
                    creditState == "reserved" && !started && credits.isLateCancel(policy, s.startsAt),
                canMarkAttendance = isTrainer && (
                    started && s.status in ATTENDANCE_STATUSES ||
                        !isGroup && ended && s.status == SessionStatus.REQUESTED
                    ),
                proposedStartsAt = s.proposedStartsAt?.takeIf { hasOpenProposal(s) }?.atZoneSameInstant(zone)?.toOffsetDateTime(),
                proposedEndsAt = s.proposedStartsAt?.takeIf { hasOpenProposal(s) }
                    ?.plus(Duration.between(s.startsAt, s.endsAt))?.atZoneSameInstant(zone)?.toOffsetDateTime(),
                proposedByMe = hasOpenProposal(s) && s.proposedBy == me.id,
                canReschedule = status in SessionStatus.OCCUPYING && !started && (isTrainer || !isGroup) &&
                    !(hasOpenProposal(s) && s.proposedBy != me.id),
                canRespondReschedule = hasOpenProposal(s) && s.proposedBy != me.id,
                isGroup = isGroup,
                participants = participants,
                leftBy = if (isGroup) leftBy(s, mineRow.get(SESSION_PARTICIPANTS.STATUS), mineRow.get(SESSION_PARTICIPANTS.CANCELLED_BY)) else null,
            )
        }
    }

    /** Katılımcının kendi durumu: ayrıldıysa veya daveti yanıtsız geçtiyse iptal, gelmediyse gelmedi, aksi halde dersin durumu. */
    /** Ders iptal edilmediyse, gruptan ayrılanı kimin çıkardığı. */
    private fun leftBy(s: SessionsRecord, participantStatus: String?, cancelledBy: UUID?): String? = when {
        participantStatus != "cancelled" || cancelledBy == null || s.status == SessionStatus.CANCELLED -> null
        cancelledBy == s.trainerId -> "trainer"
        else -> "self"
    }

    private fun ownStatus(sessionStatus: String, participantStatus: String): String = when (participantStatus) {
        "cancelled" -> if (sessionStatus == SessionStatus.REJECTED) sessionStatus else SessionStatus.CANCELLED
        "no_show" -> SessionStatus.NO_SHOW
        "invited" -> if (sessionStatus == SessionStatus.COMPLETED) SessionStatus.CANCELLED else sessionStatus
        else -> sessionStatus
    }

    companion object {
        const val MAX_GROUP_SIZE = 12
        private val ATTENDANCE_STATUSES = listOf(SessionStatus.SCHEDULED, SessionStatus.COMPLETED, SessionStatus.NO_SHOW)
        private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy")
        private val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
    }
}
