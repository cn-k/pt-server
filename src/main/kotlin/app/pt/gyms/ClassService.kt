package app.pt.gyms

import app.pt.api.SqlState
import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.api.sqlStateOrNull
import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.GYM_STUDENTS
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
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** trainerId: dersi verecek hoca. Hoca kendi adına açar (boş bırakır), yönetici salondaki hocayı seçer. */
data class CreateClassRequest(
    val title: String?,
    val description: String? = null,
    val startsAt: OffsetDateTime?,
    val durationMinutes: Int? = null,
    val capacity: Int?,
    val trainerId: UUID? = null,
)

data class CancelClassRequest(val reason: String? = null)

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
    /** Sadece canManage ise dolu; öğrenci diğer katılanları görmez. */
    val participants: List<ClassParticipantView>,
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
        val title = body.title?.trim().orEmpty()
        if (title.isEmpty() || title.length > MAX_TITLE) throw badRequest("invalid_title", "Ders adı 1-$MAX_TITLE karakter olmalı")
        val description = body.description?.trim()?.ifEmpty { null }
        if ((description?.length ?: 0) > MAX_DESCRIPTION) {
            throw badRequest("invalid_description", "Açıklama en fazla $MAX_DESCRIPTION karakter olabilir")
        }
        val capacity = body.capacity ?: throw badRequest("invalid_capacity", "Kontenjan gerekli")
        if (capacity !in 1..MAX_CAPACITY) throw badRequest("invalid_capacity", "Kontenjan 1 ile $MAX_CAPACITY arasında olmalı")
        val startsAt = body.startsAt ?: throw badRequest("invalid_start", "Başlangıç zamanı gerekli")
        val duration = body.durationMinutes ?: SessionRules.DEFAULT_DURATION_MINUTES
        SessionRules.validateSlot(startsAt, duration)
        if (!isFuture(startsAt)) throw badRequest("start_in_past", "Geçmiş bir saate ders eklenemez")
        val endsAt = startsAt.plusMinutes(duration.toLong())

        val id = UUID.randomUUID()
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUser(tx, trainerId)
            val teachesHere = tx.fetchExists(
                GYM_MEMBERS,
                GYM_MEMBERS.GYM_ID.eq(gymId).and(GYM_MEMBERS.USER_ID.eq(trainerId)).and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER)),
            )
            if (!teachesHere) throw badRequest("invalid_trainer", "Dersi verecek kişi bu salonun hocası olmalı")
            if (isBusyAsStudent(tx, trainerId, startsAt, endsAt)) throw trainerBusy(startsAt)
            try {
                tx.insertInto(SESSIONS)
                    .set(SESSIONS.ID, id)
                    .set(SESSIONS.TRAINER_ID, trainerId)
                    .set(SESSIONS.GYM_ID, gymId)
                    .set(SESSIONS.STARTS_AT, startsAt)
                    .set(SESSIONS.ENDS_AT, endsAt)
                    .set(SESSIONS.STATUS, SessionStatus.SCHEDULED)
                    .set(SESSIONS.LOCATION_TYPE, "gym")
                    .set(SESSIONS.LOCATION_TEXT, gym.name)
                    .set(SESSIONS.REQUESTED_BY, me.id)
                    .set(SESSIONS.TITLE, title)
                    .set(SESSIONS.DESCRIPTION, description)
                    .set(SESSIONS.CAPACITY, capacity)
                    .set(SESSIONS.CREDIT_MODE, CREDIT_INCLUDED)
                    .execute()
            } catch (e: DataAccessException) {
                // Hocanın çakışan dersi veritabanı kısıtıyla yakalanır; yönetici dersin ayrıntısını görmez.
                if (e.sqlStateOrNull() == SqlState.EXCLUSION_VIOLATION) throw trainerBusy(startsAt)
                throw e
            }
            if (trainerId != me.id) {
                NotificationService.enqueue(
                    tx, trainerId, "Sana grup dersi eklendi",
                    "$title · ${gym.name} · ${NotificationService.dayTime(startsAt)}", sessionId = id,
                )
            }
        }
        return get(me, id)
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
            val own = SESSION_PARTICIPANTS.SESSION_ID.eq(id).and(SESSION_PARTICIPANTS.STUDENT_ID.eq(me.id))
            val current = tx.select(SESSION_PARTICIPANTS.STATUS).from(SESSION_PARTICIPANTS).where(own)
                .fetchOne(SESSION_PARTICIPANTS.STATUS)
            if (current != null && current != "cancelled") throw conflict("already_joined", "Bu derse zaten katılıyorsunuz")
            if (enrolledCount(tx, id) >= session.capacity) throw conflict("class_full", "Kontenjan doldu")
            if (isBusy(tx, me.id, session.startsAt, session.endsAt)) {
                throw conflict("student_busy", "Bu saatte başka bir dersiniz var")
            }
            tx.insertInto(SESSION_PARTICIPANTS)
                .set(SESSION_PARTICIPANTS.SESSION_ID, id)
                .set(SESSION_PARTICIPANTS.STUDENT_ID, me.id)
                .set(SESSION_PARTICIPANTS.STATUS, "confirmed")
                .onConflict(SESSION_PARTICIPANTS.SESSION_ID, SESSION_PARTICIPANTS.STUDENT_ID)
                .doUpdate()
                .set(SESSION_PARTICIPANTS.STATUS, "confirmed")
                .setNull(SESSION_PARTICIPANTS.CANCELLED_BY)
                .execute()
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
        dsl.transaction { cfg -> gyms.cancelClass(cfg.dsl(), id, me.id, reason) }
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
                capacity = s.capacity,
                enrolled = joined.size,
                myStatus = mine,
                isTrainer = isTrainer,
                canJoin = open && mine == null && !isTrainer && GymRole.STUDENT in myRoles && joined.size < s.capacity,
                canLeave = open && mine != null,
                canManage = canManage,
                canCancel = canManage && open,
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
    }
}
