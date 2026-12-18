package app.pt.programs

import app.pt.api.badRequest
import java.util.Locale
import app.pt.api.conflict
import app.pt.api.notFound
import app.pt.db.generated.Tables.EXERCISES
import app.pt.db.generated.Tables.PROGRAMS
import app.pt.db.generated.Tables.PROGRAM_DAYS
import app.pt.db.generated.Tables.PROGRAM_DAY_EXERCISES
import app.pt.db.generated.tables.records.ExercisesRecord
import app.pt.users.User
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

object MeasureType {
    const val WEIGHT_REPS = "weight_reps"
    const val REPS = "reps"
    const val TIME = "time"
    val ALL = setOf(WEIGHT_REPS, REPS, TIME)
}

data class ExerciseView(
    val id: UUID,
    val name: String,
    val muscleGroup: String?,
    val measureType: String,
    /** true ise hocanın kendi eklediği egzersiz. */
    val custom: Boolean,
)

data class CreateExerciseRequest(val name: String?, val muscleGroup: String? = null, val measureType: String?)

data class ProgramExerciseInput(
    val exerciseId: UUID?,
    val sets: Int?,
    val targetReps: Int? = null,
    val targetWeightKg: BigDecimal? = null,
    val targetSeconds: Int? = null,
    val notes: String? = null,
)

data class ProgramDayInput(val name: String?, val exercises: List<ProgramExerciseInput>? = null)

data class ProgramInput(val name: String?, val notes: String? = null, val days: List<ProgramDayInput>? = null)

data class ProgramExerciseView(
    val id: UUID,
    val exercise: ExerciseView,
    val position: Int,
    val sets: Int,
    val targetReps: Int?,
    val targetWeightKg: BigDecimal?,
    val targetSeconds: Int?,
    val notes: String?,
)

data class ProgramDayView(val id: UUID, val name: String, val position: Int, val exercises: List<ProgramExerciseView>)

data class ProgramView(
    val id: UUID,
    val name: String,
    val notes: String?,
    val days: List<ProgramDayView>,
    val updatedAt: OffsetDateTime,
)

data class ProgramSummary(val id: UUID, val name: String, val days: List<ProgramDaySummary>, val updatedAt: OffsetDateTime)

data class ProgramDaySummary(val id: UUID, val name: String, val exerciseCount: Int)

/** Hocanın program şablonları ve egzersiz kütüphanesi. */
class ProgramService(private val dsl: DSLContext) {

    fun listExercises(me: User): List<ExerciseView> =
        dsl.selectFrom(EXERCISES)
            .where(EXERCISES.OWNER_ID.isNull.or(EXERCISES.OWNER_ID.eq(me.id)))
            .orderBy(EXERCISES.MUSCLE_GROUP.nullsLast(), EXERCISES.NAME)
            .fetch { it.toView() }

