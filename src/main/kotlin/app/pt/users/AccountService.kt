package app.pt.users

import app.pt.db.generated.Tables.AVAILABILITY_WEEKS
import app.pt.db.generated.Tables.BODY_MEASUREMENTS
import app.pt.db.generated.Tables.EXERCISE_TAGS
import app.pt.db.generated.Tables.TAGS
import app.pt.db.generated.Tables.PARQ_RESPONSES
import app.pt.db.generated.Tables.FEEDBACK
import app.pt.db.generated.Tables.NOTIFICATION_OUTBOX
import app.pt.db.generated.Tables.PUSH_TOKENS
import app.pt.db.generated.Tables.INVITES
import app.pt.db.generated.Tables.RELATIONSHIP_REQUEST_ATTEMPTS
import app.pt.db.generated.Tables.TRAINER_AVAILABILITY
import app.pt.db.generated.Tables.USERS
import app.pt.gyms.GymLinks
import app.pt.gyms.GymService
import app.pt.nutrition.NutritionService
import app.pt.programs.PersonalWorkoutService
import app.pt.programs.ProgramService
import app.pt.relationships.RelationshipService
import app.pt.relationships.TrainerNoteService
import org.jooq.DSLContext
import java.time.LocalDate
import java.time.OffsetDateTime

/**
 * Hesap silme. Kişi kaydı anonimleştirilir: ad soyad "(hesap silindi)" ekiyle kalır, böylece hocanın geçmiş
 * dersleri, paketleri ve gelirleri bozulmaz. E-posta, telefon, doğum tarihi, cinsiyet, ölçümler, beslenme kayıtları, hoca notları
 * ve hiçbir öğrenciye atanmamış programlar silinir; aktif çalışmalar biter. Aynı e-postayla yeniden kayıt olan kişi boş, yeni bir hesapla başlar.
 */
class AccountService(
    private val dsl: DSLContext,
    private val relationships: RelationshipService,
    private val gyms: GymService,
) {
    fun delete(me: User) {
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            GymLinks.lock(tx)
            relationships.endAllForDeletion(tx, me.id)
            gyms.removeForDeletion(tx, me.id)
            tx.deleteFrom(BODY_MEASUREMENTS).where(BODY_MEASUREMENTS.USER_ID.eq(me.id)).execute()
            tx.deleteFrom(EXERCISE_TAGS).where(EXERCISE_TAGS.OWNER_ID.eq(me.id)).execute()
            tx.deleteFrom(TAGS).where(TAGS.OWNER_ID.eq(me.id)).execute()
            tx.deleteFrom(PARQ_RESPONSES).where(PARQ_RESPONSES.USER_ID.eq(me.id)).execute()
            NutritionService.deleteFor(tx, me.id)
            PersonalWorkoutService.deleteFor(tx, me.id)
            ProgramService.deleteUnassigned(tx, me.id)
            tx.deleteFrom(AVAILABILITY_WEEKS).where(AVAILABILITY_WEEKS.TRAINER_ID.eq(me.id)).execute()
            tx.deleteFrom(TRAINER_AVAILABILITY).where(TRAINER_AVAILABILITY.TRAINER_ID.eq(me.id)).execute()
            tx.deleteFrom(RELATIONSHIP_REQUEST_ATTEMPTS).where(RELATIONSHIP_REQUEST_ATTEMPTS.REQUESTER_ID.eq(me.id)).execute()
            tx.deleteFrom(INVITES).where(INVITES.TRAINER_ID.eq(me.id)).and(INVITES.USED_AT.isNull).execute()
            tx.deleteFrom(PUSH_TOKENS).where(PUSH_TOKENS.USER_ID.eq(me.id)).execute()
            tx.deleteFrom(NOTIFICATION_OUTBOX).where(NOTIFICATION_OUTBOX.USER_ID.eq(me.id)).execute()
            tx.update(FEEDBACK).set(FEEDBACK.USER_ID, null as java.util.UUID?).where(FEEDBACK.USER_ID.eq(me.id)).execute()
            tx.update(USERS)
                .set(USERS.FIREBASE_UID, "deleted-${me.id}")
                .set(USERS.EMAIL, null as String?)
                .set(USERS.EMAIL_VERIFIED, false)
                .set(USERS.PHONE, null as String?)
                .set(USERS.BIRTH_DATE, null as LocalDate?)
                .set(USERS.GENDER, null as String?)
                .set(USERS.HEIGHT_CM, null as java.math.BigDecimal?)
                .set(USERS.IS_TRAINER, false)
                .set(USERS.ACCEPTS_EMAIL_REQUESTS, false)
                .set(USERS.DISPLAY_NAME, (me.displayName.take(200 - SUFFIX.length) + SUFFIX))
                .set(USERS.HEALTH_CONSENT_AT, null as OffsetDateTime?)
                .set(USERS.DELETED_AT, OffsetDateTime.now())
                .where(USERS.ID.eq(me.id))
                .execute()
            TrainerNoteService.deleteFor(tx, me.id)
        }
    }

    companion object {
        const val SUFFIX = " (hesap silindi)"
    }
}
