package app.pt.gyms

import app.pt.api.badRequest
import app.pt.api.notFound
import app.pt.credits.CreditService
import app.pt.credits.GymPackage
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.GYM_STUDENTS
import app.pt.db.generated.Tables.USERS
import app.pt.sessions.SessionRules
import app.pt.users.User
import app.pt.users.UserRef
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/** Ay kartı. collected: salonun o ay aldığı ödemeler, lessons: yapılan birebir, ortak ve grup dersleri. */
data class ReportMonth(val month: String, val collected: BigDecimal, val lessons: Int)

/** student: salonda kaydı kalmamış eski üyede null. gymId: üyenin sayfasının açılacağı şube; şube kapalıysa null. */
data class ReportPerson(val student: UserRef?, val gymId: UUID?, val trainer: String, val amount: BigDecimal?)

/** Salonun sattığı paketler; hocaların girdiği paketler ayrı durur ve toplama katılmaz. */
data class ReportMoney(
    /** Bu ay alınan ödemeler (paket başka ay satılmış olabilir). */
    val collected: BigDecimal,
    val collectedPackages: Int,
    val soldPackages: Int,
    val soldAmount: BigDecimal,
    /** Bu ay satılıp hâlâ ödenmemiş paketler. */
    val unpaidAmount: BigDecimal,
    val unpaid: List<ReportPerson>,
    /** Bu ay satılan, fiyatı girilmemiş paketler. */
    val withoutPrice: Int,
    val trainerPackages: Int,
    val trainerAmount: BigDecimal,
)

/** Hocaların girdiği paketler dahil. burned: gelmeme ya da geç iptal yüzünden yanan. */
data class ReportCredits(val sold: Int, val used: Int, val burned: Int)

/** Bu ay biten paketler; yenilendi: bitişinden sonraki [GymReportService.RENEWAL_DAYS] gün içinde (ya da bitmeden) yeni paket alınmış. */
data class ReportRenewals(val ended: Int, val renewed: Int, val waiting: List<ReportPerson>, val lost: List<ReportPerson>)

/** attending: en az bir derse gelen üye. */
data class ReportMembers(val new: Int, val attending: Int)

/** gymId: hocanın sayfasının açılacağı şube; artık salonda değilse null. */
data class ReportTrainer(
    val trainer: UserRef,
    val gymId: UUID?,
    val counts: GymCounts,
    val collected: BigDecimal,
    val ended: Int,
    val renewed: Int,
)

/** Ayın değil bugünün durumu; yalnızca içinde bulunulan ayda gelir. */
data class ReportToday(val members: Int, val openPackages: Int, val remainingCredits: Int, val lowCredits: Int)

data class ReportView(
    val month: String,
    val money: ReportMoney,
    val credits: ReportCredits,
    val renewals: ReportRenewals,
    val lessons: GymCounts,
    val members: ReportMembers,
    val trainers: List<ReportTrainer>,
    val today: ReportToday?,
)

