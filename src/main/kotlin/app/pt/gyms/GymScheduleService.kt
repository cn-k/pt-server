package app.pt.gyms

import app.pt.api.badRequest
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.credits.CreditService
import app.pt.credits.PackageStatus
import app.pt.credits.PackageView
import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.GYM_STUDENTS
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.db.generated.Tables.SESSION_WORKOUTS
import app.pt.db.generated.Tables.USERS
import app.pt.sessions.SessionRules
import app.pt.sessions.SessionStatus
import app.pt.users.User
import app.pt.users.UserRef
import com.fasterxml.jackson.annotation.JsonInclude
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.time.YearMonth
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

/** Üyenin salondaki bir hocayla, salona görünen çalışması; yönetici sadece görür. remaining: hiç paket yoksa null. */
data class GymWorkView(
    val relationshipId: UUID,
    val trainer: UserRef,
    val remaining: Int?,
    val packages: List<PackageView>,
    /** Yeni paketi kim ekler: trainer ya da gym. */
    val packagesBy: String,
    /** false: çalışma bitmiş ya da salona artık bağlı değil; yalnızca salonun sattığı paketler görünür. */
    val linked: Boolean = true,
)

/** lastVisitAt: salona görünen son yapılmış ders (birebir ya da grup); özel dersler sayılmaz. */
data class GymStudentView(
    val student: UserRef,
    val joinedAt: OffsetDateTime,
    val lastVisitAt: OffsetDateTime?,
    val work: List<GymWorkView>,
    /** Salondan ayrılmış, ama salonun sattığı paketi sürüyor. */
    val former: Boolean = false,
)

