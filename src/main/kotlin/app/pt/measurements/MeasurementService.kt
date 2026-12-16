package app.pt.measurements

import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.db.generated.Tables.BODY_MEASUREMENTS
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.BodyMeasurementsRecord
import app.pt.relationships.RelationshipService
import app.pt.relationships.RelationshipStatus
import app.pt.sessions.SessionRules
import app.pt.users.User
import org.jooq.DSLContext
import org.jooq.TableField
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

data class MeasurementView(
    val id: UUID,
    val measuredOn: LocalDate,
    val weightKg: BigDecimal?,
    val bodyFatPct: BigDecimal?,
    val waistCm: BigDecimal?,
    val hipCm: BigDecimal?,
    val chestCm: BigDecimal?,
    val armCm: BigDecimal?,
    val thighCm: BigDecimal?,
    val note: String?,
    val recordedByMe: Boolean,
    val createdAt: OffsetDateTime,
)

data class CreateMeasurementRequest(
    val measuredOn: LocalDate? = null,
    val weightKg: BigDecimal? = null,
    val bodyFatPct: BigDecimal? = null,
    val waistCm: BigDecimal? = null,
    val hipCm: BigDecimal? = null,
    val chestCm: BigDecimal? = null,
    val armCm: BigDecimal? = null,
    val thighCm: BigDecimal? = null,
    val note: String? = null,
)

/**
 * Vücut ölçümleri. Ölçüm, bağlantının öğrencisine aittir.
 * Öğrenci kendi ölçümlerini her zaman görür ve girer; hoca sadece bağlantı aktifken.
 * Ölçümü sadece onu giren kişi ya da öğrencinin kendisi silebilir.
 */
class MeasurementService(
    private val dsl: DSLContext,
    private val relationships: RelationshipService,
    private val clock: Clock,
) {
    fun list(me: User, relationshipId: UUID): List<MeasurementView> {
        val studentId = studentFor(me, relationshipId)
        return dsl.selectFrom(BODY_MEASUREMENTS)
            .where(BODY_MEASUREMENTS.USER_ID.eq(studentId))
            .orderBy(BODY_MEASUREMENTS.MEASURED_ON.desc(), BODY_MEASUREMENTS.CREATED_AT.desc())
            .limit(MAX_LIST)
            .fetch { it.toView(me) }
    }

    fun create(me: User, relationshipId: UUID, body: CreateMeasurementRequest): MeasurementView {
        val studentId = studentFor(me, relationshipId)
        val consented = dsl.fetchExists(
            dsl.selectFrom(USERS).where(USERS.ID.eq(studentId)).and(USERS.HEALTH_CONSENT_AT.isNotNull),
        )
        if (!consented) {
            throw conflict(
                "health_consent_required",
                if (me.id == studentId) {
                    "Ölçüm kaydetmek için Profil'den ölçüm verilerin için açık rıza vermelisin."
                } else {
                    "Öğrenci ölçüm verileri için açık rıza vermedi. Öğrencinden Profil'inden onay vermesini iste."
                },
            )
        }
        val today = LocalDate.now(clock.withZone(SessionRules.ZONE))
        val measuredOn = body.measuredOn ?: today
        if (measuredOn.isAfter(today)) throw badRequest("invalid_date", "Ölçüm tarihi gelecekte olamaz")
        if (measuredOn.isBefore(today.minusYears(20))) throw badRequest("invalid_date", "Ölçüm tarihi geçerli değil")

        val values = listOf(
            Triple(BODY_MEASUREMENTS.WEIGHT_KG, body.weightKg, BigDecimal("500")),
            Triple(BODY_MEASUREMENTS.BODY_FAT_PCT, body.bodyFatPct, BigDecimal("80")),
            Triple(BODY_MEASUREMENTS.WAIST_CM, body.waistCm, BigDecimal("400")),
            Triple(BODY_MEASUREMENTS.HIP_CM, body.hipCm, BigDecimal("400")),
            Triple(BODY_MEASUREMENTS.CHEST_CM, body.chestCm, BigDecimal("400")),
            Triple(BODY_MEASUREMENTS.ARM_CM, body.armCm, BigDecimal("200")),
            Triple(BODY_MEASUREMENTS.THIGH_CM, body.thighCm, BigDecimal("200")),
        )
        if (values.all { it.second == null }) throw badRequest("empty_measurement", "En az bir ölçüm girin")
        for ((_, value, max) in values) {
            if (value != null && (value.signum() <= 0 || value >= max || value.scale() > 2)) {
                throw badRequest("invalid_value", "Ölçüm değerlerinden biri geçerli değil")
            }
        }
        val note = body.note?.trim()?.takeIf { it.isNotEmpty() }
        if (note != null && note.length > 500) throw badRequest("invalid_note", "Not en fazla 500 karakter olabilir")

        val record = dsl.newRecord(BODY_MEASUREMENTS).apply {
            id = UUID.randomUUID()
            userId = studentId
            recordedBy = me.id
            this.measuredOn = measuredOn
            this.note = note
            createdAt = OffsetDateTime.now(clock)
        }
        for ((field, value, _) in values) {
            @Suppress("UNCHECKED_CAST")
            record.set(field as TableField<BodyMeasurementsRecord, BigDecimal?>, value)
        }
        record.store()
        return record.toView(me)
    }

    fun delete(me: User, measurementId: UUID) {
        val record = dsl.selectFrom(BODY_MEASUREMENTS).where(BODY_MEASUREMENTS.ID.eq(measurementId)).fetchOne()
            ?: throw notFound("Ölçüm bulunamadı")
        if (record.userId != me.id && record.recordedBy != me.id) throw notFound("Ölçüm bulunamadı")
        record.delete()
    }

    /** Ölçümleri görülecek öğrencinin kimliği; hoca için bağlantının aktif olması şart. */
    private fun studentFor(me: User, relationshipId: UUID): UUID {
        val rel = relationships.requireParty(me, relationshipId)
        if (rel.studentId == me.id) return me.id
        if (rel.status != RelationshipStatus.ACTIVE) throw conflict("not_active", "Bu bağlantı aktif değil")
        if (rel.trainerId != me.id) throw forbidden()
        return rel.studentId
    }

    private fun BodyMeasurementsRecord.toView(me: User) = MeasurementView(
        id = id,
        measuredOn = measuredOn,
        weightKg = weightKg,
        bodyFatPct = bodyFatPct,
        waistCm = waistCm,
        hipCm = hipCm,
        chestCm = chestCm,
        armCm = armCm,
        thighCm = thighCm,
        note = note,
        recordedByMe = recordedBy == me.id,
        createdAt = createdAt,
    )

    companion object {
        const val MAX_LIST = 200
    }
}
