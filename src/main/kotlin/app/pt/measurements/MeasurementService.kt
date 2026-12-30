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
import app.pt.users.MAX_HEIGHT_CM
import app.pt.users.MIN_HEIGHT_CM
import app.pt.users.User
import org.jooq.DSLContext
import org.jooq.TableField
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Period
import kotlin.math.log10
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

data class MeasurementView(
    val id: UUID,
    val measuredOn: LocalDate,
    val weightKg: BigDecimal?,
    val bodyFatPct: BigDecimal?,
    /** Yağ oranının kaynağı: "device" (elle girilen), "skinfold" (deri kıvrımından hesaplanan); yağ oranı yoksa null. */
    val bodyFatSource: String?,
    val musclePct: BigDecimal?,
    val waistCm: BigDecimal?,
    val hipCm: BigDecimal?,
    val chestCm: BigDecimal?,
    val armCm: BigDecimal?,
    val thighCm: BigDecimal?,
    val heightCm: BigDecimal?,
    val neckCm: BigDecimal?,
    val calfCm: BigDecimal?,
    val bicepsMm: BigDecimal?,
    val tricepsMm: BigDecimal?,
    val subscapularMm: BigDecimal?,
    val suprailiacMm: BigDecimal?,
    val note: String?,
    val recordedByMe: Boolean,
    /** Öğrencinin kendi girdiği (beslenme ya da Ölçümler ekranından kilo). */
    val byStudent: Boolean,
    val createdAt: OffsetDateTime,
)

data class CreateMeasurementRequest(
    val measuredOn: LocalDate? = null,
    val weightKg: BigDecimal? = null,
    val bodyFatPct: BigDecimal? = null,
    val musclePct: BigDecimal? = null,
    val waistCm: BigDecimal? = null,
    val hipCm: BigDecimal? = null,
    val chestCm: BigDecimal? = null,
    val armCm: BigDecimal? = null,
    val thighCm: BigDecimal? = null,
    val heightCm: BigDecimal? = null,
    val neckCm: BigDecimal? = null,
    val calfCm: BigDecimal? = null,
    val bicepsMm: BigDecimal? = null,
    val tricepsMm: BigDecimal? = null,
    val subscapularMm: BigDecimal? = null,
    val suprailiacMm: BigDecimal? = null,
    val note: String? = null,
)