    fun createExercise(me: User, body: CreateExerciseRequest): ExerciseView {
        val name = body.name?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }
            ?: throw badRequest("invalid_name", "Egzersiz adı 1 ile 200 karakter arasında olmalı")
        val measureType = body.measureType?.takeIf { it in MeasureType.ALL }
            ?: throw badRequest("invalid_measure_type", "Ölçü türü 'weight_reps', 'reps' veya 'time' olmalı")
        val key = nameKey(name)
        if (listExercises(me).any { nameKey(it.name) == key }) {
            throw conflict("exercise_exists", "Bu isimde bir egzersiz zaten var. Listeden seçin.")
        }
        val record = dsl.insertInto(EXERCISES)
            .set(EXERCISES.ID, UUID.randomUUID())
            .set(EXERCISES.OWNER_ID, me.id)
            .set(EXERCISES.NAME, name)
            .set(EXERCISES.MUSCLE_GROUP, body.muscleGroup?.trim()?.take(100)?.ifEmpty { null })
            .set(EXERCISES.MEASURE_TYPE, measureType)
            .returning()
            .fetchSingle()
        return record.toView()
    }

    /** İsim karşılaştırması: büyük/küçük harf, fazla boşluk ve Türkçe I/İ/ı farkı sayılmaz. */
    private fun nameKey(name: String): String =
        name.trim().replace(Regex("\\s+"), " ").replace('İ', 'i').replace('I', 'i').replace('ı', 'i').lowercase(Locale.ROOT)

    fun list(me: User): List<ProgramSummary> {
        val programs = dsl.selectFrom(PROGRAMS)
            .where(PROGRAMS.TRAINER_ID.eq(me.id)).and(PROGRAMS.ARCHIVED.isFalse)
            .orderBy(PROGRAMS.UPDATED_AT.desc())
            .fetch()
        if (programs.isEmpty()) return emptyList()
        val count = DSL.count(PROGRAM_DAY_EXERCISES.ID)
        val days = dsl.select(PROGRAM_DAYS.ID, PROGRAM_DAYS.PROGRAM_ID, PROGRAM_DAYS.NAME, count)
            .from(PROGRAM_DAYS)
            .leftJoin(PROGRAM_DAY_EXERCISES).on(PROGRAM_DAY_EXERCISES.PROGRAM_DAY_ID.eq(PROGRAM_DAYS.ID))
            .where(PROGRAM_DAYS.PROGRAM_ID.`in`(programs.map { it.id }))
            .groupBy(PROGRAM_DAYS.ID, PROGRAM_DAYS.PROGRAM_ID, PROGRAM_DAYS.NAME, PROGRAM_DAYS.POSITION)
            .orderBy(PROGRAM_DAYS.POSITION)
            .fetch()
            .groupBy { it.get(PROGRAM_DAYS.PROGRAM_ID) }
        return programs.map { p ->
            ProgramSummary(
                id = p.id,
                name = p.name,
                days = days[p.id].orEmpty().map { ProgramDaySummary(it.get(PROGRAM_DAYS.ID), it.get(PROGRAM_DAYS.NAME), it.get(count)) },
                updatedAt = p.updatedAt,
            )
        }
    }

    fun get(me: User, id: UUID): ProgramView {
        val owned = dsl.fetchExists(
            dsl.selectFrom(PROGRAMS).where(PROGRAMS.ID.eq(id)).and(PROGRAMS.TRAINER_ID.eq(me.id)).and(PROGRAMS.ARCHIVED.isFalse),
        )
        if (!owned) throw notFound("Program bulunamadı")
        return load(id)
    }

    /** Programın tamamı, sahiplik kontrolü olmadan. Yetkiyi çağıran kontrol eder (ör. paylaşılan atanmış program). */
    fun load(id: UUID): ProgramView {
        val program = dsl.selectFrom(PROGRAMS)
            .where(PROGRAMS.ID.eq(id)).and(PROGRAMS.ARCHIVED.isFalse)
            .fetchOne() ?: throw notFound("Program bulunamadı")
        val days = dsl.selectFrom(PROGRAM_DAYS)
            .where(PROGRAM_DAYS.PROGRAM_ID.eq(id))
            .orderBy(PROGRAM_DAYS.POSITION)
            .fetch()
        val exercises = dsl.select(PROGRAM_DAY_EXERCISES.asterisk(), EXERCISES.asterisk())
            .from(PROGRAM_DAY_EXERCISES)
            .join(EXERCISES).on(EXERCISES.ID.eq(PROGRAM_DAY_EXERCISES.EXERCISE_ID))
            .where(PROGRAM_DAY_EXERCISES.PROGRAM_DAY_ID.`in`(days.map { it.id }))
            .orderBy(PROGRAM_DAY_EXERCISES.POSITION)
            .fetch()
            .groupBy { it.get(PROGRAM_DAY_EXERCISES.PROGRAM_DAY_ID) }
        return ProgramView(
            id = program.id,
            name = program.name,
            notes = program.notes,
            updatedAt = program.updatedAt,
            days = days.map { d ->
                ProgramDayView(
                    id = d.id,
                    name = d.name,
                    position = d.position,
                    exercises = exercises[d.id].orEmpty().map { r ->
                        val e = r.into(PROGRAM_DAY_EXERCISES)
                        ProgramExerciseView(
                            id = e.id,
                            exercise = r.into(EXERCISES).toView(),
                            position = e.position,
                            sets = e.setsCount,
                            targetReps = e.targetReps,
                            targetWeightKg = e.targetWeightKg,
                            targetSeconds = e.targetSeconds,
                            notes = e.notes,
                        )
                    },
                )
            },
        )
    }

    fun create(me: User, body: ProgramInput): ProgramView {
        val validated = validate(me, body)
        val id = UUID.randomUUID()
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            tx.insertInto(PROGRAMS)
                .set(PROGRAMS.ID, id)
                .set(PROGRAMS.TRAINER_ID, me.id)
                .set(PROGRAMS.NAME, validated.name)
                .set(PROGRAMS.NOTES, validated.notes)
                .execute()
            insertDays(tx, id, validated.days)
        }
        return get(me, id)
    }

    /** Programı baştan yazar. Derslere bağlanmış antrenmanlar kopya olduğu için etkilenmez. */
    fun update(me: User, id: UUID, body: ProgramInput): ProgramView {
        get(me, id)
        val validated = validate(me, body)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            tx.update(PROGRAMS)
                .set(PROGRAMS.NAME, validated.name)
                .set(PROGRAMS.NOTES, validated.notes)
                .set(PROGRAMS.UPDATED_AT, OffsetDateTime.now())
                .where(PROGRAMS.ID.eq(id))
                .execute()
            tx.deleteFrom(PROGRAM_DAYS).where(PROGRAM_DAYS.PROGRAM_ID.eq(id)).execute()
            insertDays(tx, id, validated.days)
        }
        return get(me, id)
    }

    fun archive(me: User, id: UUID) {
        get(me, id)
        dsl.update(PROGRAMS)
            .set(PROGRAMS.ARCHIVED, true)
            .set(PROGRAMS.UPDATED_AT, OffsetDateTime.now())
            .where(PROGRAMS.ID.eq(id))
            .execute()
    }

    private data class ValidProgram(val name: String, val notes: String?, val days: List<ValidDay>)
    private data class ValidDay(val name: String, val exercises: List<ProgramExerciseInput>)

    private fun validate(me: User, body: ProgramInput): ValidProgram {
        val name = body.name?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }
            ?: throw badRequest("invalid_name", "Program adı 1 ile 200 karakter arasında olmalı")
        val notes = body.notes?.trim()?.ifEmpty { null }
        if (notes != null && notes.length > 2000) throw badRequest("invalid_notes", "Not en fazla 2000 karakter olabilir")
        val days = body.days.orEmpty()
        if (days.isEmpty() || days.size > 14) throw badRequest("invalid_days", "Programda 1 ile 14 arasında gün olmalı")

        val allowed = dsl.select(EXERCISES.ID).from(EXERCISES)
            .where(EXERCISES.ID.`in`(days.flatMap { d -> d.exercises.orEmpty().mapNotNull { it.exerciseId } }))
            .and(EXERCISES.OWNER_ID.isNull.or(EXERCISES.OWNER_ID.eq(me.id)))
            .fetchSet(EXERCISES.ID)

        return ValidProgram(
            name = name,
            notes = notes,
            days = days.mapIndexed { i, d ->
                val dayName = d.name?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }
                    ?: throw badRequest("invalid_day_name", "${i + 1}. günün adı boş olamaz")
                val exercises = d.exercises.orEmpty()
                if (exercises.size > 40) throw badRequest("too_many_exercises", "Bir günde en fazla 40 egzersiz olabilir")
                exercises.forEach { e ->
                    val exerciseId = e.exerciseId ?: throw badRequest("invalid_exercise", "Egzersiz seçilmeli")
                    if (exerciseId !in allowed) throw badRequest("invalid_exercise", "Egzersiz bulunamadı")
                    validateTargets(e.sets, e.targetReps, e.targetWeightKg, e.targetSeconds)
                    if ((e.notes?.length ?: 0) > 500) throw badRequest("invalid_notes", "Egzersiz notu en fazla 500 karakter olabilir")
                }
                ValidDay(dayName, exercises)
            },
        )
    }

    private fun insertDays(tx: DSLContext, programId: UUID, days: List<ValidDay>) {
        days.forEachIndexed { dayIndex, day ->
            val dayId = UUID.randomUUID()
            tx.insertInto(PROGRAM_DAYS)
                .set(PROGRAM_DAYS.ID, dayId)
                .set(PROGRAM_DAYS.PROGRAM_ID, programId)
                .set(PROGRAM_DAYS.NAME, day.name)
                .set(PROGRAM_DAYS.POSITION, dayIndex + 1)
                .execute()
            day.exercises.forEachIndexed { i, e ->
                tx.insertInto(PROGRAM_DAY_EXERCISES)
                    .set(PROGRAM_DAY_EXERCISES.ID, UUID.randomUUID())
                    .set(PROGRAM_DAY_EXERCISES.PROGRAM_DAY_ID, dayId)
                    .set(PROGRAM_DAY_EXERCISES.EXERCISE_ID, e.exerciseId)
                    .set(PROGRAM_DAY_EXERCISES.POSITION, i + 1)
                    .set(PROGRAM_DAY_EXERCISES.SETS_COUNT, e.sets)
                    .set(PROGRAM_DAY_EXERCISES.TARGET_REPS, e.targetReps)
                    .set(PROGRAM_DAY_EXERCISES.TARGET_WEIGHT_KG, e.targetWeightKg)
                    .set(PROGRAM_DAY_EXERCISES.TARGET_SECONDS, e.targetSeconds)
                    .set(PROGRAM_DAY_EXERCISES.NOTES, e.notes?.trim()?.ifEmpty { null })
                    .execute()
            }
        }
    }
}

fun ExercisesRecord.toView() = ExerciseView(id, name, muscleGroup, measureType, custom = ownerId != null)

/** Hedef ve girilen değerler için ortak sınırlar. */
fun validateTargets(sets: Int?, reps: Int?, weightKg: BigDecimal?, seconds: Int?) {
    if (sets == null || sets !in 1..20) throw badRequest("invalid_sets", "Set sayısı 1 ile 20 arasında olmalı")
    validateValues(reps, weightKg, seconds)
}

fun validateValues(reps: Int?, weightKg: BigDecimal?, seconds: Int?) {
    if (reps != null && reps !in 1..1000) throw badRequest("invalid_reps", "Tekrar sayısı 1 ile 1000 arasında olmalı")
    if (weightKg != null && (weightKg < BigDecimal.ZERO || weightKg > BigDecimal(1000) || weightKg.scale() > 2)) {
        throw badRequest("invalid_weight", "Ağırlık 0 ile 1000 kg arasında olmalı (en fazla 2 ondalık)")
    }
    if (seconds != null && seconds !in 1..36000) throw badRequest("invalid_seconds", "Süre 1 ile 36000 saniye arasında olmalı")
}
