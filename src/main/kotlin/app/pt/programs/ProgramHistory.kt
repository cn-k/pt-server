package app.pt.programs

import app.pt.db.generated.Tables.PROGRAM_ASSIGNMENTS
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.objectMapper
import org.jooq.Condition
import org.jooq.DSLContext
import java.time.OffsetDateTime
import java.util.UUID

/** Öğrenciye atanmış bir program; `endedAt` null ise güncel olan. */
data class ProgramAssignmentView(
    val id: UUID,
    val name: String,
    val dayNames: List<String>,
    val assignedAt: OffsetDateTime,
    val endedAt: OffsetDateTime?,
)

/** Atama kayıtları. Çağıran, yetkiyi kontrol eder ve değişiklikleri kendi işlemi (transaction) içinde yapar. */
object ProgramHistory {
    private val json = objectMapper()

    fun open(tx: DSLContext, relationshipId: UUID, programId: UUID, now: OffsetDateTime) {
        tx.insertInto(PROGRAM_ASSIGNMENTS)
            .set(PROGRAM_ASSIGNMENTS.ID, UUID.randomUUID())
            .set(PROGRAM_ASSIGNMENTS.RELATIONSHIP_ID, relationshipId)
            .set(PROGRAM_ASSIGNMENTS.PROGRAM_ID, programId)
            .set(PROGRAM_ASSIGNMENTS.ASSIGNED_AT, now)
            .execute()
    }

    /** Bağlantının güncel programını kapatır ve programın o anki halini saklar. */
    fun close(tx: DSLContext, relationshipId: UUID, now: OffsetDateTime) {
        closeWhere(tx, PROGRAM_ASSIGNMENTS.RELATIONSHIP_ID.eq(relationshipId), now)
        tx.update(RELATIONSHIPS).setNull(RELATIONSHIPS.ASSIGNED_PROGRAM_ID).where(RELATIONSHIPS.ID.eq(relationshipId)).execute()
    }

    /** Program silinmeden (arşivlenmeden) önce: atandığı herkeste geçmişe geçer. */
    fun closeProgram(tx: DSLContext, programId: UUID, now: OffsetDateTime) {
        closeWhere(tx, PROGRAM_ASSIGNMENTS.PROGRAM_ID.eq(programId), now)
        tx.update(RELATIONSHIPS).setNull(RELATIONSHIPS.ASSIGNED_PROGRAM_ID)
            .where(RELATIONSHIPS.ASSIGNED_PROGRAM_ID.eq(programId)).execute()
    }

    private fun closeWhere(tx: DSLContext, filter: Condition, now: OffsetDateTime) {
        tx.selectFrom(PROGRAM_ASSIGNMENTS).where(filter).and(PROGRAM_ASSIGNMENTS.ENDED_AT.isNull).fetch().forEach { a ->
            val program = ProgramService(tx).load(a.programId)
            tx.update(PROGRAM_ASSIGNMENTS)
                .set(PROGRAM_ASSIGNMENTS.ENDED_AT, now)
                .set(PROGRAM_ASSIGNMENTS.NAME, program.name)
                .set(PROGRAM_ASSIGNMENTS.SNAPSHOT, json.writeValueAsString(program))
                .where(PROGRAM_ASSIGNMENTS.ID.eq(a.id))
                .execute()
        }
    }

    /** En yeni en üstte. */
    fun list(dsl: DSLContext, relationshipId: UUID): List<ProgramAssignmentView> =
        dsl.selectFrom(PROGRAM_ASSIGNMENTS)
            .where(PROGRAM_ASSIGNMENTS.RELATIONSHIP_ID.eq(relationshipId))
            .orderBy(PROGRAM_ASSIGNMENTS.ENDED_AT.desc().nullsFirst(), PROGRAM_ASSIGNMENTS.ASSIGNED_AT.desc())
            .fetch()
            .map { a ->
                val program = content(dsl, a.programId, a.snapshot)
                ProgramAssignmentView(a.id, program.name, program.days.map { it.name }, a.assignedAt, a.endedAt)
            }

    /** Atamanın içeriği: güncel olanda programın kendisi, bitmişte o günkü kopyası; kayıt yoksa null. */
    fun program(dsl: DSLContext, relationshipId: UUID, assignmentId: UUID): ProgramView? =
        dsl.selectFrom(PROGRAM_ASSIGNMENTS)
            .where(PROGRAM_ASSIGNMENTS.ID.eq(assignmentId)).and(PROGRAM_ASSIGNMENTS.RELATIONSHIP_ID.eq(relationshipId))
            .fetchOne()
            ?.let { content(dsl, it.programId, it.snapshot) }

    /** Güncel ve geçmiş programların içerikleri, en yeni en üstte; `first` güncel program mı. */
    fun contents(dsl: DSLContext, relationshipId: UUID): List<Pair<Boolean, ProgramView>> =
        dsl.selectFrom(PROGRAM_ASSIGNMENTS)
            .where(PROGRAM_ASSIGNMENTS.RELATIONSHIP_ID.eq(relationshipId))
            .orderBy(PROGRAM_ASSIGNMENTS.ENDED_AT.desc().nullsFirst(), PROGRAM_ASSIGNMENTS.ASSIGNED_AT.desc())
            .fetch()
            .map { (it.endedAt == null) to content(dsl, it.programId, it.snapshot) }

    private fun content(dsl: DSLContext, programId: UUID, snapshot: String?): ProgramView =
        if (snapshot == null) ProgramService(dsl).load(programId) else json.readValue(snapshot, ProgramView::class.java)
}