/** Yöneticinin aylık raporları: bir şube ya da yönettiği bütün şubeler (gymId boş). */
class GymReportService(
    private val dsl: DSLContext,
    private val gyms: GymService,
    private val schedule: GymScheduleService,
    private val credits: CreditService,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val zone = SessionRules.ZONE

    /** En yeni ay ilk, en fazla [MAX_MONTHS]; ilk kayıttan önceki boş aylar gelmez. */
    fun months(me: User, gymId: UUID?): List<ReportMonth> {
        val ids = managed(me, gymId)
        val current = YearMonth.now(clock.withZone(zone))
        val lessons = schedule.completedByMonth(ids, current.minusMonths(MAX_MONTHS - 1L))
        val paid = credits.gymPackages(ids).filter { it.isSale && it.paidOn != null }
            .groupBy({ YearMonth.from(it.paidOn) }, { it.price })
        val all = (0L until MAX_MONTHS).map { current.minusMonths(it) }.map {
            ReportMonth(it.toString(), paid[it].orEmpty().sum(), lessons[it.toString()] ?: 0)
        }
        val last = all.indexOfLast { it.lessons > 0 || it.collected.signum() > 0 }
        return all.take(maxOf(last, 0) + 1)
    }

    fun report(me: User, gymId: UUID?, month: String?): ReportView {
        val ids = managed(me, gymId)
        val open = gyms.rolesByGym(me.id).keys
        val current = YearMonth.now(clock.withZone(zone))
        val ym = parseMonth(month) ?: current
        val packages = credits.gymPackages(ids)
        val today = LocalDate.now(clock.withZone(zone))
        fun inMonth(d: LocalDate?) = d != null && YearMonth.from(d) == ym

        val members = dsl.select(GYM_STUDENTS.STUDENT_ID, GYM_STUDENTS.GYM_ID, GYM_STUDENTS.JOINED_AT).from(GYM_STUDENTS)
            .where(GYM_STUDENTS.GYM_ID.`in`(ids)).fetch()
        val memberOf = members.map { it.value1() to it.value2() }.toSet()
        fun person(p: GymPackage, amount: BigDecimal? = null) = ReportPerson(
            student = p.student.takeIf { p.view.open || (p.student.id to p.gymId) in memberOf },
            gymId = p.gymId.takeIf { it in open },
            trainer = p.trainer.displayName,
            amount = amount,
        )

        // Aktarılan paket satış değildir; ücreti ve ödemesi ilk pakettedir.
        val sales = packages.filter { it.isSale }
        val sold = sales.filter { inMonth(it.createdOn) }
        val collected = sales.filter { inMonth(it.paidOn) }
        val unpaid = sold.filter { it.paidOn == null && it.owed }
        val byTrainers = packages.filter { it.view.gym == null && inMonth(it.createdOn) }

        val ended = packages.filter { inMonth(it.endedOn) }
        val byStudent = packages.filter { !it.view.transferred }.groupBy { it.student.id }
        val renewed = ended.filter { p ->
            byStudent[p.student.id].orEmpty().any {
                it.view.createdAt.isAfter(p.view.createdAt) && !it.createdOn.isAfter(p.endedOn!!.plusDays(RENEWAL_DAYS))
            }
        }.toSet()
        val (waiting, lost) = (ended - renewed).partition { !it.endedOn!!.plusDays(RENEWAL_DAYS).isBefore(today) }

        val counts = schedule.countsByTrainer(ids, ym)
        val use = credits.creditUse(ids, ym)
        val homes = dsl.select(GYM_MEMBERS.USER_ID, GYM_MEMBERS.GYM_ID).from(GYM_MEMBERS)
            .where(GYM_MEMBERS.GYM_ID.`in`(ids intersect open)).and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER))
            .orderBy(GYM_MEMBERS.CREATED_AT, GYM_MEMBERS.GYM_ID)
            .fetch().groupBy({ it.value1() }, { it.value2() })
        val trainerIds = homes.keys + counts.keys + (collected + ended).map { it.trainer.id }
        val trainers = dsl.select(USERS.ID, USERS.DISPLAY_NAME).from(USERS).where(USERS.ID.`in`(trainerIds))
            .orderBy(USERS.DISPLAY_NAME, USERS.ID)
            .fetch { r ->
                ReportTrainer(
                    trainer = UserRef(r.value1(), r.value2()),
                    gymId = homes[r.value1()]?.first(),
                    counts = counts[r.value1()] ?: GymCounts(),
                    collected = collected.filter { it.trainer.id == r.value1() }.map { it.price }.sum(),
                    ended = ended.count { it.trainer.id == r.value1() },
                    renewed = renewed.count { it.trainer.id == r.value1() },
                )
            }

        return ReportView(
            month = ym.toString(),
            money = ReportMoney(
                collected = collected.map { it.price }.sum(),
                collectedPackages = collected.size,
                soldPackages = sold.size,
                soldAmount = sold.map { it.price }.sum(),
                unpaidAmount = unpaid.map { it.price }.sum(),
                unpaid = unpaid.map { person(it, it.view.price) },
                withoutPrice = sold.count { it.view.price == null },
                trainerPackages = byTrainers.size,
                trainerAmount = byTrainers.map { it.price }.sum(),
            ),
            credits = ReportCredits(sold = (sold + byTrainers).sumOf { it.view.totalCredits }, used = use.consumed, burned = use.burned),
            renewals = ReportRenewals(ended.size, renewed.size, waiting.map { person(it) }, lost.map { person(it) }),
            lessons = counts.values.fold(GymCounts(), GymCounts::plus),
            members = ReportMembers(
                new = members.filter { inMonth(it.value3().atZoneSameInstant(zone).toLocalDate()) }.distinctBy { it.value1() }.size,
                attending = schedule.attendingStudents(ids, ym),
            ),
            trainers = trainers,
            today = if (ym != current) null else today(packages, members.filter { it.value2() in open }.map { it.value1() }.toSet().size),
        )
    }

    private fun today(packages: List<GymPackage>, members: Int): ReportToday {
        val usable = packages.filter { it.view.open }
        // Mobildeki "Hakkı bitiyor" süzgeciyle aynı kural: süren çalışmada paketi var ve kalan hak en fazla 2.
        val low = packages.filter { it.linked }.groupBy { it.relationshipId }.filterValues { list ->
            list.filter { it.view.open }.sumOf { it.view.remaining } <= LOW_CREDITS
        }.values.map { it.first().student.id }.toSet().size
        return ReportToday(members, usable.size, usable.sumOf { it.view.remaining + it.view.reserved }, low)
    }

    /** Kapalı şubeler dahil: geçmiş ayların sayıları şube kapanınca değişmez. */
    private fun managed(me: User, gymId: UUID?): Set<UUID> {
        val all = gyms.rolesByGym(me.id, includeClosed = true).filterValues { GymRole.MANAGER in it }.keys
        if (all.isEmpty() || (gymId != null && gymId !in all)) throw notFound("Salon bulunamadı")
        return if (gymId == null) all else setOf(gymId)
    }

    private fun List<BigDecimal>.sum(): BigDecimal = fold(BigDecimal.ZERO, BigDecimal::add)

    companion object {
        const val MAX_MONTHS = 12
        const val RENEWAL_DAYS = 14L
        private const val LOW_CREDITS = 2

        /** "YYYY-AA"; boşsa null. */
        fun parseMonth(month: String?): YearMonth? = month?.let {
            runCatching { YearMonth.parse(it) }.getOrNull()?.takeIf { m -> m.year in 2000..2100 }
                ?: throw badRequest("invalid_month", "Ay YYYY-AA biçiminde olmalı")
        }
    }
}
