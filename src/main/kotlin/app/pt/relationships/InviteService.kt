package app.pt.relationships

import app.pt.api.SqlState
import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.notFound
import app.pt.api.sqlStateOrNull
import app.pt.db.generated.Tables.INVITES
import app.pt.db.generated.tables.records.InvitesRecord
import app.pt.gyms.GymLinks
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.USERS
import app.pt.users.User
import app.pt.users.requireCanInvite
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import java.security.SecureRandom
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

data class InviteView(val code: String, val link: String, val expiresAt: OffsetDateTime)

/** Davet ekranında kabul etmeden önce gösterilen bilgi; oturum gerekmez, bu yüzden yalnızca ad döner. */
data class InvitePreview(val trainerName: String)

data class AcceptInviteRequest(val code: String?)

/**
 * Hocanın öğrenci davet etmesi: 6 karakterlik kod ve link üretilir, WhatsApp vb. ile paylaşılır.
 * Öğrenci kodu kabul ettiğinde ilişki doğrudan aktif olur (daveti hoca gönderdiği için ayrıca onay gerekmez).
 */
class InviteService(
    private val dsl: DSLContext,
    private val relationships: RelationshipService,
    private val linkBase: String,
) {
    private val random = SecureRandom()

    fun create(me: User): InviteView {
        requireCanInvite(me)
        val expiresAt = OffsetDateTime.now().plus(VALIDITY)
        repeat(5) {
            val code = newCode()
            try {
                dsl.insertInto(INVITES)
                    .set(INVITES.ID, UUID.randomUUID())
                    .set(INVITES.CODE, code)
                    .set(INVITES.TRAINER_ID, me.id)
                    .set(INVITES.EXPIRES_AT, expiresAt)
                    .execute()
                return InviteView(code, "$linkBase/$code", expiresAt)
            } catch (e: DataAccessException) {
                if (e.sqlStateOrNull() != SqlState.UNIQUE_VIOLATION) throw e
                // Nadir kod çakışması: yeni kodla tekrar dene.
            }
        }
        error("Davet kodu üretilemedi")
    }

    /** Kodun sahibi hocanın adı. Kullanılmış ya da süresi dolmuş kodda ad verilmez, `accept` ile aynı hata döner. */
    fun preview(rawCode: String): InvitePreview {
        val code = normalize(rawCode)
        val invite = dsl.selectFrom(INVITES).where(INVITES.CODE.eq(code)).fetchOne()
            ?: throw notFound("Davet kodu bulunamadı")
        requireUsable(invite)
        val name = dsl.select(USERS.DISPLAY_NAME).from(USERS).where(USERS.ID.eq(invite.trainerId)).fetchOne(USERS.DISPLAY_NAME)
            ?: throw notFound("Davet kodu bulunamadı")
        return InvitePreview(name)
    }

    fun accept(me: User, body: AcceptInviteRequest): RelationshipView {
        val code = normalize(body.code)

        val relationshipId = dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            GymLinks.lock(tx)
            val invite = tx.selectFrom(INVITES).where(INVITES.CODE.eq(code)).forUpdate().fetchOne()
                ?: throw notFound("Davet kodu bulunamadı")
            requireUsable(invite)
            if (invite.trainerId == me.id) throw badRequest("self_relationship", "Kendi davet kodunuzu kullanamazsınız")

            GymLinks.requireCanBeStudent(tx, me.id)

            val open = tx.selectFrom(RELATIONSHIPS)
                .where(RELATIONSHIPS.TRAINER_ID.eq(invite.trainerId))
                .and(RELATIONSHIPS.STUDENT_ID.eq(me.id))
                .and(RELATIONSHIPS.STATUS.`in`(RelationshipStatus.PENDING, RelationshipStatus.ACTIVE))
                .forUpdate()
                .fetchOne()
            if (open?.status == RelationshipStatus.ACTIVE) throw conflict("relationship_exists", "Bu hocayla zaten bağlısınız")

            val previous = if (open == null) relationships.endedFor(tx, invite.trainerId, me.id) else null
            val id = if (previous != null) {
                // Aynı hocaya geri dönen öğrenci: eski kayıt yeniden açılır, yeni kayıt oluşmaz.
                relationships.reactivate(tx, previous)
                previous.id
            } else if (open != null) {
                tx.update(RELATIONSHIPS)
                    .set(RELATIONSHIPS.STATUS, RelationshipStatus.ACTIVE)
                    .set(RELATIONSHIPS.STARTED_AT, OffsetDateTime.now())
                    .where(RELATIONSHIPS.ID.eq(open.id))
                    .execute()
                open.id
            } else {
                val newId = UUID.randomUUID()
                tx.insertInto(RELATIONSHIPS)
                    .set(RELATIONSHIPS.ID, newId)
                    .set(RELATIONSHIPS.TRAINER_ID, invite.trainerId)
                    .set(RELATIONSHIPS.STUDENT_ID, me.id)
                    .set(RELATIONSHIPS.STATUS, RelationshipStatus.ACTIVE)
                    .set(RELATIONSHIPS.INITIATED_BY, invite.trainerId)
                    .set(RELATIONSHIPS.STARTED_AT, OffsetDateTime.now())
                    .execute()
                newId
            }
            tx.update(INVITES)
                .set(INVITES.USED_BY, me.id)
                .set(INVITES.USED_AT, OffsetDateTime.now())
                .where(INVITES.ID.eq(invite.id))
                .execute()
            GymLinks.linkRelationship(tx, id, OffsetDateTime.now())
            id
        }
        return relationships.get(me, relationshipId)
    }

    private fun normalize(code: String?): String = code?.trim()?.uppercase()?.takeIf { it.length == CODE_LENGTH }
        ?: throw badRequest("invalid_code", "Davet kodu $CODE_LENGTH karakter olmalı")

    private fun requireUsable(invite: InvitesRecord) {
        if (invite.usedAt != null) throw conflict("invite_used", "Bu davet kodu zaten kullanılmış")
        if (invite.expiresAt.isBefore(OffsetDateTime.now())) throw conflict("invite_expired", "Bu davet kodunun süresi dolmuş")
    }

    private fun newCode(): String = (1..CODE_LENGTH).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")

    companion object {
        const val CODE_LENGTH = 6
        // Karışan karakterler (0/O, 1/I/L) çıkarıldı.
        private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        private val VALIDITY: Duration = Duration.ofDays(7)
    }
}
