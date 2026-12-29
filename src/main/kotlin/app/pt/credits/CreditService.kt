package app.pt.credits

import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.PACKAGES
import app.pt.db.generated.Tables.PACKAGE_LEDGER
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.db.generated.Tables.TRAINER_SETTINGS
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.PackagesRecord
import app.pt.db.generated.tables.records.RelationshipsRecord
import app.pt.gyms.GymLinks
import app.pt.gyms.GymPackages
import app.pt.gyms.GymRef
import app.pt.notifications.NotificationService
import app.pt.sessions.SessionRules
import app.pt.users.User
import app.pt.users.UserRef
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.YearMonth
import java.util.UUID

object CreditState {
    const val NONE = "none"
    const val RESERVED = "reserved"
    const val CONSUMED = "consumed"
    const val BURNED = "burned"

    /** Paketten hak tutan durumlar. */
    val HOLDING = listOf(RESERVED, CONSUMED, BURNED)
}

object LedgerKind {
    const val RESERVE = "reserve"
    const val CONSUME = "consume"
    const val RELEASE = "release"
    const val BURN = "burn"
    const val ADJUST = "adjust"

    /** Ödeme işareti konuldu / kaldırıldı; hakka etkisi yoktur. */
    const val PAID = "paid"
    const val UNPAID = "unpaid"
}

/**
 * Hocanın işi özeti. Dönem (from/to) yalnızca satılan paketlere ve yapılan derslere uygulanır;
 * kalan hak ve paketi bitmek üzere olan öğrenci sayısı her zaman bugünün durumudur.
 */
data class TrainerSummary(
    val packagesSold: Int,
    /** Fiyatı girilmiş paketlerin toplamı. */
    val revenue: BigDecimal,
    /** Fiyatı girilmemiş satılan paket sayısı (toplamda yok). */
    val packagesWithoutPrice: Int,
    val lessonsCompleted: Int,
    /** Kullanılan ve yanan haklar. */
    val creditsUsed: Int,
    val activeStudents: Int,
    val remainingCredits: Int,
    /** Paketi olan ve en fazla [LOW_CREDIT_THRESHOLD] hakkı kalan aktif öğrenciler. */
    val lowCreditStudents: List<LowCreditStudent>,
)

data class LowCreditStudent(val relationshipId: UUID, val studentId: UUID, val displayName: String, val remaining: Int)

const val LOW_CREDIT_THRESHOLD = 1

/** Hakka işlenmemiş ders hatırlatması ve yanıtsız kalan istekler bu kadar gün gösterilir. */
const val NOTICE_DAYS = 30L

data class CreditUse(val consumed: Int, val burned: Int)

/** Rapordaki paket. linked: çalışma salona bağlı ve sürüyor. paidOn: ödemenin işaretlendiği gün. */
data class GymPackage(
    val view: PackageView,
    val relationshipId: UUID,
    val linked: Boolean,
    val gymId: UUID,
    val trainer: UserRef,
    val student: UserRef,
    val paidOn: LocalDate?,
) {
    val price: BigDecimal get() = view.price ?: BigDecimal.ZERO
    val createdOn: LocalDate get() = view.createdAt.toLocalDate()

    /** Salonun satışı; başka hocaya aktarılan haklar yeni satış değildir. */
    val isSale: Boolean get() = view.gym != null && !view.transferred

    /** Kapatılan paketin parası beklenmez; aktarılanınki beklenir. */
    val owed: Boolean get() = view.status == PackageStatus.ACTIVE || view.moved

    /** Hakları bittiği, kapatıldığı ya da süresi dolduğu gün; sürüyorsa ya da aktarıldıysa null. */
    val endedOn: LocalDate? get() = if (view.moved) null else
        listOfNotNull(view.finishedOn, view.closedAt?.toLocalDate(), view.expiresOn?.takeIf { view.expired }).minOrNull()
}

object PackageStatus {
    const val ACTIVE = "active"
    const val CLOSED = "closed"
}

/** Hocanın iptal ve gelmeme kuralları. */
data class CreditPolicy(
    /** Dersten bu kadar saat öncesinden sonra yapılan öğrenci iptali "geç iptal" sayılır. */
    val cancelWindowHours: Int,
    val lateCancelBurns: Boolean,
    val noShowBurns: Boolean,
)

data class UpdatePolicyRequest(
    val cancelWindowHours: Int? = null,
    val lateCancelBurns: Boolean? = null,
    val noShowBurns: Boolean? = null,
)

data class CreatePackageRequest(
    val credits: Int?,
    val expiresOn: LocalDate? = null,
    val price: BigDecimal? = null,
    val note: String? = null,
    val paid: Boolean? = false,
    /** Ödemenin alındığı gün; boşsa bugün. */
    val paidOn: LocalDate? = null,
)

/** paidOn: ödemenin alındığı gün. Boşsa yeni ödemede bugün, zaten ödenmişte değişmez. */
data class PackagePaymentRequest(val paid: Boolean?, val paidOn: LocalDate? = null)

/** relationshipId: kalan hakların geçeceği, aynı öğrencinin başka hocayla çalışması. */
data class TransferPackageRequest(val relationshipId: UUID?)

data class AdjustPackageRequest(val amount: Int?, val note: String? = null)

data class PackageView(
    val id: UUID,
    val totalCredits: Int,
    /** Elle yapılan düzeltmelerin toplamı (hediye ders +1, hatalı giriş -1 gibi). */
    val adjustments: Int,
    val reserved: Int,
    val consumed: Int,
    val burned: Int,
    val remaining: Int,
    val expiresOn: LocalDate?,
    val expired: Boolean,
    val status: String,
    val price: BigDecimal?,
    val note: String?,
    val createdAt: OffsetDateTime,
    val closedAt: OffsetDateTime?,
    val paid: Boolean,
    /** Ödemenin alındığı gün; raporda tahsilat bu günün ayına yazılır. */
    val paidOn: LocalDate?,
    /** Hakları tamamen kullanılmış pakette son hareketin günü; hakkı ya da ayrılmış dersi varsa null. */
    val finishedOn: LocalDate?,
    /** Paketi satan ve yöneten salon; hoca eklediyse null. Salonun paketinde ücret ve not hocaya verilmez. */
    val gym: GymRef?,
    /** Başka hocadan aktarılmış haklar: ücreti yoktur, `paid` ilk satılan paketindir. */
    val transferred: Boolean,
    /** Kalan hakları başka hocaya geçtiği için kapanmış. */
    val moved: Boolean,
) {
    /** Hakkı ya da ayrılmış dersi olan, geçerli paket. */
    @get:com.fasterxml.jackson.annotation.JsonIgnore
    val open: Boolean get() = status == PackageStatus.ACTIVE && !expired && remaining + reserved > 0
}

data class LedgerEntryView(
    val id: UUID,
    val packageId: UUID,
    val kind: String,
    /** Kalan hakka etkisi: rezerve -1, iade +1, düzeltme ±n. Rezerve hakkın kullanılması veya yanması 0. */
    val amount: Int,
    val note: String?,
    val sessionId: UUID?,
    val sessionStartsAt: OffsetDateTime?,
    val createdAt: OffsetDateTime,
    /** Ödemeyi ya da düzeltmeyi yapan kişi. Yalnızca paketi yönetene verilir; eski ödemelerde bilinmez. */
    val actor: String? = null,
)

data class CreditSummary(
    val relationshipId: UUID,
    val myRole: String,
    val policy: CreditPolicy,
    /** Kullanılabilir (aktif ve süresi dolmamış) paketlerdeki kalan hak. */
    val remaining: Int,
    val reserved: Int,
    /** Paketten karşılanmayan planlı dersler. */
    val uncoveredUpcoming: Int,
    /** Paketten karşılanmadan yapılmış dersler. */
    val uncoveredPast: Int,
    val packages: List<PackageView>,
    val history: List<LedgerEntryView>,
    /**
     * Sadece hocaya: paketsiz (ya da hakkı bitmişken) yapılmış, son 30 gündeki ve kapatılmamış dersler;
     * şu an kullanılabilir hak varsa "haktan düş" önerilir.
     */
    val uncoveredPastLessons: List<UncoveredLessonView> = emptyList(),
    /** Yeni paketi bu salon ekler; hoca ekliyorsa null. */
    val packagesBy: GymRef? = null,
)

