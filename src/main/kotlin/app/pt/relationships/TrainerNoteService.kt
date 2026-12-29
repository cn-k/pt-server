package app.pt.relationships

import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.TRAINER_NOTES
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.RelationshipsRecord
import app.pt.users.User
import org.jooq.DSLContext
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

data class TrainerNoteRequest(val body: String? = null)

/** updatedAt: hiç not yoksa null. */
data class TrainerNoteView(val body: String, val updatedAt: OffsetDateTime?)

/**
 * Hocanın öğrencisi için tuttuğu tek not. Yalnızca yazan hoca görür: öğrenciye, salon yöneticisine ve öğrencinin diğer
 * hocalarına hiçbir yanıtta gitmez. Çalışma bitince kalır; taraflardan biri hesabını silince silinir.
 */
class TrainerNoteService(
    private val dsl: DSLContext,
    private val relationships: RelationshipService,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun get(me: User, relationshipId: UUID): TrainerNoteView {
        requireTrainer(me, relationshipId)
        return dsl.selectFrom(TRAINER_NOTES).where(TRAINER_NOTES.RELATIONSHIP_ID.eq(relationshipId)).fetchOne()
            ?.let { TrainerNoteView(it.body, it.updatedAt) } ?: TrainerNoteView("", null)
    }

    /** Boş metin notu siler. */
    fun save(me: User, relationshipId: UUID, request: TrainerNoteRequest): TrainerNoteView {
        val body = (request.body ?: throw badRequest("invalid_body", "body alanı gerekli")).trim()
        if (body.length > MAX_LENGTH) throw badRequest("invalid_note", "Not en fazla $MAX_LENGTH karakter olabilir")
        val rel = requireTrainer(me, relationshipId)
        if (body.isEmpty()) {
            dsl.deleteFrom(TRAINER_NOTES).where(TRAINER_NOTES.RELATIONSHIP_ID.eq(rel.id)).execute()
            return TrainerNoteView("", null)
        }
        val now = OffsetDateTime.now(clock)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            // Hesap silmeyle aynı anda gelirse not geride kalmasın.
            val deleted = tx.select(USERS.DELETED_AT).from(USERS).where(USERS.ID.eq(rel.studentId)).forShare().fetchSingle().value1()
            if (deleted != null) throw conflict("student_deleted", "Öğrenci hesabını sildi, not eklenemez")
            tx.insertInto(TRAINER_NOTES)
                .set(TRAINER_NOTES.RELATIONSHIP_ID, rel.id)
                .set(TRAINER_NOTES.BODY, body)
                .set(TRAINER_NOTES.UPDATED_AT, now)
                .onConflict(TRAINER_NOTES.RELATIONSHIP_ID).doUpdate()
                .set(TRAINER_NOTES.BODY, body)
                .set(TRAINER_NOTES.UPDATED_AT, now)
                .execute()
        }
        return TrainerNoteView(body, now)
    }

    private fun requireTrainer(me: User, id: UUID): RelationshipsRecord {
        val rel = relationships.requireParty(me, id)
        if (rel.trainerId != me.id) throw forbidden("Bu notu yalnızca hoca görebilir")
        return rel
    }

    companion object {
        const val MAX_LENGTH = 2000

        /** Hesap silinirken: kişinin yazdığı ve kişi hakkında yazılmış notlar. Kişi kaydı kilitlendikten sonra çağrılır. */
        fun deleteFor(tx: DSLContext, userId: UUID) {
            tx.deleteFrom(TRAINER_NOTES).where(
                TRAINER_NOTES.RELATIONSHIP_ID.`in`(
                    tx.select(RELATIONSHIPS.ID).from(RELATIONSHIPS)
                        .where(RELATIONSHIPS.STUDENT_ID.eq(userId).or(RELATIONSHIPS.TRAINER_ID.eq(userId))),
                ),
            ).execute()
        }
    }
}
