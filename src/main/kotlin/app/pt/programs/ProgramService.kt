package app.pt.programs

import app.pt.api.badRequest
import java.util.Locale
import app.pt.api.conflict
import app.pt.api.notFound
import app.pt.db.generated.Tables.EXERCISES
import app.pt.db.generated.Tables.EXERCISE_TAGS
import app.pt.db.generated.Tables.TAGS
import app.pt.db.generated.Tables.PROGRAMS
import app.pt.db.generated.Tables.PROGRAM_ASSIGNMENTS
import app.pt.db.generated.Tables.PROGRAM_DAYS
import app.pt.db.generated.Tables.PROGRAM_DAY_EXERCISES
import app.pt.db.generated.Tables.RELATIONSHIPS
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
    /** Programda ve derste o satırda geçerli tür; kütüphanede egzersizin kendi türü. */
    val measureType: String,
    /** true ise hocanın kendi eklediği egzersiz. */
    val custom: Boolean,
    /** İsteyenin gördüğü etiketler (hazır ve kendisinin taktıkları); sadece kütüphane listesinde dolu. */
    val tagIds: List<UUID> = emptyList(),
    /** Bunlardan hazır gelenler; kaldırılamaz. */
    val fixedTagIds: List<UUID> = emptyList(),
    /** Set girerken ağırlık alanı var mı; tekrar ve sürelide isteğe bağlı ek ağırlık. */
    val takesWeight: Boolean = true,
    /** Egzersizin kendi türü; satırda değiştirilmişse `measureType`'tan farklıdır. */
    val defaultMeasureType: String = measureType,
)

data class CreateExerciseRequest(
    val name: String?,
    val muscleGroup: String? = null,
    val measureType: String?,
    val tagIds: List<UUID>? = null,
)

/** category: movement, region, chain; hocanın kendi etiketinde null. */
data class TagView(val id: UUID, val name: String, val category: String?, val custom: Boolean)

data class CreateTagRequest(val name: String?)

data class ExerciseTagsRequest(val tagIds: List<UUID>?)

data class ProgramExerciseInput(
    val exerciseId: UUID?,
    val sets: Int?,
    val targetReps: Int? = null,
    val targetWeightKg: BigDecimal? = null,
    val targetSeconds: Int? = null,
    val notes: String? = null,
    /** Egzersizin türü yerine bu satırda kullanılacak tür; verilmezse hedeften anlaşılır (bkz. [measureOverride]). */
    val measureType: String? = null,
)