/** Hakka işlenmemiş, yapılmış bir ders. */
data class UncoveredLessonView(val sessionId: UUID, val startsAt: OffsetDateTime)

/**
 * Paket ve ders hakkı mantığı. Hak iki aşamalıdır: ders onaylanınca paketten ayrılır (reserved),
 * ders yapılınca kullanılır (consumed). İptal ve gelmemede hocanın kuralına göre iade edilir veya yanar.
 *
 * Bir paket, oluşturulduğu günden (ve varsa son kullanma tarihine kadar) olan dersleri karşılar.
 * Birden fazla paket varsa önce son kullanma tarihi en yakın olan kullanılır.
 */
class CreditService(
    private val dsl: DSLContext,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val zone = SessionRules.ZONE

    // ---- Kurallar ----

    fun policy(trainerId: UUID, tx: DSLContext = dsl): CreditPolicy {
        val row = tx.selectFrom(TRAINER_SETTINGS).where(TRAINER_SETTINGS.TRAINER_ID.eq(trainerId)).fetchOne()
        return if (row == null) DEFAULT_POLICY else CreditPolicy(row.cancelWindowHours, row.lateCancelBurns, row.noShowBurns)
    }

    fun updatePolicy(me: User, body: UpdatePolicyRequest): CreditPolicy {
        val current = policy(me.id)
        val next = CreditPolicy(
            cancelWindowHours = body.cancelWindowHours ?: current.cancelWindowHours,
            lateCancelBurns = body.lateCancelBurns ?: current.lateCancelBurns,
            noShowBurns = body.noShowBurns ?: current.noShowBurns,
        )
        if (next.cancelWindowHours !in 0..MAX_CANCEL_WINDOW_HOURS) {
            throw badRequest("invalid_cancel_window", "İptal süresi 0 ile $MAX_CANCEL_WINDOW_HOURS saat arasında olmalı")
        }
        dsl.insertInto(TRAINER_SETTINGS)
            .set(TRAINER_SETTINGS.TRAINER_ID, me.id)
            .set(TRAINER_SETTINGS.CANCEL_WINDOW_HOURS, next.cancelWindowHours)
            .set(TRAINER_SETTINGS.LATE_CANCEL_BURNS, next.lateCancelBurns)
            .set(TRAINER_SETTINGS.NO_SHOW_BURNS, next.noShowBurns)
            .onConflict(TRAINER_SETTINGS.TRAINER_ID)
            .doUpdate()
            .set(TRAINER_SETTINGS.CANCEL_WINDOW_HOURS, next.cancelWindowHours)
            .set(TRAINER_SETTINGS.LATE_CANCEL_BURNS, next.lateCancelBurns)
            .set(TRAINER_SETTINGS.NO_SHOW_BURNS, next.noShowBurns)
            .execute()
        return next
    }

    /** Öğrenci şimdi iptal ederse hakkı yanar mı? */
    fun isLateCancel(policy: CreditPolicy, startsAt: OffsetDateTime): Boolean =
        policy.lateCancelBurns &&
            Duration.between(clock.instant(), startsAt.toInstant()) < Duration.ofHours(policy.cancelWindowHours.toLong())

    // ---- Paketler ----

    fun summary(me: User, relationshipId: UUID): CreditSummary {
        val rel = loadForParty(me, relationshipId)
        val packages = packageViews(dsl, rel.id)
        val usable = packages.filter { it.status == PackageStatus.ACTIVE && !it.expired }

        val uncovered = dsl.select(SESSIONS.STATUS, DSL.count())
            .from(SESSION_PARTICIPANTS)
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_PARTICIPANTS.SESSION_ID))
            .where(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(rel.id))
            .and(SESSION_PARTICIPANTS.CREDIT_STATE.eq(CreditState.NONE))
            .and(SESSION_PARTICIPANTS.STATUS.notIn(ABSENT))
            .and(SESSIONS.STATUS.`in`(STATUS_SCHEDULED, STATUS_COMPLETED))
            .groupBy(SESSIONS.STATUS)
            .fetchMap(SESSIONS.STATUS, DSL.count())

        val history = ledgerViews(PACKAGES.RELATIONSHIP_ID.eq(rel.id), newestFirst = true, limit = HISTORY_LIMIT)

        return CreditSummary(
            relationshipId = rel.id,
            myRole = if (rel.trainerId == me.id) "trainer" else "student",
            policy = policy(rel.trainerId),
            remaining = usable.sumOf { it.remaining },
            reserved = packages.sumOf { it.reserved },
            uncoveredUpcoming = uncovered[STATUS_SCHEDULED] ?: 0,
            uncoveredPast = uncovered[STATUS_COMPLETED] ?: 0,
            packages = if (rel.trainerId == me.id) packages.map { if (it.gym == null) it else it.copy(price = null, note = null) } else packages,
            history = history,
            packagesBy = GymPackages.sellers(dsl, listOf(rel.id))[rel.id],
            uncoveredPastLessons = if (rel.trainerId == me.id && usable.sumOf { it.remaining } > 0) uncoveredLessons(rel.id) else emptyList(),
        )
    }

    private fun uncoveredLessons(relationshipId: UUID): List<UncoveredLessonView> =
        dsl.select(SESSIONS.ID, SESSIONS.STARTS_AT)
            .from(SESSION_PARTICIPANTS)
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_PARTICIPANTS.SESSION_ID))
            .where(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(relationshipId))
            .and(SESSION_PARTICIPANTS.CREDIT_STATE.eq(CreditState.NONE))
            .and(SESSION_PARTICIPANTS.STATUS.notIn(ABSENT))
            .and(SESSION_PARTICIPANTS.CREDIT_NOTICE_DISMISSED_AT.isNull)
            .and(SESSIONS.STATUS.eq(STATUS_COMPLETED))
            .and(SESSIONS.STARTS_AT.ge(now().minusDays(NOTICE_DAYS)))
            .orderBy(SESSIONS.STARTS_AT.desc())
            .fetch { UncoveredLessonView(it.value1(), it.value2()) }

    /** Hoca, paketten önce (ya da hak yokken) yapılmış dersi şu an paketten düşer. */
    fun chargeUncovered(me: User, relationshipId: UUID, sessionId: UUID): CreditSummary {
        val rel = loadForParty(me, relationshipId)
        if (rel.trainerId != me.id) throw forbidden("Hakkı sadece hoca düşebilir")
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockRelationship(tx, rel.id)
            val row = findUncovered(tx, rel.id, sessionId, lock = true)
            val pool = packageViews(tx, rel.id)
                .filter { it.status == PackageStatus.ACTIVE && !it.expired && it.remaining > 0 }
                .minByOrNull { it.createdAt }
                ?: throw conflict("no_credit", "Pakette düşülecek hak yok")
            setState(tx, sessionId, row.studentId, CreditState.CONSUMED, pool.id)
            ledger(tx, pool.id, sessionId, LedgerKind.CONSUME, -1, "Paketten önce yapılan ders", me.id)
        }
        return summary(me, relationshipId)
    }

    /** Hoca hatırlatma kartını kapatır; bu ders için bir daha gösterilmez. */
    fun dismissUncovered(me: User, relationshipId: UUID, sessionId: UUID): CreditSummary {
        val rel = loadForParty(me, relationshipId)
        if (rel.trainerId != me.id) throw forbidden("Hatırlatmayı sadece hoca kapatabilir")
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val row = findUncovered(tx, rel.id, sessionId, lock = true)
            tx.update(SESSION_PARTICIPANTS)
                .set(SESSION_PARTICIPANTS.CREDIT_NOTICE_DISMISSED_AT, now())
                .where(SESSION_PARTICIPANTS.SESSION_ID.eq(sessionId))
                .and(SESSION_PARTICIPANTS.STUDENT_ID.eq(row.studentId))
                .execute()
        }
        return summary(me, relationshipId)
    }

    private fun findUncovered(tx: DSLContext, relationshipId: UUID, sessionId: UUID, lock: Boolean): app.pt.db.generated.tables.records.SessionParticipantsRecord {
        val q = tx.selectFrom(SESSION_PARTICIPANTS)
            .where(SESSION_PARTICIPANTS.SESSION_ID.eq(sessionId))
            .and(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(relationshipId))
            .and(SESSION_PARTICIPANTS.CREDIT_STATE.eq(CreditState.NONE))
            .and(SESSION_PARTICIPANTS.STATUS.notIn(ABSENT))
        val row = (if (lock) q.forUpdate() else q).fetchOne()
            ?: throw conflict("not_uncovered", "Bu ders zaten hakka işlenmiş ya da yapılmamış")
        val done = tx.fetchExists(SESSIONS, SESSIONS.ID.eq(sessionId).and(SESSIONS.STATUS.eq(STATUS_COMPLETED)))
        if (!done) throw conflict("not_uncovered", "Bu ders zaten hakka işlenmiş ya da yapılmamış")
        return row
    }

    /** İlişkilerin kullanılabilir kalan hakları (bağlantı listesinde göstermek için). Paketi olmayan ilişki listede yer almaz. */
    fun trainerSummary(me: User, from: OffsetDateTime?, to: OffsetDateTime?): TrainerSummary {
        if (from != null && to != null && !to.isAfter(from)) throw badRequest("invalid_range", "to, from'dan sonra olmalı")
        val start = from ?: OffsetDateTime.parse("1970-01-01T00:00:00Z")
        val end = to ?: OffsetDateTime.parse("9999-01-01T00:00:00Z")

        val sold = dsl.select(PACKAGES.PRICE)
            .from(PACKAGES)
            .join(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(PACKAGES.RELATIONSHIP_ID))
            .where(RELATIONSHIPS.TRAINER_ID.eq(me.id))
            // Salonun sattığı paket hocanın geliri değildir.
            .and(PACKAGES.GYM_ID.isNull)
            .and(PACKAGES.CREATED_AT.ge(start)).and(PACKAGES.CREATED_AT.lt(end))
            .fetch(PACKAGES.PRICE)

        val lessons = dsl.select(SESSIONS.ID, SESSIONS.STATUS, SESSION_PARTICIPANTS.CREDIT_STATE)
            .from(SESSIONS)
            .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .where(SESSIONS.TRAINER_ID.eq(me.id))
            .and(SESSIONS.STARTS_AT.ge(start)).and(SESSIONS.STARTS_AT.lt(end))
            .and(SESSION_PARTICIPANTS.STATUS.ne("invited"))
            .and(
                SESSIONS.STATUS.eq(STATUS_COMPLETED)
                    .or(SESSION_PARTICIPANTS.CREDIT_STATE.`in`(CreditState.CONSUMED, CreditState.BURNED)),
            )
            .fetch()

        val active = dsl.select(RELATIONSHIPS.ID, RELATIONSHIPS.STUDENT_ID, USERS.DISPLAY_NAME)
            .from(RELATIONSHIPS)
            .join(USERS).on(USERS.ID.eq(RELATIONSHIPS.STUDENT_ID))
            .where(RELATIONSHIPS.TRAINER_ID.eq(me.id)).and(RELATIONSHIPS.STATUS.eq("active"))
            .fetch()
        val remaining = remainingByRelationship(active.map { it.get(RELATIONSHIPS.ID) })
        val low = active.mapNotNull { r ->
            val left = remaining[r.get(RELATIONSHIPS.ID)] ?: return@mapNotNull null
            if (left > LOW_CREDIT_THRESHOLD) return@mapNotNull null
            LowCreditStudent(
                r.get(RELATIONSHIPS.ID),
                r.get(RELATIONSHIPS.STUDENT_ID),
                r.get(USERS.DISPLAY_NAME),
                left,
            )
        }.sortedBy { it.remaining }

        return TrainerSummary(
            packagesSold = sold.size,
            revenue = sold.filterNotNull().fold(BigDecimal.ZERO, BigDecimal::add),
            packagesWithoutPrice = sold.count { it == null },
            lessonsCompleted = lessons.filter { it.get(SESSIONS.STATUS) == STATUS_COMPLETED }.distinctBy { it.get(SESSIONS.ID) }.size,
            creditsUsed = lessons.count { it.get(SESSION_PARTICIPANTS.CREDIT_STATE) in setOf(CreditState.CONSUMED, CreditState.BURNED) },
            activeStudents = active.size,
            remainingCredits = remaining.values.sum(),
            lowCreditStudents = low,
        )
    }

    fun remainingByRelationship(relationshipIds: Collection<UUID>): Map<UUID, Int> {
        if (relationshipIds.isEmpty()) return emptyMap()
        return relationshipIds.associateWith { id ->
            packageViews(dsl, id).takeIf { it.isNotEmpty() }
                ?.filter { it.status == PackageStatus.ACTIVE && !it.expired }
                ?.sumOf { it.remaining }
        }.filterValues { it != null }.mapValues { it.value!! }
    }

    /**
     * Salon yöneticisi için, ilişki -> an: hocanın eklediği, o anda hâlâ geçerli olan ve sonradan eklenen paketler (hocanın notu
     * olmadan) ile bu salonun sattığı paketlerin hepsi. Yetkiyi çağıran kontrol eder.
     */
    fun packagesSince(gymId: UUID, sharedFrom: Map<UUID, OffsetDateTime>): Map<UUID, List<PackageView>> =
        packageViews(dsl, sharedFrom.keys).mapValues { (relationshipId, packages) ->
            val since = sharedFrom.getValue(relationshipId)
            val day = since.atZoneSameInstant(zone).toLocalDate()
            packages
                .filter {
                    if (it.gym != null) return@filter it.gym.id == gymId
                    it.closedAt?.isBefore(since) != true && it.expiresOn?.isBefore(day) != true && it.finishedOn?.isBefore(day) != true
                }
                .map { if (it.gym == null) it.copy(note = null) else it }
        }

    /**
     * Raporlar için: salonların sattığı bütün paketler ve salona bağlı çalışmalarda, bağ kurulduktan sonra hocanın eklediği
     * paketler. Yetkiyi çağıran kontrol eder.
     */
    fun gymPackages(gymIds: Set<UUID>): List<GymPackage> {
        val trainer = USERS.`as`("trainer")
        val student = USERS.`as`("student")
        val rows = dsl.select(
            PACKAGES.ID, PACKAGES.PAID_AT, PACKAGES.GYM_ID, RELATIONSHIPS.ID, RELATIONSHIPS.GYM_ID, RELATIONSHIPS.STATUS,
            trainer.ID, trainer.DISPLAY_NAME, student.ID, student.DISPLAY_NAME,
        )
            .from(PACKAGES)
            .join(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(PACKAGES.RELATIONSHIP_ID))
            .join(trainer).on(trainer.ID.eq(RELATIONSHIPS.TRAINER_ID))
            .join(student).on(student.ID.eq(RELATIONSHIPS.STUDENT_ID))
            .where(ofGyms(gymIds))
            .orderBy(PACKAGES.CREATED_AT.desc(), PACKAGES.ID)
            .fetch()
        val views = packageViews(dsl, rows.map { it.get(RELATIONSHIPS.ID) }.toSet()).values.flatten().associateBy { it.id }
        return rows.map { r ->
            val view = views.getValue(r.get(PACKAGES.ID))
            GymPackage(
                view = if (view.gym == null) view.copy(note = null) else view,
                relationshipId = r.get(RELATIONSHIPS.ID),
                linked = r.get(RELATIONSHIPS.STATUS) == "active" && r.get(RELATIONSHIPS.GYM_ID) in gymIds,
                gymId = r.get(PACKAGES.GYM_ID) ?: r.get(RELATIONSHIPS.GYM_ID),
                trainer = UserRef(r.get(trainer.ID), r.get(trainer.DISPLAY_NAME)),
                student = UserRef(r.get(student.ID), r.get(student.DISPLAY_NAME)),
                paidOn = r.get(PACKAGES.PAID_AT)?.atZoneSameInstant(zone)?.toLocalDate(),
            )
        }
    }

    /** O ayki derslerde [gymPackages] paketlerinden kullanılan ve yanan haklar. */
    fun creditUse(gymIds: Set<UUID>, month: YearMonth): CreditUse {
        val counts = dsl.select(SESSION_PARTICIPANTS.CREDIT_STATE, DSL.count())
            .from(SESSION_PARTICIPANTS)
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_PARTICIPANTS.SESSION_ID))
            .join(PACKAGES).on(PACKAGES.ID.eq(SESSION_PARTICIPANTS.PACKAGE_ID))
            .join(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(PACKAGES.RELATIONSHIP_ID))
            .where(ofGyms(gymIds))
            .and(SESSIONS.STARTS_AT.ge(month.atDay(1).atStartOfDay(zone).toOffsetDateTime()))
            .and(SESSIONS.STARTS_AT.lt(month.plusMonths(1).atDay(1).atStartOfDay(zone).toOffsetDateTime()))
            .groupBy(SESSION_PARTICIPANTS.CREDIT_STATE)
            .fetch().associate { it.value1() to it.value2() }
        return CreditUse(counts[CreditState.CONSUMED] ?: 0, counts[CreditState.BURNED] ?: 0)
    }

    private fun ofGyms(gymIds: Set<UUID>): Condition = PACKAGES.GYM_ID.`in`(gymIds).or(
        PACKAGES.GYM_ID.isNull.and(RELATIONSHIPS.GYM_ID.`in`(gymIds)).and(PACKAGES.CREATED_AT.ge(RELATIONSHIPS.GYM_SHARED_FROM)),
    )

    /** İlişki -> bu salonun sattığı paketler; salona artık bağlı olmayan çalışmalar dahil. */
    fun soldBy(gymId: UUID, studentId: UUID?): Map<UUID, List<PackageView>> {
        val ids = dsl.selectDistinct(PACKAGES.RELATIONSHIP_ID).from(PACKAGES)
            .join(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(PACKAGES.RELATIONSHIP_ID))
            .where(PACKAGES.GYM_ID.eq(gymId))
            .and(if (studentId == null) DSL.noCondition() else RELATIONSHIPS.STUDENT_ID.eq(studentId))
            .fetchSet(PACKAGES.RELATIONSHIP_ID)
        return packageViews(dsl, ids).mapValues { (_, list) -> list.filter { it.gym?.id == gymId } }
    }

    /**
     * [date] tarihindeki bir ders için boşta kalan hak. Çalışma paketle yürümüyorsa ([relationshipsUsingPackages])
     * null: kısıtlama yapılmaz.
     */
    fun freeCredits(tx: DSLContext, relationshipId: UUID, date: LocalDate): Int? {
        val packages = packageViews(tx, relationshipId)
        if (packages.isEmpty()) {
            return if (relationshipId in relationshipsUsingPackages(tx, listOf(relationshipId))) 0 else null
        }
        return packages
            .filter { it.status == PackageStatus.ACTIVE && it.expiresOn?.isBefore(date) != true }
            .sumOf { it.remaining.coerceAtLeast(0) }
    }

    /**
     * Paketle yürüyen çalışmalar: hoca herhangi bir öğrencisine paket girmişse hepsi; salonun sattığı paket ise yalnızca
     * o salondaki öğrencileri etkiler (hocanın özel öğrencileri etkilenmez).
     */
    fun relationshipsUsingPackages(tx: DSLContext, relationshipIds: Collection<UUID>): Set<UUID> {
        val sibling = RELATIONSHIPS.`as`("sibling")
        return tx.selectDistinct(RELATIONSHIPS.ID)
            .from(RELATIONSHIPS)
            .join(sibling).on(sibling.TRAINER_ID.eq(RELATIONSHIPS.TRAINER_ID))
            .join(PACKAGES).on(PACKAGES.RELATIONSHIP_ID.eq(sibling.ID))
            .where(RELATIONSHIPS.ID.`in`(relationshipIds))
            .and(PACKAGES.GYM_ID.isNull.or(PACKAGES.GYM_ID.eq(RELATIONSHIPS.GYM_ID)).or(sibling.ID.eq(RELATIONSHIPS.ID)))
            .fetchSet(RELATIONSHIPS.ID)
    }

    /**
     * Bir paketin hak ve ödeme hareketleri, eskiden yeniye. Aktarılan pakette ödeme hareketleri ilk satılan pakettendir.
     * Salonun sattığı paketi o salonun yöneticisi de görür.
     */
    fun packageHistory(me: User, packageId: UUID): List<LedgerEntryView> {
        val pkg = dsl.selectFrom(PACKAGES).where(PACKAGES.ID.eq(packageId)).fetchOne() ?: throw notFound("Paket bulunamadı")
        val gymId = pkg.gymId
        val owner = if (gymId != null && GymPackages.isManager(dsl, me.id, gymId)) true
        else loadForParty(me, pkg.relationshipId).trainerId == me.id && gymId == null
        val payments = pkg.originId?.let { PACKAGES.ID.eq(it).and(PACKAGE_LEDGER.KIND.`in`(LedgerKind.PAID, LedgerKind.UNPAID)) }
        val filter = PACKAGES.ID.eq(pkg.id)
        return ledgerViews(if (payments == null) filter else filter.or(payments), newestFirst = false, limit = Int.MAX_VALUE, actors = owner)
    }

    private fun ledgerViews(filter: Condition, newestFirst: Boolean, limit: Int, actors: Boolean = false): List<LedgerEntryView> =
        dsl.select(PACKAGE_LEDGER.asterisk(), SESSIONS.STARTS_AT, USERS.DISPLAY_NAME)
            .from(PACKAGE_LEDGER)
            .join(PACKAGES).on(PACKAGES.ID.eq(PACKAGE_LEDGER.PACKAGE_ID))
            .leftJoin(SESSIONS).on(SESSIONS.ID.eq(PACKAGE_LEDGER.SESSION_ID))
            .leftJoin(USERS).on(USERS.ID.eq(PACKAGE_LEDGER.CREATED_BY))
            .where(filter)
            .orderBy(if (newestFirst) PACKAGE_LEDGER.CREATED_AT.desc() else PACKAGE_LEDGER.CREATED_AT.asc(), PACKAGE_LEDGER.ID)
            .limit(limit)
            .fetch { r ->
                val e = r.into(PACKAGE_LEDGER)
                LedgerEntryView(
                    id = e.id,
                    packageId = e.packageId,
                    kind = e.kind,
                    amount = e.amount,
                    note = e.note,
                    sessionId = e.sessionId,
                    sessionStartsAt = r.get(SESSIONS.STARTS_AT)?.atZoneSameInstant(zone)?.toOffsetDateTime(),
                    createdAt = e.createdAt,
                    actor = r.get(USERS.DISPLAY_NAME).takeIf { actors && e.kind in MANUAL },
                )
            }

    fun createPackage(me: User, relationshipId: UUID, body: CreatePackageRequest): CreditSummary {
        val rel = loadForParty(me, relationshipId)
        if (rel.trainerId != me.id) throw forbidden("Paketi sadece hoca ekleyebilir")
        insertPackage(me, rel.id, body, gymId = null)
        return summary(me, rel.id)
    }

    /** Yönetici, paketleri salonun sattığı bir hocanın öğrencisine paket ekler. */
    fun createGymPackage(me: User, gymId: UUID, relationshipId: UUID, body: CreatePackageRequest) {
        if (!GymPackages.isManager(dsl, me.id, gymId)) throw notFound("Salon bulunamadı")
        insertPackage(me, relationshipId, body, gymId)
    }

    /** gymId: paketi satan salon; hoca ekliyorsa null. Yalnızca o an yetkili olan taraf ekleyebilir. */
    private fun insertPackage(me: User, relationshipId: UUID, body: CreatePackageRequest, gymId: UUID?) {
        val credits = body.credits ?: throw badRequest("invalid_credits", "Ders sayısı gerekli")
        if (credits !in 1..MAX_PACKAGE_CREDITS) throw badRequest("invalid_credits", "Ders sayısı 1 ile $MAX_PACKAGE_CREDITS arasında olmalı")
        if (body.expiresOn != null && body.expiresOn.isBefore(today())) {
            throw badRequest("invalid_expiry", "Son kullanma tarihi geçmişte olamaz")
        }
        if (body.price != null && (body.price.signum() < 0 || body.price.scale() > 2 || body.price >= BigDecimal("100000000"))) {
            throw badRequest("invalid_price", "Fiyat geçerli bir tutar olmalı")
        }
        val note = cleanNote(body.note)
        val paidAt = if (body.paid == true) paymentTime(body.paidOn) else null

        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            // Salon bağı ve paket ayarı bu işlem bitene kadar değişmesin.
            GymLinks.lock(tx)
            lockRelationship(tx, relationshipId)
            val rel = tx.selectFrom(RELATIONSHIPS).where(RELATIONSHIPS.ID.eq(relationshipId)).fetchOne()
            if (rel == null || (gymId != null && rel.gymId != gymId)) throw notFound("Öğrenci bu salonda yok")
            if (rel.status != "active") throw conflict("not_active", "Bu bağlantı aktif değil")
            val seller = GymPackages.sellers(tx, listOf(rel.id))[rel.id]
            if (gymId == null && seller != null) {
                throw conflict("gym_sells_packages", "Paketleri ${seller.name} yönetimi giriyor")
            }
            if (gymId != null && seller == null) {
                throw conflict("trainer_sells_packages", "Bu hocanın paketlerini hoca giriyor. Hocanın sayfasından değiştirebilirsiniz.")
            }
            val id = UUID.randomUUID()
            tx.insertInto(PACKAGES)
                .set(PACKAGES.ID, id)
                .set(PACKAGES.RELATIONSHIP_ID, rel.id)
                .set(PACKAGES.TOTAL_CREDITS, credits)
                .set(PACKAGES.EXPIRES_ON, body.expiresOn)
                .set(PACKAGES.STATUS, PackageStatus.ACTIVE)
                .set(PACKAGES.PRICE, body.price)
                .set(PACKAGES.NOTE, note)
                .set(PACKAGES.PAID_AT, paidAt)
                .set(PACKAGES.CREATED_AT, now())
                .set(PACKAGES.GYM_ID, gymId)
                .set(PACKAGES.CREATED_BY, me.id)
                .execute()
            if (paidAt != null) ledger(tx, id, null, LedgerKind.PAID, 0, paymentNote(paidAt), me.id)
            allocateLocked(tx, rel.id, me.id)
        }
    }

    /**
     * Salonun paketindeki kalan hakları (planlı derslere ayrılanlar dahil) aynı öğrencinin salondaki başka bir hocasına
     * geçirir: eski paket kapanır, yeni hocada ücretsiz bir paket açılır. Yeni satış değildir; ücret ve ödeme ilk pakette kalır.
     */
    fun transfer(me: User, packageId: UUID, body: TransferPackageRequest) {
        val (pkg, from) = loadPackageForOwner(me, packageId)
        val gymId = pkg.gymId ?: throw conflict("not_gym_package", "Yalnızca salonun sattığı paket aktarılabilir")
        val targetId = body.relationshipId ?: throw badRequest("invalid_body", "relationshipId gerekli")
        if (targetId == from.id) throw badRequest("same_trainer", "Paket zaten bu hocada")
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            GymLinks.lock(tx)
            listOf(from.id, targetId).sorted().forEach { lockRelationship(tx, it) }
            val to = tx.selectFrom(RELATIONSHIPS).where(RELATIONSHIPS.ID.eq(targetId)).fetchOne()
            if (to == null || to.studentId != from.studentId || to.status != "active" || to.gymId != gymId) {
                throw badRequest("invalid_target", "Yeni hoca bu salonda öğrenciyle çalışıyor olmalı")
            }
            val view = packageViews(tx, from.id).single { it.id == pkg.id }
            val amount = view.remaining + view.reserved
            if (view.status != PackageStatus.ACTIVE) throw conflict("package_closed", "Paket zaten kapatılmış")
            if (view.expired) throw conflict("package_expired", "Paketin süresi dolmuş")
            if (amount <= 0) throw conflict("insufficient_credits", "Pakette aktarılacak hak yok")

            val oldTrainer = NotificationService.nameOf(tx, from.trainerId)
            val newTrainer = NotificationService.nameOf(tx, to.trainerId)
            closeLocked(tx, pkg.id, "Yeni hoca: $newTrainer", me.id)
            val newId = UUID.randomUUID()
            tx.insertInto(PACKAGES)
                .set(PACKAGES.ID, newId)
                .set(PACKAGES.RELATIONSHIP_ID, to.id)
                .set(PACKAGES.TOTAL_CREDITS, amount)
                .set(PACKAGES.EXPIRES_ON, pkg.expiresOn)
                .set(PACKAGES.STATUS, PackageStatus.ACTIVE)
                .set(PACKAGES.NOTE, "Önceki hoca: $oldTrainer")
                .set(PACKAGES.CREATED_AT, now())
                .set(PACKAGES.GYM_ID, gymId)
                .set(PACKAGES.CREATED_BY, me.id)
                .set(PACKAGES.ORIGIN_ID, pkg.originId ?: pkg.id)
                .execute()
            tx.update(PACKAGES).set(PACKAGES.MOVED_TO, newId).where(PACKAGES.ID.eq(pkg.id)).execute()
            allocateLocked(tx, from.id, me.id)
            allocateLocked(tx, to.id, me.id)

            val student = NotificationService.nameOf(tx, from.studentId)
            NotificationService.enqueue(tx, from.studentId, "Paketin aktarıldı", "Kalan $amount ders hakkın artık $newTrainer ile geçerli.")
            if (to.trainerId != me.id) {
                NotificationService.enqueue(tx, to.trainerId, "Sana paket aktarıldı", "$student: $amount ders hakkı.", relationshipId = to.id)
            }
            if (from.trainerId != me.id && from.status == "active") {
                NotificationService.enqueue(tx, from.trainerId, "Paket başka hocaya aktarıldı", "$student: $amount ders hakkı. Yeni hocası: $newTrainer.", relationshipId = from.id)
            }
        }
    }

    /** Ödeme bilgisi sadece kayıttır; kapatılmış pakette de işaretlenebilir. Aktarılan pakette ilk satılan pakete yazılır. */
    fun setPayment(me: User, packageId: UUID, body: PackagePaymentRequest): CreditSummary? {
        val (edited, rel) = loadPackageForOwner(me, packageId)
        val pkg = edited.originId?.let { id -> dsl.selectFrom(PACKAGES).where(PACKAGES.ID.eq(id)).fetchSingle() } ?: edited
        val paid = body.paid ?: throw badRequest("invalid_body", "paid alanı gerekli")
        val next = if (paid) paymentTime(body.paidOn) else null
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val current = tx.select(PACKAGES.PAID_AT).from(PACKAGES).where(PACKAGES.ID.eq(pkg.id)).forUpdate().fetchSingle(PACKAGES.PAID_AT)
            // Tarih verilmeden ya da aynı günle gelen istek ilk ödeme zamanını korur.
            val same = if (next == null) current == null
            else current != null && (body.paidOn == null || dayOf(current) == dayOf(next))
            if (same) return@transaction
            tx.update(PACKAGES).set(PACKAGES.PAID_AT, next).where(PACKAGES.ID.eq(pkg.id)).execute()
            if (next == null) ledger(tx, pkg.id, null, LedgerKind.UNPAID, 0, null, me.id)
            else ledger(tx, pkg.id, null, LedgerKind.PAID, 0, paymentNote(next, always = current != null), me.id)
        }
        return summaryForParty(me, rel)
    }

    /** Geçmiş bir günün ödemesi o günün öğlenine yazılır. */
    private fun paymentTime(day: LocalDate?): OffsetDateTime {
        val today = today()
        if (day == null || day == today) return now()
        if (day.isAfter(today)) throw badRequest("invalid_payment_date", "Ödeme tarihi gelecekte olamaz")
        if (day.isBefore(today.minusYears(1))) throw badRequest("invalid_payment_date", "Ödeme tarihi en fazla bir yıl önce olabilir")
        return day.atTime(12, 0).atZone(zone).toOffsetDateTime()
    }

    /** Hareketin günü ile ödemenin günü farklıysa (ya da tarih değiştiyse) geçmişe ödeme günü yazılır. */
    private fun paymentNote(at: OffsetDateTime, always: Boolean = false): String? =
        if (always || dayOf(at) != today()) "Ödeme tarihi ${dayOf(at).format(DATE)}" else null

    private fun dayOf(at: OffsetDateTime): LocalDate = at.atZoneSameInstant(zone).toLocalDate()

    fun adjust(me: User, packageId: UUID, body: AdjustPackageRequest): CreditSummary? {
        val (pkg, rel) = loadPackageForOwner(me, packageId)
        val amount = body.amount ?: throw badRequest("invalid_amount", "Miktar gerekli")
        if (amount == 0 || amount !in -MAX_PACKAGE_CREDITS..MAX_PACKAGE_CREDITS) {
            throw badRequest("invalid_amount", "Miktar 0 olamaz ve en fazla $MAX_PACKAGE_CREDITS olabilir")
        }
        if (pkg.status != PackageStatus.ACTIVE) throw conflict("package_closed", "Kapatılmış pakette düzeltme yapılamaz")
        val note = cleanNote(body.note)

        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockRelationship(tx, rel.id)
            val view = packageViews(tx, rel.id).single { it.id == pkg.id }
            val remaining = view.remaining
            // Kalan hak paketin ders sayısını geçemez: ekleme sadece daha önce düşülen dersleri geri verir.
            if (amount > 0 && view.adjustments + amount > 0) {
                throw conflict("exceeds_package", "Kalan hak paketin ders sayısını geçemez. Fazladan ders için yeni paket ekleyin.")
            }
            if (remaining + amount < 0) {
                throw conflict("insufficient_credits", "Pakette düşülecek kadar boş hak yok (kalan: $remaining)")
            }
            ledger(tx, pkg.id, null, LedgerKind.ADJUST, amount, note, me.id)
            allocateLocked(tx, rel.id, me.id)
        }
        return summaryForParty(me, rel)
    }

    /** Paketi kapatır: kalan haklar artık kullanılmaz, henüz yapılmamış derslerdeki rezerveler iade edilir. */
    fun close(me: User, packageId: UUID, body: AdjustPackageRequest?): CreditSummary? {
        val (pkg, rel) = loadPackageForOwner(me, packageId)
        if (pkg.status != PackageStatus.ACTIVE) throw conflict("package_closed", "Paket zaten kapatılmış")
        val note = cleanNote(body?.note) ?: "Paket kapatıldı"
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockRelationship(tx, rel.id)
            closeLocked(tx, pkg.id, note, me.id)
            allocateLocked(tx, rel.id, me.id)
        }
        return summaryForParty(me, rel)
    }

    /** Paketi kapatır ve planlı derslere ayrılan haklarını geri alır. İlişki kilitli olmalı. */
    private fun closeLocked(tx: DSLContext, packageId: UUID, note: String, actorId: UUID) {
        val closed = tx.update(PACKAGES)
            .set(PACKAGES.STATUS, PackageStatus.CLOSED)
            .set(PACKAGES.CLOSED_AT, now())
            .where(PACKAGES.ID.eq(packageId)).and(PACKAGES.STATUS.eq(PackageStatus.ACTIVE))
            .execute()
        if (closed == 0) throw conflict("package_closed", "Paket zaten kapatılmış")
        val reserved = tx.select(SESSION_PARTICIPANTS.SESSION_ID, SESSION_PARTICIPANTS.STUDENT_ID)
            .from(SESSION_PARTICIPANTS)
            .where(SESSION_PARTICIPANTS.PACKAGE_ID.eq(packageId))
            .and(SESSION_PARTICIPANTS.CREDIT_STATE.eq(CreditState.RESERVED))
            .fetch()
        for (r in reserved) {
            setState(tx, r.value1(), r.value2(), CreditState.NONE, null)
            ledger(tx, packageId, r.value1(), LedgerKind.RELEASE, 1, note, actorId)
        }
    }

    // ---- Ders olayları (SessionService ve RelationshipService çağırır, kendi işlemleri içinde) ----

    /** Paketsiz planlı ve yapılmış derslere uygun paketlerden hak ayırır. */
    fun allocate(tx: DSLContext, relationshipIds: Collection<UUID?>, actorId: UUID?) {
        for (id in relationshipIds.filterNotNull().distinct().sorted()) {
            lockRelationship(tx, id)
            allocateLocked(tx, id, actorId)
        }
    }

    /** Ders yapıldı: rezerve haklar kullanılır, paketsiz kalanlar için paket aranır. */
    fun onCompleted(tx: DSLContext, sessionIds: Collection<UUID>) {
        if (sessionIds.isEmpty()) return
        // Grup dersinden ayrılan veya gelmeyenin hakkı "kullanıldı"ya çevrilmez.
        val rows = participants(tx, sessionIds).filter { it.status !in ABSENT }
        for (p in rows.filter { it.state == CreditState.RESERVED || it.state == CreditState.BURNED }) {
            setState(tx, p.sessionId, p.studentId, CreditState.CONSUMED, p.packageId)
            ledger(tx, p.packageId!!, p.sessionId, LedgerKind.CONSUME, 0, null, null)
        }
        allocate(tx, rows.filter { it.state == CreditState.NONE }.map { it.relationshipId }, null)
    }

    /**
     * Dersler iptal edildi. Öğrencinin hocanın süresi içinde yaptığı geç iptalde (hoca öyle ayarladıysa) hak yanar,
     * diğer durumlarda iade edilir ve sıradaki paketsiz derse aktarılır.
     */
    fun onCancelled(
        tx: DSLContext,
        sessionIds: Collection<UUID>,
        cancelledBy: UUID,
        burnAllowed: Boolean = true,
        /** Sadece bu öğrencinin hakkı (grup dersinden ayrılma). */
        only: UUID? = null,
        /** Dokunulmayacak (ders, öğrenci) çiftleri. */
        skip: Set<kotlin.Pair<UUID, UUID>> = emptySet(),
        /** İade kaydındaki açıklama. */
        note: String = "İptal",
    ) {
        if (sessionIds.isEmpty()) return
        val sessions = tx.selectFrom(SESSIONS).where(SESSIONS.ID.`in`(sessionIds)).fetch().associateBy { it.id }
        val rows = participants(tx, sessionIds).filter {
            it.state != CreditState.NONE && (only == null || it.studentId == only) && (it.sessionId to it.studentId) !in skip
        }
        val policies = mutableMapOf<UUID, CreditPolicy>()
        for (p in rows) {
            val session = sessions.getValue(p.sessionId)
            val policy = policies.getOrPut(session.trainerId) { policy(session.trainerId, tx) }
            val burn = burnAllowed && cancelledBy != session.trainerId && p.state == CreditState.RESERVED &&
                isLateCancel(policy, session.startsAt)
            if (burn) {
                setState(tx, p.sessionId, p.studentId, CreditState.BURNED, p.packageId)
                ledger(tx, p.packageId!!, p.sessionId, LedgerKind.BURN, 0, "Geç iptal", cancelledBy)
            } else {
                release(tx, p, note, cancelledBy)
            }
        }
        allocate(tx, rows.map { it.relationshipId }, cancelledBy)
    }

    /** Öğrenci derse gelmedi: hocanın kuralına göre hak yanar veya iade edilir. */
    fun onNoShow(tx: DSLContext, sessionId: UUID, trainerId: UUID, only: UUID? = null) {
        val policy = policy(trainerId, tx)
        val rows = participants(tx, listOf(sessionId)).filter {
            it.state != CreditState.NONE && it.status != "cancelled" && (only == null || it.studentId == only)
        }
        for (p in rows) {
            if (policy.noShowBurns) {
                if (p.state != CreditState.BURNED) {
                    setState(tx, p.sessionId, p.studentId, CreditState.BURNED, p.packageId)
                    ledger(tx, p.packageId!!, p.sessionId, LedgerKind.BURN, 0, "Gelmedi", trainerId)
                }
            } else {
                release(tx, p, "Gelmedi, hak iade edildi", trainerId)
            }
        }
        allocate(tx, rows.map { it.relationshipId }, trainerId)
    }

    /** Ders taşınınca: yeni tarih ayrılan paketin son kullanma tarihinden sonraysa hak o pakete döner. */
    fun releaseExpired(tx: DSLContext, sessionId: UUID, actorId: UUID) {
        val start = tx.select(SESSIONS.STARTS_AT).from(SESSIONS).where(SESSIONS.ID.eq(sessionId))
            .fetchSingle(SESSIONS.STARTS_AT)!!
        val date = start.atZoneSameInstant(zone).toLocalDate()
        participants(tx, listOf(sessionId)).filter { it.state == CreditState.RESERVED }.forEach { p ->
            val expiresOn = tx.select(PACKAGES.EXPIRES_ON).from(PACKAGES).where(PACKAGES.ID.eq(p.packageId!!))
                .fetchSingle(PACKAGES.EXPIRES_ON)
            if (expiresOn != null && date.isAfter(expiresOn)) release(tx, p, "Saat değişti", actorId)
        }
    }

    private fun release(tx: DSLContext, p: Participant, note: String, actorId: UUID?) {
        setState(tx, p.sessionId, p.studentId, CreditState.NONE, null)
        // Kullanılmış veya yanmış hak da iade edilirse kalan hakka +1 döner.
        ledger(tx, p.packageId!!, p.sessionId, LedgerKind.RELEASE, 1, note, actorId)
    }

    // ---- İç ----

    private data class Participant(
        val sessionId: UUID,
        val studentId: UUID,
        val relationshipId: UUID?,
        val packageId: UUID?,
        val state: String,
        val status: String,
    )

    private fun participants(tx: DSLContext, sessionIds: Collection<UUID>): List<Participant> =
        tx.selectFrom(SESSION_PARTICIPANTS)
            .where(SESSION_PARTICIPANTS.SESSION_ID.`in`(sessionIds))
            .forUpdate()
            .fetch { Participant(it.sessionId, it.studentId, it.relationshipId, it.packageId, it.creditState, it.status) }

    private fun allocateLocked(tx: DSLContext, relationshipId: UUID, actorId: UUID?) {
        // Süresi dolmuş paket de son kullanma tarihinden önceki dersleri karşılayabilir; tarih kontrolü ders bazında yapılır.
        val pools = packageViews(tx, relationshipId)
            .filter { it.status == PackageStatus.ACTIVE && it.remaining > 0 }
            // Eski paketten düşülür. Paket yalnızca tanımlandığı andan sonra başlayan dersleri karşılar.
            .sortedBy { it.createdAt }
            .map { Pool(it.id, it.createdAt.toInstant(), it.expiresOn, it.remaining) }
        if (pools.isEmpty()) return

        val candidates = tx.select(
            SESSION_PARTICIPANTS.SESSION_ID,
            SESSION_PARTICIPANTS.STUDENT_ID,
            SESSIONS.STARTS_AT,
            SESSIONS.STATUS,
        )
            .from(SESSION_PARTICIPANTS)
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_PARTICIPANTS.SESSION_ID))
            .where(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(relationshipId))
            .and(SESSION_PARTICIPANTS.CREDIT_STATE.eq(CreditState.NONE))
            .and(SESSION_PARTICIPANTS.STATUS.notIn(ABSENT))
            .and(SESSIONS.STATUS.`in`(STATUS_SCHEDULED, STATUS_COMPLETED))
            .and(SESSIONS.STARTS_AT.ge(pools.minOf { it.from }.atOffset(java.time.ZoneOffset.UTC)))
            .orderBy(SESSIONS.STARTS_AT)
            .fetch()

        for (c in candidates) {
            val date = c.value3().atZoneSameInstant(zone).toLocalDate()
            val pool = pools.firstOrNull {
                it.left > 0 && !c.value3().toInstant().isBefore(it.from) && (it.until == null || !date.isAfter(it.until))
            }
                ?: continue
            pool.left--
            val done = c.value4() == STATUS_COMPLETED
            setState(tx, c.value1(), c.value2(), if (done) CreditState.CONSUMED else CreditState.RESERVED, pool.id)
            ledger(tx, pool.id, c.value1(), if (done) LedgerKind.CONSUME else LedgerKind.RESERVE, -1, null, actorId)
        }
    }

    private class Pool(val id: UUID, val from: java.time.Instant, val until: LocalDate?, var left: Int)

    private fun packageViews(tx: DSLContext, relationshipId: UUID): List<PackageView> =
        packageViews(tx, setOf(relationshipId))[relationshipId].orEmpty()

    /** İlişki -> paketleri, en yenisi ilk; paketi olmayan ilişki yer almaz. */
    private fun packageViews(tx: DSLContext, relationshipIds: Set<UUID>): Map<UUID, List<PackageView>> {
        val packages = tx.selectFrom(PACKAGES)
            .where(PACKAGES.RELATIONSHIP_ID.`in`(relationshipIds))
            .orderBy(PACKAGES.CREATED_AT.desc())
            .fetch()
        if (packages.isEmpty()) return emptyMap()
        val ids = packages.map { it.id }
        val adjustments = tx.select(PACKAGE_LEDGER.PACKAGE_ID, DSL.sum(PACKAGE_LEDGER.AMOUNT))
            .from(PACKAGE_LEDGER)
            .where(PACKAGE_LEDGER.PACKAGE_ID.`in`(ids))
            .and(PACKAGE_LEDGER.KIND.eq(LedgerKind.ADJUST))
            .groupBy(PACKAGE_LEDGER.PACKAGE_ID)
            .fetchMap({ it.value1() }, { it.value2()?.toInt() ?: 0 })
        val counts = tx.select(SESSION_PARTICIPANTS.PACKAGE_ID, SESSION_PARTICIPANTS.CREDIT_STATE, DSL.count())
            .from(SESSION_PARTICIPANTS)
            .where(SESSION_PARTICIPANTS.PACKAGE_ID.`in`(ids))
            .groupBy(SESSION_PARTICIPANTS.PACKAGE_ID, SESSION_PARTICIPANTS.CREDIT_STATE)
            .fetch()
            .groupBy({ it.value1() }, { it.value2() to it.value3() })
            .mapValues { it.value.toMap() }
        val lastUse = lastUseDays(tx, ids)
        val gymNames = packages.mapNotNull { it.gymId }.toSet().takeIf { it.isNotEmpty() }?.let { gyms ->
            tx.select(GYMS.ID, GYMS.NAME).from(GYMS).where(GYMS.ID.`in`(gyms)).fetch().associate { it.value1() to it.value2() }
        }.orEmpty()
        val paidOrigins = packages.mapNotNull { it.originId }.toSet().takeIf { it.isNotEmpty() }?.let { origins ->
            tx.select(PACKAGES.ID, PACKAGES.PAID_AT).from(PACKAGES).where(PACKAGES.ID.`in`(origins)).and(PACKAGES.PAID_AT.isNotNull)
                .fetchMap(PACKAGES.ID, PACKAGES.PAID_AT)
        }.orEmpty()
        val today = today()
        return packages.groupBy({ it.relationshipId }) { p ->
            val c = counts[p.id].orEmpty()
            val reserved = c[CreditState.RESERVED] ?: 0
            val consumed = c[CreditState.CONSUMED] ?: 0
            val burned = c[CreditState.BURNED] ?: 0
            val adj = adjustments[p.id] ?: 0
            val paidAt = if (p.originId == null) p.paidAt else paidOrigins[p.originId]
            PackageView(
                id = p.id,
                totalCredits = p.totalCredits,
                adjustments = adj,
                reserved = reserved,
                consumed = consumed,
                burned = burned,
                remaining = p.totalCredits + adj - reserved - consumed - burned,
                expiresOn = p.expiresOn,
                expired = p.expiresOn?.isBefore(today) == true,
                status = p.status,
                price = p.price,
                note = p.note,
                paid = paidAt != null,
                paidOn = paidAt?.let(::dayOf),
                gym = p.gymId?.let { GymRef(it, gymNames.getValue(it)) },
                transferred = p.originId != null,
                moved = p.movedTo != null,
                finishedOn = lastUse[p.id].takeIf { reserved == 0 && p.totalCredits + adj - consumed - burned <= 0 },
                createdAt = p.createdAt.atZoneSameInstant(zone).toOffsetDateTime(),
                closedAt = p.closedAt?.atZoneSameInstant(zone)?.toOffsetDateTime(),
            )
        }
    }

    /** Paket -> hak harcayan son hareketin günü: kullanılan/yanan dersin ya da elle düşmenin tarihi. */
    private fun lastUseDays(tx: DSLContext, ids: List<UUID>): Map<UUID, LocalDate> {
        val lessons = tx.select(SESSION_PARTICIPANTS.PACKAGE_ID, DSL.max(SESSIONS.STARTS_AT))
            .from(SESSION_PARTICIPANTS)
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_PARTICIPANTS.SESSION_ID))
            .where(SESSION_PARTICIPANTS.PACKAGE_ID.`in`(ids))
            .and(SESSION_PARTICIPANTS.CREDIT_STATE.`in`(CreditState.CONSUMED, CreditState.BURNED))
            .groupBy(SESSION_PARTICIPANTS.PACKAGE_ID)
            .fetch { it.value1()!! to it.value2()!! }
        val adjustments = tx.select(PACKAGE_LEDGER.PACKAGE_ID, DSL.max(PACKAGE_LEDGER.CREATED_AT))
            .from(PACKAGE_LEDGER)
            .where(PACKAGE_LEDGER.PACKAGE_ID.`in`(ids))
            .and(PACKAGE_LEDGER.KIND.eq(LedgerKind.ADJUST)).and(PACKAGE_LEDGER.AMOUNT.lt(0))
            .groupBy(PACKAGE_LEDGER.PACKAGE_ID)
            .fetch { it.value1()!! to it.value2()!! }
        return (lessons + adjustments)
            .groupBy({ it.first }, { it.second.atZoneSameInstant(zone).toLocalDate() })
            .mapValues { it.value.max() }
    }

    private fun setState(tx: DSLContext, sessionId: UUID, studentId: UUID, state: String, packageId: UUID?) {
        tx.update(SESSION_PARTICIPANTS)
            .set(SESSION_PARTICIPANTS.CREDIT_STATE, state)
            .set(SESSION_PARTICIPANTS.PACKAGE_ID, packageId)
            .where(SESSION_PARTICIPANTS.SESSION_ID.eq(sessionId))
            .and(SESSION_PARTICIPANTS.STUDENT_ID.eq(studentId))
            .execute()
    }

    private fun ledger(tx: DSLContext, packageId: UUID, sessionId: UUID?, kind: String, amount: Int, note: String?, actorId: UUID?) {
        tx.insertInto(PACKAGE_LEDGER)
            .set(PACKAGE_LEDGER.ID, UUID.randomUUID())
            .set(PACKAGE_LEDGER.PACKAGE_ID, packageId)
            .set(PACKAGE_LEDGER.SESSION_ID, sessionId)
            .set(PACKAGE_LEDGER.KIND, kind)
            .set(PACKAGE_LEDGER.AMOUNT, amount)
            .set(PACKAGE_LEDGER.NOTE, note)
            .set(PACKAGE_LEDGER.CREATED_BY, actorId)
            .set(PACKAGE_LEDGER.CREATED_AT, now())
            .execute()
    }

    /** Aynı ilişkinin hak işlemleri sıraya girer; iki eş zamanlı işlem aynı hakkı iki derse veremez. */
    private fun lockRelationship(tx: DSLContext, relationshipId: UUID) {
        tx.select(RELATIONSHIPS.ID).from(RELATIONSHIPS).where(RELATIONSHIPS.ID.eq(relationshipId)).forUpdate().fetch()
    }

    private fun loadForParty(me: User, relationshipId: UUID): RelationshipsRecord {
        val rel = dsl.selectFrom(RELATIONSHIPS).where(RELATIONSHIPS.ID.eq(relationshipId)).fetchOne()
            ?: throw notFound("İlişki bulunamadı")
        if (rel.trainerId != me.id && rel.studentId != me.id) throw notFound("İlişki bulunamadı")
        return rel
    }

    /** Paketi yönetebilen tek taraf: salonun sattığını o salonun yöneticisi, hocanın eklediğini hoca. */
    private fun loadPackageForOwner(me: User, packageId: UUID): Pair<PackagesRecord, RelationshipsRecord> {
        val pkg = dsl.selectFrom(PACKAGES).where(PACKAGES.ID.eq(packageId)).fetchOne() ?: throw notFound("Paket bulunamadı")
        if (pkg.gymId != null) {
            if (GymPackages.isManager(dsl, me.id, pkg.gymId)) {
                return pkg to dsl.selectFrom(RELATIONSHIPS).where(RELATIONSHIPS.ID.eq(pkg.relationshipId)).fetchSingle()
            }
            loadForParty(me, pkg.relationshipId)
            throw forbidden("Bu paketi salon yönetiyor")
        }
        val rel = loadForParty(me, pkg.relationshipId)
        if (rel.trainerId != me.id) throw forbidden("Paketi sadece hoca düzenleyebilir")
        return pkg to rel
    }

    /** Yönetici çalışmanın tarafı değilse özet verilmez (hocanın diğer paketleri ve hareketleri ona ait değildir). */
    private fun summaryForParty(me: User, rel: RelationshipsRecord): CreditSummary? =
        if (me.id == rel.trainerId || me.id == rel.studentId) summary(me, rel.id) else null

    private fun cleanNote(note: String?): String? {
        val n = note?.trim()?.ifEmpty { null } ?: return null
        if (n.length > 500) throw badRequest("invalid_note", "Not en fazla 500 karakter olabilir")
        return n
    }

    private fun today(): LocalDate = clock.instant().atZone(zone).toLocalDate()
    private fun now(): OffsetDateTime = OffsetDateTime.now(clock)

    companion object {
        val DEFAULT_POLICY = CreditPolicy(cancelWindowHours = 12, lateCancelBurns = true, noShowBurns = true)
        const val MAX_CANCEL_WINDOW_HOURS = 168
        const val MAX_PACKAGE_CREDITS = 500
        const val HISTORY_LIMIT = 100
        private val DATE = java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy")
        /** Birinin elle yaptığı hareketler. */
        private val MANUAL = listOf(LedgerKind.ADJUST, LedgerKind.PAID, LedgerKind.UNPAID)
        /** Derse katılmayan katılımcı durumları. */
        private val ABSENT = listOf("cancelled", "no_show", "invited")
        private const val STATUS_SCHEDULED = "scheduled"
        private const val STATUS_COMPLETED = "completed"
    }
}