/**
 * Vücut ölçümleri. Ölçüm, bağlantının öğrencisine aittir.
 * Kilonun tek geçmişi burasıdır: öğrencinin kendi girdiği kilo da (`NutritionService.addWeight`) buraya yazılır.
 * Boyun yeri profildir (`users.height_cm`); buradaki boy eski kayıtlar ve 18 yaş altında o günkü boydur.
 * Kimin girebileceği [MeasurementPolicy]de (şimdilik sadece hoca). Öğrenci kendi ölçümlerini her zaman görür; hoca sadece bağlantı aktifken.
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
        if (!MeasurementPolicy.canAdd(isTrainer = studentId != me.id)) throw forbidden("Ölçümü sadece hoca girebilir")
        val consented = dsl.fetchExists(
            dsl.selectFrom(USERS).where(USERS.ID.eq(studentId)).and(USERS.HEALTH_CONSENT_AT.isNotNull),
        )
        if (!consented) {
            throw conflict(
                "health_consent_required",
                if (me.id == studentId) {
                    "Ölçüm kaydetmek için Profil'den sağlık verilerin için açık rıza vermelisin."
                } else {
                    "Öğrenci sağlık verileri için açık rıza vermedi. Öğrencinden Profil'inden onay vermesini iste."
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
            Triple(BODY_MEASUREMENTS.MUSCLE_PCT, body.musclePct, BigDecimal("80")),
            Triple(BODY_MEASUREMENTS.WAIST_CM, body.waistCm, BigDecimal("400")),
            Triple(BODY_MEASUREMENTS.HIP_CM, body.hipCm, BigDecimal("400")),
            Triple(BODY_MEASUREMENTS.CHEST_CM, body.chestCm, BigDecimal("400")),
            Triple(BODY_MEASUREMENTS.ARM_CM, body.armCm, BigDecimal("200")),
            Triple(BODY_MEASUREMENTS.THIGH_CM, body.thighCm, BigDecimal("200")),
            Triple(BODY_MEASUREMENTS.HEIGHT_CM, body.heightCm, BigDecimal("280")),
            Triple(BODY_MEASUREMENTS.NECK_CM, body.neckCm, BigDecimal("100")),
            Triple(BODY_MEASUREMENTS.CALF_CM, body.calfCm, BigDecimal("150")),
            Triple(BODY_MEASUREMENTS.BICEPS_MM, body.bicepsMm, BigDecimal("100")),
            Triple(BODY_MEASUREMENTS.TRICEPS_MM, body.tricepsMm, BigDecimal("100")),
            Triple(BODY_MEASUREMENTS.SUBSCAPULAR_MM, body.subscapularMm, BigDecimal("100")),
            Triple(BODY_MEASUREMENTS.SUPRAILIAC_MM, body.suprailiacMm, BigDecimal("100")),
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
        // Yağ oranı elle girilmediyse 4 bölge deri kıvrımından hesaplanır; kaynağı ayrıca tutulur.
        if (record.bodyFatPct != null) {
            record.bodyFatSource = BODY_FAT_DEVICE
        } else {
            record.bodyFatPct = skinfoldBodyFat(studentId, body, measuredOn)
            if (record.bodyFatPct != null) record.bodyFatSource = BODY_FAT_SKINFOLD
        }
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val student = tx.selectFrom(USERS).where(USERS.ID.eq(studentId)).forUpdate().fetchSingle()
            if (body.heightCm != null) {
                // Boyu hâlâ ölçümle gönderen sürümlerde profil de güncel kalsın; geçmiş tarihli kayıt profildekini değiştirmez.
                val usable = body.heightCm in MIN_HEIGHT_CM..MAX_HEIGHT_CM && student.healthConsentAt != null
                if (usable && (student.heightCm == null || measuredOn == today)) {
                    student.heightCm = body.heightCm.setScale(1, RoundingMode.HALF_UP)
                    student.store()
                }
            } else if (student.birthDate?.isAfter(measuredOn.minusYears(18)) == true && measuredOn.isAfter(today.minusDays(30))) {
                // Büyüme çağında sonraki boy eski ölçümlerin oranlarını değiştirmesin.
                record.heightCm = student.heightCm
            }
            tx.executeInsert(record)
        }
        return record.toView(me)
    }

    /**
     * NASM 4 bölge protokolü: Durnin-Womersley vücut yoğunluğu (cinsiyet ve yaşa göre) + Siri denklemi.
     * Cinsiyet ya da doğum tarihi yoksa, yaş tablonun altındaysa veya dört bölgeden biri eksikse null.
     */
    private fun skinfoldBodyFat(studentId: UUID, body: CreateMeasurementRequest, on: LocalDate): BigDecimal? {
        val folds = listOf(body.bicepsMm, body.tricepsMm, body.subscapularMm, body.suprailiacMm)
        if (folds.any { it == null }) return null
        val user = dsl.selectFrom(USERS).where(USERS.ID.eq(studentId)).fetchSingle()
        val age = user.birthDate?.let { Period.between(it, on).years } ?: return null
        val (table, minAge) = when (user.gender) {
            "male" -> MALE_DENSITY to 17
            "female" -> FEMALE_DENSITY to 16
            else -> return null
        }
        if (age < minAge) return null
        val (c, m) = table[((age / 10) - 1).coerceIn(0, table.lastIndex)]
        val density = c - m * log10(folds.sumOf { it!!.toDouble() })
        val percent = 495 / density - 450
        return BigDecimal.valueOf(percent).setScale(1, RoundingMode.HALF_UP)
            .takeIf { it.signum() > 0 && it < BigDecimal("80") }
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
        bodyFatSource = bodyFatSource,
        musclePct = musclePct,
        waistCm = waistCm,
        hipCm = hipCm,
        chestCm = chestCm,
        armCm = armCm,
        thighCm = thighCm,
        heightCm = heightCm,
        neckCm = neckCm,
        calfCm = calfCm,
        bicepsMm = bicepsMm,
        tricepsMm = tricepsMm,
        subscapularMm = subscapularMm,
        suprailiacMm = suprailiacMm,
        note = note,
        recordedByMe = recordedBy == me.id,
        byStudent = recordedBy == userId,
        createdAt = createdAt,
    )

    companion object {
        const val BODY_FAT_DEVICE = "device"
        const val BODY_FAT_SKINFOLD = "skinfold"
        const val MAX_LIST = 200

        // Yaş grupları: 19 ve altı, 20-29, 30-39, 40-49, 50 ve üstü. (c, m): yoğunluk = c - m * log10(toplam mm).
        private val MALE_DENSITY = listOf(1.1620 to 0.0630, 1.1631 to 0.0632, 1.1422 to 0.0544, 1.1620 to 0.0700, 1.1715 to 0.0779)
        private val FEMALE_DENSITY = listOf(1.1549 to 0.0678, 1.1599 to 0.0717, 1.1423 to 0.0632, 1.1333 to 0.0612, 1.1339 to 0.0645)
    }
}