/** title: grup dersinin adı, birebir derste null. status: scheduled, attended, no_show, cancelled. */
data class GymVisitView(
    val id: UUID,
    val title: String?,
    val trainer: UserRef,
    val startsAt: OffsetDateTime,
    val endsAt: OffsetDateTime,
    val status: String,
    /** Yalnızca hoca ve öğrenciye; yöneticiye giden yanıtta alan hiç yoktur. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val workout: String? = null,
)

/** classes: hocaya birlikte çalıştıkları salonun, öğrenciye bütün grup dersleri; salon yoksa null. */
data class RelationshipVisits(val lessons: List<GymVisitView>, val classes: List<GymVisitView>?)

data class GymStudentDetail(
    val student: GymStudentView,
    /** Telefon ve e-posta salondan ayrılmış üyede boştur. */
    val phone: String?,
    val email: String?,
    /** Bu ay geldiği dersler. */
    val attendedThisMonth: Int,
    val attended: Int,
    val noShow: Int,
    /** Salona görünen birebir ve ortak dersler, en yenisi ilk. */
    val lessons: List<GymVisitView>,
    /** Bu şubedeki grup dersleri, en yenisi ilk. */
    val classes: List<GymVisitView>,
)

/**
 * Bir ayın sayıları. lessons: yapılan birebir ve ortak dersler (salona görünenler), classes: yapılan grup dersleri,
 * cancelled: ikisinin iptalleri, noShow: öğrencisi gelmeyen birebir dersler. classSeats / classCapacity: yapılan grup
 * derslerinin katılan sayısı ve kontenjanı (doluluk).
 */
data class GymCounts(
    val lessons: Int = 0,
    val classes: Int = 0,
    val cancelled: Int = 0,
    val noShow: Int = 0,
    val classSeats: Int = 0,
    val classCapacity: Int = 0,
) {
    operator fun plus(o: GymCounts) = GymCounts(
        lessons + o.lessons, classes + o.classes, cancelled + o.cancelled, noShow + o.noShow,
        classSeats + o.classSeats, classCapacity + o.classCapacity,
    )
}

data class GymTrainerStats(val trainer: UserRef, val counts: GymCounts)

/** total: salondan sonradan ayrılan hocanın grup dersleri dahil. trainers: şubenin şu anki hocaları, ada göre. */
data class GymStatsView(val month: String, val total: GymCounts, val newMembers: Int, val trainers: List<GymTrainerStats>)

/** Yöneticinin salt okunur görünümü: hocaların dersleri ve salona görünen öğrencilerin paketleri. Bağ kuralı [GymLinks]. */
class GymScheduleService(
    private val dsl: DSLContext,
    private val gyms: GymService,
    private val credits: CreditService,
    private val clock: Clock = Clock.systemUTC(),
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

    /** Şubenin bütün üyeleri; hocası salona görünüyorsa paketleriyle. Sadece yöneticiye. */
    fun students(me: User, gymId: UUID): List<GymStudentView> {
        requireManager(me, gymId)
        return studentViews(gymId, null)
    }

    /** Bir üyenin sayfası: gelme durumu, dersleri ve paketleri. Ölçüm, sağlık formu ve antrenman verilmez. */
    fun student(me: User, gymId: UUID, studentId: UUID): GymStudentDetail {
        requireManager(me, gymId)
        val view = studentViews(gymId, studentId).singleOrNull() ?: throw notFound("Öğrenci bu salonda yok")
        val lessons = visits(sharedLesson(gymId), studentId)
        val classes = visits(gymClass(gymId), studentId)
        val all = lessons + classes
        val attended = all.filter { it.status == ATTENDED }
        val month = YearMonth.now(clock.withZone(zone))
        val contact = if (view.former) null else dsl.select(USERS.PHONE, USERS.EMAIL).from(USERS).where(USERS.ID.eq(studentId)).fetchOne()
        return GymStudentDetail(
            student = view,
            phone = contact?.value1(),
            email = contact?.value2(),
            attendedThisMonth = attended.count { YearMonth.from(it.startsAt) == month },
            attended = attended.size,
            noShow = all.count { it.status == NO_SHOW },
            lessons = lessons,
            classes = classes,
        )
    }

    /** Şubenin ve hocalarının aylık sayıları; ay boşsa bu ay. Sadece yöneticiye. */
    fun stats(me: User, gymId: UUID, month: String?): GymStatsView {
        requireManager(me, gymId)
        val ym = GymReportService.parseMonth(month) ?: YearMonth.now(clock.withZone(zone))
        val byTrainer = countsByTrainer(setOf(gymId), ym)
        val (from, to) = range(ym)
        return GymStatsView(
            month = ym.toString(),
            total = byTrainer.values.fold(GymCounts(), GymCounts::plus),
            newMembers = dsl.fetchCount(
                GYM_STUDENTS,
                GYM_STUDENTS.GYM_ID.eq(gymId).and(GYM_STUDENTS.JOINED_AT.ge(from)).and(GYM_STUDENTS.JOINED_AT.lt(to)),
            ),
            trainers = gyms.trainers(gymId).map { GymTrainerStats(it, byTrainer[it.id] ?: GymCounts()) },
        )
    }

    /** Hocanın öğrencisiyle dersleri ve grup dersleri; hoca ya da öğrenci görür. */
    fun relationshipVisits(me: User, relationshipId: UUID): RelationshipVisits {
        val rel = dsl.selectFrom(RELATIONSHIPS).where(RELATIONSHIPS.ID.eq(relationshipId))
            .and(RELATIONSHIPS.TRAINER_ID.eq(me.id).or(RELATIONSHIPS.STUDENT_ID.eq(me.id)))
            .fetchOne() ?: throw notFound("Bağlantı bulunamadı")
        val lessons = visits(SESSIONS.CAPACITY.isNull.and(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(rel.id)), rel.studentId, withWorkout = true)
        val classes = when {
            me.id == rel.studentId -> visits(SESSIONS.CAPACITY.isNotNull, rel.studentId)
                .takeIf { it.isNotEmpty() || dsl.fetchExists(GYM_STUDENTS, GYM_STUDENTS.STUDENT_ID.eq(me.id)) }
            // Hoca yalnızca birlikte çalıştıkları salonun derslerini, bağ kurulduktan sonrası için görür.
            rel.status == "active" && rel.gymId != null ->
                visits(gymClass(setOf(rel.gymId)).and(SESSIONS.STARTS_AT.ge(rel.gymSharedFrom)), rel.studentId)
            else -> null
        }
        return RelationshipVisits(lessons, classes)
    }

    private fun range(ym: YearMonth): Pair<OffsetDateTime, OffsetDateTime> =
        ym.atDay(1).atStartOfDay(zone).toOffsetDateTime() to ym.plusMonths(1).atDay(1).atStartOfDay(zone).toOffsetDateTime()

    /** Hoca -> ayın sayıları; salondan sonradan ayrılan hoca ve öğrencilerin dersleri dahil. */
    internal fun countsByTrainer(gymIds: Set<UUID>, ym: YearMonth): Map<UUID, GymCounts> {
        val (from, to) = range(ym)
        val inMonth = SESSIONS.STARTS_AT.ge(from).and(SESSIONS.STARTS_AT.lt(to))

        // Ortak derste birden fazla öğrenci olabilir: ders bir kez sayılır.
        val lessons = dsl.select(SESSIONS.TRAINER_ID, SESSIONS.STATUS, DSL.countDistinct(SESSIONS.ID))
            .from(SESSIONS)
            .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .join(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(SESSION_PARTICIPANTS.RELATIONSHIP_ID))
            .where(inMonth).and(countedLesson(gymIds))
            .and(SESSION_PARTICIPANTS.STATUS.notIn("invited", "cancelled").or(SESSIONS.STATUS.eq(SessionStatus.CANCELLED)))
            .groupBy(SESSIONS.TRAINER_ID, SESSIONS.STATUS)
            .fetch { r ->
                val n = r.value3()
                r.value1() to when (r.value2()) {
                    SessionStatus.COMPLETED -> GymCounts(lessons = n)
                    SessionStatus.CANCELLED -> GymCounts(cancelled = n)
                    SessionStatus.NO_SHOW -> GymCounts(noShow = n)
                    else -> GymCounts()
                }
            }
        val seats = DSL.field(
            DSL.selectCount().from(SESSION_PARTICIPANTS)
                .where(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID)).and(SESSION_PARTICIPANTS.STATUS.ne("cancelled")),
        )
        val classes = dsl.select(SESSIONS.TRAINER_ID, SESSIONS.STATUS, SESSIONS.CAPACITY, seats)
            .from(SESSIONS)
            .where(inMonth).and(gymClass(gymIds))
            .and(SESSIONS.STATUS.`in`(SessionStatus.COMPLETED, SessionStatus.CANCELLED))
            .fetch { r ->
                r.value1() to if (r.value2() == SessionStatus.CANCELLED) {
                    GymCounts(cancelled = 1)
                } else {
                    GymCounts(classes = 1, classSeats = r.value4(), classCapacity = r.value3())
                }
            }
        return (lessons + classes).groupBy({ it.first }, { it.second }).mapValues { (_, l) -> l.fold(GymCounts(), GymCounts::plus) }
    }

    /** "YYYY-AA" -> yapılan birebir, ortak ve grup dersleri. */
    internal fun completedByMonth(gymIds: Set<UUID>, since: YearMonth): Map<String, Int> {
        val month = DSL.field("to_char({0} at time zone {1}, 'YYYY-MM')", String::class.java, SESSIONS.STARTS_AT, DSL.inline(zone.id))
        val done = SESSIONS.STATUS.eq(SessionStatus.COMPLETED).and(SESSIONS.STARTS_AT.ge(range(since).first))
        val lessons = dsl.select(month, DSL.countDistinct(SESSIONS.ID)).from(SESSIONS)
            .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .join(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(SESSION_PARTICIPANTS.RELATIONSHIP_ID))
            .where(done).and(countedLesson(gymIds)).and(SESSION_PARTICIPANTS.STATUS.notIn("invited", "cancelled"))
            .groupBy(month).fetch { it.value1() to it.value2() }
        val classes = dsl.select(month, DSL.count()).from(SESSIONS)
            .where(done).and(gymClass(gymIds)).groupBy(month).fetch { it.value1() to it.value2() }
        return (lessons + classes).groupBy({ it.first }, { it.second }).mapValues { it.value.sum() }
    }

    /** O ay en az bir derse gelen kişi sayısı. */
    internal fun attendingStudents(gymIds: Set<UUID>, ym: YearMonth): Int {
        val (from, to) = range(ym)
        return dsl.select(DSL.countDistinct(SESSION_PARTICIPANTS.STUDENT_ID)).from(SESSION_PARTICIPANTS)
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_PARTICIPANTS.SESSION_ID))
            .leftJoin(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(SESSION_PARTICIPANTS.RELATIONSHIP_ID))
            .where(SESSIONS.STARTS_AT.ge(from)).and(SESSIONS.STARTS_AT.lt(to))
            .and(SESSIONS.STATUS.eq(SessionStatus.COMPLETED))
            .and(SESSION_PARTICIPANTS.STATUS.notIn("invited", "cancelled", NO_SHOW))
            .and(countedLesson(gymIds).or(gymClass(gymIds)))
            .fetchSingle().value1()
    }

    private fun requireManager(me: User, gymId: UUID) {
        if (GymRole.MANAGER !in gyms.requireMember(me, gymId).roles) throw forbidden("Bunu sadece salon yöneticisi görebilir")
    }

    private fun studentViews(gymId: UUID, studentId: UUID?): List<GymStudentView> {
        val members = dsl.select(USERS.ID, USERS.DISPLAY_NAME, GYM_STUDENTS.JOINED_AT).from(GYM_STUDENTS)
            .join(USERS).on(USERS.ID.eq(GYM_STUDENTS.STUDENT_ID))
            .where(GYM_STUDENTS.GYM_ID.eq(gymId))
            .and(if (studentId == null) DSL.noCondition() else USERS.ID.eq(studentId))
            .orderBy(USERS.DISPLAY_NAME, USERS.ID)
            .fetch()
        val works = dsl.select(RELATIONSHIPS.ID, RELATIONSHIPS.STUDENT_ID, RELATIONSHIPS.GYM_SHARED_FROM, USERS.ID, USERS.DISPLAY_NAME)
            .from(RELATIONSHIPS)
            .join(USERS).on(USERS.ID.eq(RELATIONSHIPS.TRAINER_ID))
            .where(RELATIONSHIPS.GYM_ID.eq(gymId))
            .and(RELATIONSHIPS.STATUS.eq("active"))
            .and(if (studentId == null) DSL.noCondition() else RELATIONSHIPS.STUDENT_ID.eq(studentId))
            .orderBy(USERS.DISPLAY_NAME, RELATIONSHIPS.ID)
            .fetch()
        val packages = credits.packagesSince(gymId, works.associate { it.get(RELATIONSHIPS.ID) to it.get(RELATIONSHIPS.GYM_SHARED_FROM) })
        val sellers = GymPackages.sellers(dsl, works.map { it.get(RELATIONSHIPS.ID) })
        val linkedWork = works.groupBy({ it.get(RELATIONSHIPS.STUDENT_ID) }) { r ->
            val own = packages[r.get(RELATIONSHIPS.ID)].orEmpty()
            GymWorkView(
                relationshipId = r.get(RELATIONSHIPS.ID),
                trainer = UserRef(r.get(USERS.ID), r.get(USERS.DISPLAY_NAME)),
                remaining = own.takeIf { it.isNotEmpty() }
                    ?.filter { it.status == PackageStatus.ACTIVE && !it.expired }?.sumOf { it.remaining },
                packages = own,
                packagesBy = if (r.get(RELATIONSHIPS.ID) in sellers) PackagesBy.GYM else PackagesBy.TRAINER,
            )
        }
        val unlinked = unlinkedWork(gymId, studentId, works.map { it.get(RELATIONSHIPS.ID) }.toSet())
        val memberIds = members.map { it.value1() }.toSet()
        val formerIds = unlinked.filter { (id, work) -> id !in memberIds && work.any { w -> w.packages.any { it.open } } }.keys
        val former = dsl.select(USERS.ID, USERS.DISPLAY_NAME).from(USERS)
            .where(USERS.ID.`in`(formerIds)).and(USERS.DELETED_AT.isNull)
            .orderBy(USERS.DISPLAY_NAME, USERS.ID)
            .fetch { r ->
                val work = unlinked.getValue(r.value1())
                GymStudentView(
                    student = UserRef(r.value1(), r.value2()),
                    joinedAt = work.flatMap { it.packages }.minOf { it.createdAt },
                    lastVisitAt = null,
                    work = work,
                    former = true,
                )
            }
        val lastVisit = listOf(sharedLesson(gymId), gymClass(gymId)).flatMap { visible ->
            dsl.select(SESSION_PARTICIPANTS.STUDENT_ID, DSL.max(SESSIONS.STARTS_AT))
                .from(SESSION_PARTICIPANTS)
                .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_PARTICIPANTS.SESSION_ID))
                .leftJoin(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(SESSION_PARTICIPANTS.RELATIONSHIP_ID))
                .where(visible)
                .and(SESSION_PARTICIPANTS.STATUS.eq("attended"))
                .and(SESSIONS.STATUS.notIn(SessionStatus.CANCELLED, SessionStatus.NO_SHOW))
                .and(if (studentId == null) DSL.noCondition() else SESSION_PARTICIPANTS.STUDENT_ID.eq(studentId))
                .groupBy(SESSION_PARTICIPANTS.STUDENT_ID)
                .fetch { it.value1() to it.value2() }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, dates) -> dates.maxBy { it.toInstant() } }
        return members.map { m ->
            GymStudentView(
                student = UserRef(m.value1(), m.value2()),
                joinedAt = local(m.value3()),
                lastVisitAt = lastVisit[m.value1()]?.let(::local),
                work = linkedWork[m.value1()].orEmpty() + unlinked[m.value1()].orEmpty(),
            )
        } + former
    }

    /** Öğrenci -> salonun paket sattığı, ama bitmiş ya da salona artık bağlı olmayan çalışmaları. */
    private fun unlinkedWork(gymId: UUID, studentId: UUID?, linked: Set<UUID>): Map<UUID, List<GymWorkView>> {
        val sold = credits.soldBy(gymId, studentId) - linked
        if (sold.isEmpty()) return emptyMap()
        return dsl.select(RELATIONSHIPS.ID, RELATIONSHIPS.STUDENT_ID, USERS.ID, USERS.DISPLAY_NAME).from(RELATIONSHIPS)
            .join(USERS).on(USERS.ID.eq(RELATIONSHIPS.TRAINER_ID))
            .where(RELATIONSHIPS.ID.`in`(sold.keys))
            .orderBy(USERS.DISPLAY_NAME, RELATIONSHIPS.ID)
            .fetch()
            .groupBy({ it.value2() }) { r ->
                val packages = sold.getValue(r.value1())
                GymWorkView(
                    relationshipId = r.value1(),
                    trainer = UserRef(r.value3(), r.value4()),
                    remaining = packages.filter { it.status == PackageStatus.ACTIVE && !it.expired }.sumOf { it.remaining },
                    packages = packages,
                    packagesBy = PackagesBy.TRAINER,
                    linked = false,
                )
            }
    }

    /** Bu şubeye bağlı çalışmanın, bağ kurulduktan sonraki dersleri. RELATIONSHIPS birleştirilmiş olmalı. */
    private fun sharedLesson(gymId: UUID): Condition =
        SESSIONS.CAPACITY.isNull.and(RELATIONSHIPS.GYM_ID.eq(gymId)).and(SESSIONS.STARTS_AT.ge(RELATIONSHIPS.GYM_SHARED_FROM))

    /** Sayımlarda: salona görünen dersler ve bağ kalkmadan önce salona sayılmış olanlar (V42). */
    private fun countedLesson(gymIds: Set<UUID>): Condition = SESSIONS.CAPACITY.isNull.and(
        RELATIONSHIPS.GYM_ID.`in`(gymIds).and(SESSIONS.STARTS_AT.ge(RELATIONSHIPS.GYM_SHARED_FROM))
            .or(SESSION_PARTICIPANTS.GYM_ID.`in`(gymIds)),
    )

    private fun gymClass(gymId: UUID): Condition = gymClass(setOf(gymId))

    private fun gymClass(gymIds: Set<UUID>): Condition = SESSIONS.CAPACITY.isNotNull.and(SESSIONS.GYM_ID.`in`(gymIds))

    /** withWorkout: antrenmanın adı; yöneticiye verilmez. */
    private fun visits(visible: Condition, studentId: UUID, withWorkout: Boolean = false): List<GymVisitView> =
        dsl.select(
            SESSIONS.ID, SESSIONS.TITLE, SESSIONS.STARTS_AT, SESSIONS.ENDS_AT, SESSIONS.STATUS, SESSIONS.TRAINER_ID,
            USERS.DISPLAY_NAME, SESSION_PARTICIPANTS.STATUS, SESSION_WORKOUTS.NAME,
        )
            .from(SESSION_PARTICIPANTS)
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_PARTICIPANTS.SESSION_ID))
            .join(USERS).on(USERS.ID.eq(SESSIONS.TRAINER_ID))
            .leftJoin(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(SESSION_PARTICIPANTS.RELATIONSHIP_ID))
            .leftJoin(SESSION_WORKOUTS).on(SESSION_WORKOUTS.SESSION_ID.eq(SESSIONS.ID))
            .and(SESSION_WORKOUTS.STUDENT_ID.eq(SESSION_PARTICIPANTS.STUDENT_ID))
            .where(SESSION_PARTICIPANTS.STUDENT_ID.eq(studentId))
            .and(visible)
            .and(SESSIONS.STATUS.notIn(SessionStatus.REQUESTED, SessionStatus.REJECTED))
            .and(SESSION_PARTICIPANTS.STATUS.ne("invited"))
            .orderBy(SESSIONS.STARTS_AT.desc(), SESSIONS.ID)
            .limit(MAX_VISITS)
            .fetch { r ->
                val session = r.get(SESSIONS.STATUS)
                val own = r.get(SESSION_PARTICIPANTS.STATUS)
                GymVisitView(
                    id = r.get(SESSIONS.ID),
                    title = r.get(SESSIONS.TITLE),
                    trainer = UserRef(r.get(SESSIONS.TRAINER_ID), r.get(USERS.DISPLAY_NAME)),
                    startsAt = local(r.get(SESSIONS.STARTS_AT)),
                    endsAt = local(r.get(SESSIONS.ENDS_AT)),
                    status = when {
                        session == SessionStatus.CANCELLED || own == "cancelled" -> SessionStatus.CANCELLED
                        session == SessionStatus.NO_SHOW || own == "no_show" -> NO_SHOW
                        own == "attended" || session == SessionStatus.COMPLETED -> ATTENDED
                        else -> SessionStatus.SCHEDULED
                    },
                    workout = if (withWorkout) r.get(SESSION_WORKOUTS.NAME) else null,
                )
            }

    private fun local(at: OffsetDateTime): OffsetDateTime = at.atZoneSameInstant(zone).toOffsetDateTime()

    companion object {
        private const val ATTENDED = "attended"
        private const val NO_SHOW = "no_show"

        /** Öğrenci sayfasında birebir ve grup dersleri için ayrı ayrı en fazla bu kadar kayıt; oranlar da bunlardan hesaplanır. */
        private const val MAX_VISITS = 300
    }
}
