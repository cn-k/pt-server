package app.pt.relationships

import app.pt.api.SqlState
import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.api.sqlStateOrNull
import app.pt.credits.CreditService
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.db.generated.Tables.SESSION_SERIES
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.RelationshipsRecord
import app.pt.users.User
import app.pt.users.UserRef
import app.pt.users.UserService
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import java.time.OffsetDateTime
import java.util.UUID

object RelationshipStatus {
    const val PENDING = "pending"
    const val ACTIVE = "active"
    const val REJECTED = "rejected"
    const val ENDED = "ended"
}

data class RelationshipView(
    val id: UUID,
    val trainer: UserRef,
    val student: UserRef,
    /** İsteği yapan kullanıcının bu ilişkideki rolü: "trainer" veya "student". */
    val myRole: String,
    val status: String,
    val initiatedByMe: Boolean,
    val canRespond: Boolean,
    val createdAt: OffsetDateTime,
    val startedAt: OffsetDateTime?,
    val endedAt: OffsetDateTime?,
    /** Kullanılabilir paket hakkı; ilişkinin hiç paketi yoksa null. */
    val creditsRemaining: Int?,
)

/** counterpartRole: karşı tarafın rolü. "student" = ben hocayım ve öğrenci ekliyorum; "trainer" = ben öğrenciyim ve hocaya istek atıyorum. */
data class CreateRelationshipRequest(val email: String?, val counterpartRole: String?)

data class RespondRequest(val accept: Boolean?)

