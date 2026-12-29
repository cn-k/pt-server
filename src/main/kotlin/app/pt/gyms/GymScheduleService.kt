package app.pt.gyms

import app.pt.api.badRequest
import app.pt.api.forbidden
import app.pt.credits.CreditService
import app.pt.credits.PackageStatus
import app.pt.credits.PackageView
import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.db.generated.Tables.USERS
import app.pt.sessions.SessionRules
import app.pt.sessions.SessionStatus
import app.pt.users.User
import app.pt.users.UserRef
import org.jooq.DSLContext
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** Hocanın salona görünen birebir ya da ortak dersi. `students` yalnızca o salona görünen öğrencilerdir. */
data class GymLessonView(
    val id: UUID,
    val gym: GymRef,
    val trainer: UserRef,
    val students: List<UserRef>,
    val startsAt: OffsetDateTime,
    val endsAt: OffsetDateTime,
    /** scheduled, completed, cancelled, no_show */
    val status: String,
)

/** Hocanın salona görünmeyen bir dersi: ayrıntısı ve öğrencisi verilmez. */
data class GymBusyView(val trainer: UserRef, val gymIds: List<UUID>, val startsAt: OffsetDateTime, val endsAt: OffsetDateTime)

data class GymScheduleView(val lessons: List<GymLessonView>, val busy: List<GymBusyView>)

/** Salona görünen öğrenci ve paketleri; yönetici sadece görür. remaining: hiç paket yoksa null. */
data class GymSharedStudentView(
    val relationshipId: UUID,
    val trainer: UserRef,
    val student: UserRef,
    val sharedFrom: OffsetDateTime,
    val remaining: Int?,
    val packages: List<PackageView>,
)