/** `id`: düzenlenen programda mevcut günün kimliği; gönderilirse gün yerinde güncellenir (derslere bağlı antrenman geçmişi sürer). */
data class ProgramDayInput(val name: String?, val exercises: List<ProgramExerciseInput>? = null, val id: UUID? = null)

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

    companion object {
        private const val MAX_TAG_NAME = 30
        private const val MAX_OWN_TAGS = 50

        /** Hesap silinince: hiçbir öğrenciye atanmamış programlar silinir; atanmış olanlar öğrencilerin geçmişi için kalır. */
        fun deleteUnassigned(tx: DSLContext, ownerId: UUID) {
            tx.deleteFrom(PROGRAMS)
                .where(PROGRAMS.TRAINER_ID.eq(ownerId))
                .andNotExists(DSL.selectOne().from(PROGRAM_ASSIGNMENTS).where(PROGRAM_ASSIGNMENTS.PROGRAM_ID.eq(PROGRAMS.ID)))
                // Atama geçmişi tutulmadan önceki atamalar yalnızca burada durur.
                .andNotExists(DSL.selectOne().from(RELATIONSHIPS).where(RELATIONSHIPS.ASSIGNED_PROGRAM_ID.eq(PROGRAMS.ID)))
                .execute()
        }
    }

    fun listExercises(me: User): List<ExerciseView> {
        val links = tagLinks(me)
        return dsl.selectFrom(EXERCISES)
            .where(EXERCISES.OWNER_ID.isNull.or(EXERCISES.OWNER_ID.eq(me.id)))
            .orderBy(EXERCISES.NAME)
            .fetch { it.toView().withTags(links[it.id].orEmpty()) }
    }

    fun listTags(me: User): List<TagView> =
        dsl.selectFrom(TAGS)
            .where(TAGS.OWNER_ID.isNull.or(TAGS.OWNER_ID.eq(me.id)))
            .orderBy(TAGS.OWNER_ID.asc().nullsFirst(), TAGS.POSITION, TAGS.NAME)
            .fetch { TagView(it.id, it.name, it.category, custom = it.ownerId != null) }

    fun createTag(me: User, body: CreateTagRequest): TagView {
        val name = body.name?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_TAG_NAME }
            ?: throw badRequest("invalid_name", "Etiket adı 1 ile $MAX_TAG_NAME karakter arasında olmalı")
        val existing = listTags(me)
        if (existing.any { nameKey(it.name) == nameKey(name) }) throw conflict("tag_exists", "Bu isimde bir etiket zaten var")
        if (existing.count { it.custom } >= MAX_OWN_TAGS) throw badRequest("too_many_tags", "En fazla $MAX_OWN_TAGS etiket ekleyebilirsiniz")
        val id = UUID.randomUUID()
        dsl.insertInto(TAGS).set(TAGS.ID, id).set(TAGS.OWNER_ID, me.id).set(TAGS.NAME, name).execute()
        return TagView(id, name, category = null, custom = true)
    }

    fun deleteTag(me: User, tagId: UUID) {
        val deleted = dsl.deleteFrom(TAGS).where(TAGS.ID.eq(tagId)).and(TAGS.OWNER_ID.eq(me.id)).execute()
        if (deleted == 0) throw notFound("Etiket bulunamadı")
    }

    /** Egzersizde isteyenin göreceği etiketleri belirler. Hazır bağlar değişmez, gerisi sadece isteyene aittir. */
    fun setExerciseTags(me: User, exerciseId: UUID, body: ExerciseTagsRequest): ExerciseView {
        val tagIds = body.tagIds ?: throw badRequest("invalid_body", "tagIds gerekli")
        val exercise = dsl.selectFrom(EXERCISES)
            .where(EXERCISES.ID.eq(exerciseId))
            .and(EXERCISES.OWNER_ID.isNull.or(EXERCISES.OWNER_ID.eq(me.id)))
            .fetchOne() ?: throw notFound("Egzersiz bulunamadı")
        dsl.transaction { cfg -> replaceOwnTags(cfg.dsl(), me, exerciseId, tagIds) }
        return exercise.toView().withTags(tagLinks(me)[exerciseId].orEmpty())
    }

    private fun replaceOwnTags(tx: DSLContext, me: User, exerciseId: UUID, tagIds: List<UUID>) {
        val wanted = tagIds.toSet()
        val visible = tx.fetchCount(TAGS, TAGS.ID.`in`(wanted).and(TAGS.OWNER_ID.isNull.or(TAGS.OWNER_ID.eq(me.id))))
        if (visible != wanted.size) throw badRequest("invalid_tag", "Etiket bulunamadı")
        tx.deleteFrom(EXERCISE_TAGS)
            .where(EXERCISE_TAGS.EXERCISE_ID.eq(exerciseId)).and(EXERCISE_TAGS.OWNER_ID.eq(me.id))
            .execute()
        val fixed = tx.select(EXERCISE_TAGS.TAG_ID).from(EXERCISE_TAGS)
            .where(EXERCISE_TAGS.EXERCISE_ID.eq(exerciseId)).and(EXERCISE_TAGS.OWNER_ID.isNull)
            .fetchSet(EXERCISE_TAGS.TAG_ID)
        for (tagId in wanted - fixed) {
            tx.insertInto(EXERCISE_TAGS)
                .set(EXERCISE_TAGS.EXERCISE_ID, exerciseId)
                .set(EXERCISE_TAGS.TAG_ID, tagId)
                .set(EXERCISE_TAGS.OWNER_ID, me.id)
                .execute()
        }
    }

    /** egzersiz -> (etiket, hazır mı) */
    private fun tagLinks(me: User): Map<UUID, List<Pair<UUID, Boolean>>> =
        dsl.select(EXERCISE_TAGS.EXERCISE_ID, EXERCISE_TAGS.TAG_ID, EXERCISE_TAGS.OWNER_ID)
            .from(EXERCISE_TAGS)
            .where(EXERCISE_TAGS.OWNER_ID.isNull.or(EXERCISE_TAGS.OWNER_ID.eq(me.id)))
            .fetch()
            .groupBy({ it.value1() }, { it.value2() to (it.value3() == null) })

    private fun ExerciseView.withTags(links: List<Pair<UUID, Boolean>>) =
        copy(tagIds = links.map { it.first }, fixedTagIds = links.filter { it.second }.map { it.first })

    fun createExercise(me: User, body: CreateExerciseRequest): ExerciseView {
        val name = body.name?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }
            ?: throw badRequest("invalid_name", "Egzersiz adı 1 ile 200 karakter arasında olmalı")
        val measureType = body.measureType?.takeIf { it in MeasureType.ALL }
            ?: throw badRequest("invalid_measure_type", "Ölçü türü 'weight_reps', 'reps' veya 'time' olmalı")
        val key = nameKey(name)
        if (listExercises(me).any { nameKey(it.name) == key }) {
            throw conflict("exercise_exists", "Bu isimde bir egzersiz zaten var. Listeden seçin.")
        }
        val record = dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            val inserted = tx.insertInto(EXERCISES)
            .set(EXERCISES.ID, UUID.randomUUID())
            .set(EXERCISES.OWNER_ID, me.id)
            .set(EXERCISES.NAME, name)
            .set(EXERCISES.MUSCLE_GROUP, body.muscleGroup?.trim()?.take(100)?.ifEmpty { null })
            .set(EXERCISES.MEASURE_TYPE, measureType)
            .returning()
            .fetchSingle()
            replaceOwnTags(tx, me, inserted.id, body.tagIds.orEmpty())
            inserted
        }
        return record.toView().withTags(tagLinks(me)[record.id].orEmpty())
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
                            exercise = r.into(EXERCISES).toView(e.measureType),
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

    /**
     * Programı baştan yazar. Derslere bağlanmış antrenmanlar kopya olduğu için etkilenmez. Günlerin kimliği korunur
     * (`session_workouts.program_day_id` ve "sıradaki antrenman" buna bağlı): istemci `id` gönderirse o gün güncellenir, hiçbir gün
     * `id` göndermezse (eski istemci) günler sıraya göre eşleşir; eşleşmeyen yeni gün olur, kalmayan gün silinir.
     */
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
            val existing = tx.select(PROGRAM_DAYS.ID).from(PROGRAM_DAYS)
                .where(PROGRAM_DAYS.PROGRAM_ID.eq(id)).orderBy(PROGRAM_DAYS.POSITION).fetch(PROGRAM_DAYS.ID)
            val byPosition = validated.days.none { it.id != null }
            val reuse = mutableSetOf<UUID>()
            val ids = validated.days.mapIndexed { i, day ->
                val candidate = if (byPosition) existing.getOrNull(i) else day.id?.takeIf { it in existing }
                // Aynı kimlik iki güne verilmişse ikincisi yeni gün olur.
                candidate?.takeIf { reuse.add(it) }
            }
            val removed = existing.filterNot { it in reuse }
            if (removed.isNotEmpty()) tx.deleteFrom(PROGRAM_DAYS).where(PROGRAM_DAYS.ID.`in`(removed)).execute()
            insertDays(tx, id, validated.days, ids)
        }
        return get(me, id)
    }

    fun archive(me: User, id: UUID) {
        get(me, id)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            ProgramHistory.closeProgram(tx, id, OffsetDateTime.now())
            tx.update(PROGRAMS)
                .set(PROGRAMS.ARCHIVED, true)
                .set(PROGRAMS.UPDATED_AT, OffsetDateTime.now())
                .where(PROGRAMS.ID.eq(id))
                .execute()
        }
    }

    private data class ValidProgram(val name: String, val notes: String?, val days: List<ValidDay>)
    private data class ValidDay(val name: String, val exercises: List<ProgramExerciseInput>, val id: UUID? = null)

    private fun validate(me: User, body: ProgramInput): ValidProgram {
        val name = body.name?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }
            ?: throw badRequest("invalid_name", "Program adı 1 ile 200 karakter arasında olmalı")
        val notes = body.notes?.trim()?.ifEmpty { null }
        if (notes != null && notes.length > 2000) throw badRequest("invalid_notes", "Not en fazla 2000 karakter olabilir")
        val days = body.days.orEmpty()
        if (days.isEmpty() || days.size > 14) throw badRequest("invalid_days", "Programda 1 ile 14 arasında gün olmalı")

        val allowed = dsl.select(EXERCISES.ID, EXERCISES.MEASURE_TYPE).from(EXERCISES)
            .where(EXERCISES.ID.`in`(days.flatMap { d -> d.exercises.orEmpty().mapNotNull { it.exerciseId } }))
            .and(EXERCISES.OWNER_ID.isNull.or(EXERCISES.OWNER_ID.eq(me.id)))
            .fetch().associate { it.get(EXERCISES.ID) to it.get(EXERCISES.MEASURE_TYPE) }

        return ValidProgram(
            name = name,
            notes = notes,
            days = days.mapIndexed { i, d ->
                val dayName = d.name?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }
                    ?: throw badRequest("invalid_day_name", "${i + 1}. günün adı boş olamaz")
                val inputs = d.exercises.orEmpty()
                if (inputs.size > 40) throw badRequest("too_many_exercises", "Bir günde en fazla 40 egzersiz olabilir")
                val exercises = inputs.map { e ->
                    val exerciseId = e.exerciseId ?: throw badRequest("invalid_exercise", "Egzersiz seçilmeli")
                    val own = allowed[exerciseId] ?: throw badRequest("invalid_exercise", "Egzersiz bulunamadı")
                    validateTargets(e.sets, e.targetReps, e.targetWeightKg, e.targetSeconds)
                    if ((e.notes?.length ?: 0) > 500) throw badRequest("invalid_notes", "Egzersiz notu en fazla 500 karakter olabilir")
                    e.copy(measureType = measureOverride(own, e.measureType, e.targetReps, e.targetSeconds))
                }
                ValidDay(dayName, exercises, d.id)
            },
        )
    }

    /** `reuse[i]` doluysa i. gün o kimlikle yerinde güncellenir (egzersizleri baştan yazılır), değilse yeni gün eklenir. */
    private fun insertDays(tx: DSLContext, programId: UUID, days: List<ValidDay>, reuse: List<UUID?> = emptyList()) {
        days.forEachIndexed { dayIndex, day ->
            val existingId = reuse.getOrNull(dayIndex)
            val dayId = existingId ?: UUID.randomUUID()
            if (existingId != null) {
                tx.update(PROGRAM_DAYS)
                    .set(PROGRAM_DAYS.NAME, day.name)
                    .set(PROGRAM_DAYS.POSITION, dayIndex + 1)
                    .where(PROGRAM_DAYS.ID.eq(existingId))
                    .execute()
                tx.deleteFrom(PROGRAM_DAY_EXERCISES).where(PROGRAM_DAY_EXERCISES.PROGRAM_DAY_ID.eq(existingId)).execute()
            } else {
                tx.insertInto(PROGRAM_DAYS)
                    .set(PROGRAM_DAYS.ID, dayId)
                    .set(PROGRAM_DAYS.PROGRAM_ID, programId)
                    .set(PROGRAM_DAYS.NAME, day.name)
                    .set(PROGRAM_DAYS.POSITION, dayIndex + 1)
                    .execute()
            }
            day.exercises.forEachIndexed { i, e ->
                tx.insertInto(PROGRAM_DAY_EXERCISES)
                    .set(PROGRAM_DAY_EXERCISES.ID, UUID.randomUUID())
                    .set(PROGRAM_DAY_EXERCISES.PROGRAM_DAY_ID, dayId)
                    .set(PROGRAM_DAY_EXERCISES.EXERCISE_ID, e.exerciseId)
                    .set(PROGRAM_DAY_EXERCISES.POSITION, i + 1)
                    .set(PROGRAM_DAY_EXERCISES.MEASURE_TYPE, e.measureType)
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

/** `override`: programdaki ya da dersteki satırda seçilen tür; ağırlık alanı egzersizin kendi türüne göre kalır. */
fun ExercisesRecord.toView(override: String? = null) = ExerciseView(
    id, name, muscleGroup, override ?: measureType, custom = ownerId != null,
    takesWeight = measureType == MeasureType.WEIGHT_REPS || takesWeight,
    defaultMeasureType = measureType,
)

/**
 * Satıra yazılacak tür; egzersizin kendi türüyse null. Türü göndermeyen eski uygulama, değiştirilmiş satırı kaydederken
 * yalnızca hedefi gönderir: süre hedefi süre, tekrar hedefi tekrar demektir.
 */
fun measureOverride(own: String, requested: String?, reps: Int?, seconds: Int?): String? {
    if (requested != null && requested !in MeasureType.ALL) {
        throw badRequest("invalid_measure_type", "Ölçü türü 'weight_reps', 'reps' veya 'time' olmalı")
    }
    val type = requested ?: when {
        own != MeasureType.TIME && seconds != null && reps == null -> MeasureType.TIME
        own == MeasureType.TIME && reps != null && seconds == null -> MeasureType.REPS
        else -> own
    }
    return type.takeIf { it != own }
}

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
