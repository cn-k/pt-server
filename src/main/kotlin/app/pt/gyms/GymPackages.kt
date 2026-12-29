package app.pt.gyms

import app.pt.credits.CreditState
import app.pt.credits.LedgerKind
import app.pt.credits.PackageStatus
import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.PACKAGES
import app.pt.db.generated.Tables.PACKAGE_LEDGER
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.time.LocalDate
import java.util.UUID

object PackagesBy {
    const val TRAINER = "trainer"
    const val GYM = "gym"
    val ALL = setOf(TRAINER, GYM)
}

/**
 * Salonun sattığı paketler. Şubenin ayarı (`gyms.packages_by`) ve hocanın istisnası (`gym_members.packages_by`) yalnızca
 * yeni paketi kimin ekleyeceğini belirler; var olan paketin sahibi `packages.gym_id`dir ve değişmez.
 */
object GymPackages {
    val EFFECTIVE: org.jooq.Field<String> = DSL.coalesce(GYM_MEMBERS.PACKAGES_BY, GYMS.PACKAGES_BY)

    /** İlişki -> paketlerini satan salon; paketi hocanın eklediği ilişkiler yer almaz. */
    fun sellers(tx: DSLContext, relationshipIds: Collection<UUID>): Map<UUID, GymRef> {
        if (relationshipIds.isEmpty()) return emptyMap()
        return tx.select(RELATIONSHIPS.ID, GYMS.ID, GYMS.NAME).from(RELATIONSHIPS)
            .join(GYMS).on(GYMS.ID.eq(RELATIONSHIPS.GYM_ID))
            .join(GYM_MEMBERS).on(GYM_MEMBERS.GYM_ID.eq(GYMS.ID)).and(GYM_MEMBERS.USER_ID.eq(RELATIONSHIPS.TRAINER_ID))
            .and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER))
            .where(RELATIONSHIPS.ID.`in`(relationshipIds)).and(EFFECTIVE.eq(PackagesBy.GYM))
            .fetch().associate { it.value1() to GymRef(it.value2(), it.value3()) }
    }

    /** Hoca -> paketlerini kimin girdiği. */
    fun byTrainer(tx: DSLContext, gymId: UUID): Map<UUID, String> =
        tx.select(GYM_MEMBERS.USER_ID, EFFECTIVE).from(GYM_MEMBERS)
            .join(GYMS).on(GYMS.ID.eq(GYM_MEMBERS.GYM_ID))
            .where(GYM_MEMBERS.GYM_ID.eq(gymId)).and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER))
            .fetch().associate { it.value1() to it.value2() }

    /** Süren çalışmalarda bu salonun sattığı, süresi dolmamış ve hakkı ya da ayrılmış dersi olan paket var mı? */
    fun hasOpen(tx: DSLContext, gymId: UUID, which: Condition, today: LocalDate): Boolean {
        val adjusted = DSL.field(
            DSL.select(DSL.coalesce(DSL.sum(PACKAGE_LEDGER.AMOUNT), DSL.inline(java.math.BigDecimal.ZERO))).from(PACKAGE_LEDGER)
                .where(PACKAGE_LEDGER.PACKAGE_ID.eq(PACKAGES.ID)).and(PACKAGE_LEDGER.KIND.eq(LedgerKind.ADJUST)),
        )
        val used = DSL.field(
            DSL.selectCount().from(SESSION_PARTICIPANTS)
                .where(SESSION_PARTICIPANTS.PACKAGE_ID.eq(PACKAGES.ID))
                .and(SESSION_PARTICIPANTS.CREDIT_STATE.`in`(CreditState.CONSUMED, CreditState.BURNED)),
        )
        return tx.fetchExists(
            tx.selectOne().from(PACKAGES)
                .join(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(PACKAGES.RELATIONSHIP_ID))
                .where(which).and(RELATIONSHIPS.STATUS.eq("active"))
                .and(PACKAGES.GYM_ID.eq(gymId))
                .and(PACKAGES.STATUS.eq(PackageStatus.ACTIVE))
                .and(PACKAGES.EXPIRES_ON.isNull.or(PACKAGES.EXPIRES_ON.ge(today)))
                .and(PACKAGES.TOTAL_CREDITS.cast(java.math.BigDecimal::class.java).plus(adjusted).gt(used.cast(java.math.BigDecimal::class.java))),
        )
    }

    fun isManager(tx: DSLContext, userId: UUID, gymId: UUID): Boolean = tx.fetchExists(
        GYM_MEMBERS,
        GYM_MEMBERS.USER_ID.eq(userId).and(GYM_MEMBERS.GYM_ID.eq(gymId)).and(GYM_MEMBERS.ROLE.eq(GymRole.MANAGER)),
    )
}