class RelationshipService(
    private val dsl: DSLContext,
    private val users: UserService,
    private val credits: CreditService,
) {
    fun list(me: User): List<RelationshipView> {
        val trainer = USERS.`as`("trainer")
        val student = USERS.`as`("student")
        val rows = dsl.select(RELATIONSHIPS.asterisk(), trainer.DISPLAY_NAME, student.DISPLAY_NAME)
            .from(RELATIONSHIPS)
            .join(trainer).on(trainer.ID.eq(RELATIONSHIPS.TRAINER_ID))
            .join(student).on(student.ID.eq(RELATIONSHIPS.STUDENT_ID))
            .where(RELATIONSHIPS.TRAINER_ID.eq(me.id).or(RELATIONSHIPS.STUDENT_ID.eq(me.id)))
            .orderBy(RELATIONSHIPS.CREATED_AT.desc())
            .fetch()
        val remaining = credits.remainingByRelationship(rows.map { it.get(RELATIONSHIPS.ID) })
        return rows.map { r ->
            val rel = r.into(RELATIONSHIPS)
            toView(
                rel,
                me,
                UserRef(rel.trainerId, r.get(trainer.DISPLAY_NAME)),
                UserRef(rel.studentId, r.get(student.DISPLAY_NAME)),
                remaining[rel.id],
            )
        }
    }

    fun get(me: User, id: UUID): RelationshipView =
        list(me).firstOrNull { it.id == id } ?: throw notFound("İlişki bulunamadı")

    fun request(me: User, body: CreateRelationshipRequest): RelationshipView {
        val email = body.email?.trim()?.takeIf { it.contains("@") }
            ?: throw badRequest("invalid_email", "Geçerli bir e-posta girin")
        val other = users.findByEmail(email)
            ?: throw notFound("Bu e-posta ile kayıtlı kullanıcı bulunamadı")
        if (other.id == me.id) throw badRequest("self_relationship", "Kendinizi ekleyemezsiniz")

        val (trainerId, studentId) = when (body.counterpartRole) {
            "student" -> me.id to other.id
            "trainer" -> other.id to me.id
            else -> throw badRequest("invalid_role", "counterpartRole 'student' veya 'trainer' olmalı")
        }
        val id = UUID.randomUUID()
        try {
            dsl.insertInto(RELATIONSHIPS)
                .set(RELATIONSHIPS.ID, id)
                .set(RELATIONSHIPS.TRAINER_ID, trainerId)
                .set(RELATIONSHIPS.STUDENT_ID, studentId)
                .set(RELATIONSHIPS.STATUS, RelationshipStatus.PENDING)
                .set(RELATIONSHIPS.INITIATED_BY, me.id)
                .execute()
        } catch (e: DataAccessException) {
            if (e.sqlStateOrNull() == SqlState.UNIQUE_VIOLATION) {
                throw conflict("relationship_exists", "Bu kişiyle zaten bekleyen veya aktif bir bağlantınız var")
            }
            throw e
        }
        return get(me, id)
    }

    fun respond(me: User, id: UUID, body: RespondRequest): RelationshipView {
        val accept = body.accept ?: throw badRequest("invalid_body", "accept alanı gerekli")
        val rel = loadForParty(me, id)
        if (rel.status != RelationshipStatus.PENDING) throw conflict("not_pending", "Bu istek artık beklemede değil")
        if (rel.initiatedBy == me.id) throw forbidden("Kendi gönderdiğiniz isteği yanıtlayamazsınız")

        dsl.update(RELATIONSHIPS)
            .set(RELATIONSHIPS.STATUS, if (accept) RelationshipStatus.ACTIVE else RelationshipStatus.REJECTED)
            .set(RELATIONSHIPS.STARTED_AT, if (accept) OffsetDateTime.now() else null)
            .where(RELATIONSHIPS.ID.eq(id))
            .execute()
        return get(me, id)
    }

    /**
     * İlişkiyi bitirir. Geçmiş dersler olduğu gibi kalır (eski hoca etiketiyle görünür);
     * gelecekteki bekleyen ve planlı dersler iptal edilir, tekrarlayan seriler sonlandırılır.
     */
    fun end(me: User, id: UUID): RelationshipView {
        val rel = loadForParty(me, id)
        if (rel.status != RelationshipStatus.ACTIVE) throw conflict("not_active", "Sadece aktif bağlantı sonlandırılabilir")
        val now = OffsetDateTime.now()
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            tx.update(RELATIONSHIPS)
                .set(RELATIONSHIPS.STATUS, RelationshipStatus.ENDED)
                .set(RELATIONSHIPS.ENDED_AT, now)
                .where(RELATIONSHIPS.ID.eq(id))
                .execute()

            val futureSessionIds = tx.select(SESSIONS.ID)
                .from(SESSIONS)
                .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
                .where(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(id))
                .and(SESSIONS.STARTS_AT.gt(now))
                .and(SESSIONS.STATUS.`in`("requested", "scheduled"))
                .fetch(SESSIONS.ID)
            if (futureSessionIds.isNotEmpty()) {
                tx.update(SESSIONS)
                    .set(SESSIONS.STATUS, "cancelled")
                    .set(SESSIONS.CANCELLED_BY, me.id)
                    .set(SESSIONS.CANCEL_REASON, "Bağlantı sonlandırıldı")
                    .set(SESSIONS.UPDATED_AT, now)
                    .where(SESSIONS.ID.`in`(futureSessionIds))
                    .execute()
                tx.update(SESSION_PARTICIPANTS)
                    .set(SESSION_PARTICIPANTS.STATUS, "cancelled")
                    .where(SESSION_PARTICIPANTS.SESSION_ID.`in`(futureSessionIds))
                    .execute()
                // Bağlantı bitince gelecekteki derslerin hakları her durumda iade edilir.
                credits.onCancelled(tx, futureSessionIds, cancelledBy = me.id, burnAllowed = false)
            }
            tx.update(SESSION_SERIES)
                .set(SESSION_SERIES.STATUS, "ended")
                .where(SESSION_SERIES.RELATIONSHIP_ID.eq(id))
                .and(SESSION_SERIES.STATUS.`in`("requested", "active"))
                .execute()
        }
        return get(me, id)
    }

    /** Ders planlamak için: kullanıcının taraf olduğu aktif ilişkiyi döndürür. */
    fun requireActiveForParty(me: User, id: UUID): RelationshipsRecord {
        val rel = loadForParty(me, id)
        if (rel.status != RelationshipStatus.ACTIVE) throw conflict("not_active", "Bu bağlantı aktif değil")
        return rel
    }

    private fun loadForParty(me: User, id: UUID): RelationshipsRecord {
        val rel = dsl.selectFrom(RELATIONSHIPS).where(RELATIONSHIPS.ID.eq(id)).fetchOne()
            ?: throw notFound("İlişki bulunamadı")
        if (rel.trainerId != me.id && rel.studentId != me.id) throw notFound("İlişki bulunamadı")
        return rel
    }

    private fun toView(rel: RelationshipsRecord, me: User, trainer: UserRef, student: UserRef, creditsRemaining: Int?) = RelationshipView(
        id = rel.id,
        trainer = trainer,
        student = student,
        myRole = if (rel.trainerId == me.id) "trainer" else "student",
        status = rel.status,
        initiatedByMe = rel.initiatedBy == me.id,
        canRespond = rel.status == RelationshipStatus.PENDING && rel.initiatedBy != me.id,
        createdAt = rel.createdAt,
        startedAt = rel.startedAt,
        endedAt = rel.endedAt,
        creditsRemaining = creditsRemaining,
    )
}