/** Yöneticinin salt okunur görünümü: hocaların dersleri ve salona görünen öğrencilerin paketleri. Bağ kuralı [GymLinks]. */
class GymScheduleService(
    private val dsl: DSLContext,
    private val gyms: GymService,
    private val credits: CreditService,
) {
    private val zone = SessionRules.ZONE

    /** Yönettiğim bütün şubeler; yönetici değilsem boş. */
    fun schedule(me: User, from: OffsetDateTime?, to: OffsetDateTime?): GymScheduleView {
        val start = from ?: throw badRequest("invalid_range", "from parametresi gerekli")
        val end = to ?: throw badRequest("invalid_range", "to parametresi gerekli")
        if (!end.isAfter(start)) throw badRequest("invalid_range", "to, from'dan sonra olmalı")
        if (Duration.between(start, end).toDays() > SessionRules.MAX_LIST_RANGE_DAYS) {
            throw badRequest("invalid_range", "En fazla ${SessionRules.MAX_LIST_RANGE_DAYS} günlük aralık istenebilir")
        }
        val managed = gyms.rolesByGym(me.id).filterValues { GymRole.MANAGER in it }.keys
        if (managed.isEmpty()) return GymScheduleView(emptyList(), emptyList())
        val inRange = SESSIONS.STARTS_AT.lt(end).and(SESSIONS.ENDS_AT.gt(start))

        val trainer = USERS.`as`("trainer")
        val student = USERS.`as`("student")
        val lessons = dsl.select(
            SESSIONS.ID, SESSIONS.STARTS_AT, SESSIONS.ENDS_AT, SESSIONS.STATUS, GYMS.ID, GYMS.NAME,
            trainer.ID, trainer.DISPLAY_NAME, student.ID, student.DISPLAY_NAME,
        )
            .from(SESSIONS)
            .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .join(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(SESSION_PARTICIPANTS.RELATIONSHIP_ID))
            .join(GYMS).on(GYMS.ID.eq(RELATIONSHIPS.GYM_ID))
            .join(trainer).on(trainer.ID.eq(SESSIONS.TRAINER_ID))
            .join(student).on(student.ID.eq(SESSION_PARTICIPANTS.STUDENT_ID))
            .where(inRange)
            .and(SESSIONS.CAPACITY.isNull)
            .and(SESSIONS.STATUS.`in`(SessionStatus.SCHEDULED, SessionStatus.COMPLETED, SessionStatus.CANCELLED, SessionStatus.NO_SHOW))
            .and(RELATIONSHIPS.GYM_ID.`in`(managed))
            .and(SESSIONS.STARTS_AT.ge(RELATIONSHIPS.GYM_SHARED_FROM))
            // Ortak derste henüz onaylamayan ya da ayrılan öğrenci sayılmaz; iptal edilen derste herkes "cancelled" olur.
            .and(SESSION_PARTICIPANTS.STATUS.notIn("invited", "cancelled").or(SESSIONS.STATUS.eq(SessionStatus.CANCELLED)))
            .orderBy(SESSIONS.STARTS_AT, SESSIONS.ID, GYMS.NAME, student.DISPLAY_NAME)
            .fetch()
            // Ortak derste öğrenciler farklı şubelere bağlıysa ders her şubede kendi öğrencisiyle görünür.
            .groupBy { it.get(SESSIONS.ID) to it.get(GYMS.ID) }
            .map { (key, rows) ->
                val r = rows.first()
                GymLessonView(
                    id = key.first,
                    gym = GymRef(key.second, r.get(GYMS.NAME)),
                    trainer = UserRef(r.get(trainer.ID), r.get(trainer.DISPLAY_NAME)),
                    students = rows.map { UserRef(it.get(student.ID), it.get(student.DISPLAY_NAME)) },
                    startsAt = r.get(SESSIONS.STARTS_AT).atZoneSameInstant(zone).toOffsetDateTime(),
                    endsAt = r.get(SESSIONS.ENDS_AT).atZoneSameInstant(zone).toOffsetDateTime(),
                    status = r.get(SESSIONS.STATUS),
                )
            }

        val busy = dsl.select(SESSIONS.ID, SESSIONS.STARTS_AT, SESSIONS.ENDS_AT, USERS.ID, USERS.DISPLAY_NAME, GYM_MEMBERS.GYM_ID)
            .from(SESSIONS)
            .join(GYM_MEMBERS).on(GYM_MEMBERS.USER_ID.eq(SESSIONS.TRAINER_ID)).and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER))
            .join(USERS).on(USERS.ID.eq(SESSIONS.TRAINER_ID))
            .where(inRange)
            .and(GYM_MEMBERS.GYM_ID.`in`(managed))
            .and(SESSIONS.STATUS.`in`(SessionStatus.OCCUPYING))
            // Yönetilen şubelerin grup dersleri zaten /api/classes'ta görünür.
            .and(SESSIONS.CAPACITY.isNull.or(SESSIONS.GYM_ID.notIn(managed)))
            .and(SESSIONS.ID.notIn(lessons.map { it.id }))
            .orderBy(SESSIONS.STARTS_AT, SESSIONS.ID)
            .fetch()
            .groupBy { it.get(SESSIONS.ID) }
            .map { (_, rows) ->
                val r = rows.first()
                GymBusyView(
                    trainer = UserRef(r.get(USERS.ID), r.get(USERS.DISPLAY_NAME)),
                    gymIds = rows.map { it.get(GYM_MEMBERS.GYM_ID) },
                    startsAt = r.get(SESSIONS.STARTS_AT).atZoneSameInstant(zone).toOffsetDateTime(),
                    endsAt = r.get(SESSIONS.ENDS_AT).atZoneSameInstant(zone).toOffsetDateTime(),
                )
            }
        return GymScheduleView(lessons, busy)
    }

    /** Şubeye görünen öğrenciler, paket ve ücretleriyle; sadece yöneticiye. */
    fun sharedStudents(me: User, gymId: UUID): List<GymSharedStudentView> {
        if (GymRole.MANAGER !in gyms.requireMember(me, gymId).roles) throw forbidden("Bunu sadece salon yöneticisi görebilir")
        val trainer = USERS.`as`("trainer")
        val student = USERS.`as`("student")
        return dsl.select(
            RELATIONSHIPS.ID, RELATIONSHIPS.GYM_SHARED_FROM, trainer.ID, trainer.DISPLAY_NAME, student.ID, student.DISPLAY_NAME,
        )
            .from(RELATIONSHIPS)
            .join(trainer).on(trainer.ID.eq(RELATIONSHIPS.TRAINER_ID))
            .join(student).on(student.ID.eq(RELATIONSHIPS.STUDENT_ID))
            .where(RELATIONSHIPS.GYM_ID.eq(gymId))
            .and(RELATIONSHIPS.STATUS.eq("active"))
            .orderBy(student.DISPLAY_NAME, RELATIONSHIPS.ID)
            .fetch()
            .map { r ->
                val packages = credits.packagesSince(r.get(RELATIONSHIPS.ID), r.get(RELATIONSHIPS.GYM_SHARED_FROM))
                GymSharedStudentView(
                    relationshipId = r.get(RELATIONSHIPS.ID),
                    trainer = UserRef(r.get(trainer.ID), r.get(trainer.DISPLAY_NAME)),
                    student = UserRef(r.get(student.ID), r.get(student.DISPLAY_NAME)),
                    sharedFrom = r.get(RELATIONSHIPS.GYM_SHARED_FROM).atZoneSameInstant(zone).toOffsetDateTime(),
                    remaining = packages.takeIf { it.isNotEmpty() }
                        ?.filter { it.status == PackageStatus.ACTIVE && !it.expired }?.sumOf { it.remaining },
                    packages = packages,
                )
            }
    }
}
