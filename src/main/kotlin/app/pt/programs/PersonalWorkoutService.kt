package app.pt.programs

import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.db.generated.Tables.EXERCISES
import app.pt.db.generated.Tables.PERSONAL_WORKOUTS
import app.pt.db.generated.Tables.PERSONAL_WORKOUT_EXERCISES
import app.pt.db.generated.Tables.PERSONAL_WORKOUT_SETS
import app.pt.db.generated.Tables.PROGRAMS
import app.pt.db.generated.Tables.PROGRAM_DAYS
import app.pt.db.generated.Tables.PROGRAM_DAY_EXERCISES
import app.pt.db.generated.tables.records.PersonalWorkoutsRecord
import app.pt.relationships.RelationshipService
import app.pt.relationships.RelationshipStatus
import app.pt.sessions.SessionRules
import app.pt.users.User
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** Ya kendi programından bir gün (`programDayId`) ya da egzersizler; ad verilmezse günün ya da ilk egzersizin adı. */
data class PersonalWorkoutRequest(
    val startsAt: OffsetDateTime? = null,
    val programDayId: UUID? = null,
    val exercises: List<ProgramExerciseInput>? = null,
    val name: String? = null,
    /** Verilmezse 1 saat. */
    val durationMinutes: Int? = null,
)

/** `durationMinutes` verilmezse süre değişmez. */
data class PersonalWorkoutMove(val startsAt: OffsetDateTime? = null, val durationMinutes: Int? = null)

data class PersonalWorkoutDone(val done: Boolean? = null)

data class PersonalWorkoutView(
    val id: UUID,
    val name: String,
    val startsAt: OffsetDateTime,
    val endsAt: OffsetDateTime,
    val durationMinutes: Int,
    val doneAt: OffsetDateTime?,
    /** Set girilebilir ve "Yaptım" denebilir: sahibi, antrenmanın gününden itibaren. */
    val canLog: Boolean,
    /** Programdan eklendiyse günü; gün sonradan silinirse null. */
    val programDayId: UUID?,
    val exercises: List<WorkoutExerciseView>,
)

/** Hocanın gördüğü: öğrenci göstermiyorsa liste boştur. */
data class StudentPersonalWorkouts(val shared: Boolean, val workouts: List<PersonalWorkoutView>)

/** Kişinin kendi antrenmanları. Derslere, haklara, gelme oranına ve salon raporlarına girmez. */
class PersonalWorkoutService(
    private val dsl: DSLContext,
    private val relationships: RelationshipService,
    private val clock: Clock,
) {
    fun list(me: User, from: OffsetDateTime?, to: OffsetDateTime?): List<PersonalWorkoutView> {
        if (from == null || to == null || !from.isBefore(to) || Duration.between(from, to).toDays() > MAX_RANGE_DAYS) {
            throw badRequest("invalid_range", "from ve to gerekli, aralık en fazla $MAX_RANGE_DAYS gün olabilir")
        }
        return views(between(me.id, from, to), owner = true)
    }

    fun get(me: User, id: UUID): PersonalWorkoutView = views(listOf(own(dsl, me, id)), owner = true).single()

    fun create(me: User, body: PersonalWorkoutRequest): PersonalWorkoutView {
        val startsAt = validStart(body.startsAt)
        val duration = validDuration(body.durationMinutes ?: DEFAULT_DURATION)
        val dayId = body.programDayId
        val inputs = body.exercises.orEmpty()
        if ((dayId == null) == inputs.isEmpty()) throw badRequest("invalid_body", "Programından bir gün ya da en az bir egzersiz seç")
        if (inputs.size > MAX_EXERCISES) throw badRequest("too_many_exercises", "Bir antrenmanda en fazla $MAX_EXERCISES egzersiz olabilir")
        val library = dsl.selectFrom(EXERCISES)
            .where(EXERCISES.ID.`in`(inputs.mapNotNull { it.exerciseId }))
            .and(EXERCISES.OWNER_ID.isNull.or(EXERCISES.OWNER_ID.eq(me.id)))
            .fetch().associateBy { it.id }
        val exercises = inputs.map { e ->
            val exercise = library[e.exerciseId] ?: throw badRequest("invalid_exercise", "Egzersiz bulunamadı")
            validateTargets(e.sets, e.targetReps, e.targetWeightKg, e.targetSeconds)
            if ((e.notes?.length ?: 0) > 500) throw badRequest("invalid_notes", "Egzersiz notu en fazla 500 karakter olabilir")
            e.copy(measureType = measureOverride(exercise.measureType, e.measureType, e.targetReps, e.targetSeconds))
        }
        val name = body.name?.trim()?.ifEmpty { null }
            ?: if (dayId != null) ownDayName(me, dayId) else library.getValue(exercises.first().exerciseId!!).name
        if (name.length > 200) throw badRequest("invalid_name", "Antrenman adı en fazla 200 karakter olabilir")
        if (dayId != null) {
            ownDayName(me, dayId)
            if (!dsl.fetchExists(dsl.selectFrom(PROGRAM_DAY_EXERCISES).where(PROGRAM_DAY_EXERCISES.PROGRAM_DAY_ID.eq(dayId)))) {
                throw badRequest("empty_day", "Bu günde egzersiz yok. Önce programına egzersiz ekle.")
            }
        }

        val id = UUID.randomUUID()
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            tx.insertInto(PERSONAL_WORKOUTS)
                .set(PERSONAL_WORKOUTS.ID, id)
                .set(PERSONAL_WORKOUTS.USER_ID, me.id)
                .set(PERSONAL_WORKOUTS.NAME, name)
                .set(PERSONAL_WORKOUTS.STARTS_AT, startsAt)
                .set(PERSONAL_WORKOUTS.DURATION_MINUTES, duration)
                .set(PERSONAL_WORKOUTS.PROGRAM_DAY_ID, dayId)
                .execute()
            val rows = if (dayId == null) exercises else tx.selectFrom(PROGRAM_DAY_EXERCISES)
                .where(PROGRAM_DAY_EXERCISES.PROGRAM_DAY_ID.eq(dayId))
                .orderBy(PROGRAM_DAY_EXERCISES.POSITION)
                .fetch { ProgramExerciseInput(it.exerciseId, it.setsCount, it.targetReps, it.targetWeightKg, it.targetSeconds, it.notes, it.measureType) }
            rows.forEachIndexed { i, e ->
                tx.insertInto(PERSONAL_WORKOUT_EXERCISES)
                    .set(PERSONAL_WORKOUT_EXERCISES.ID, UUID.randomUUID())
                    .set(PERSONAL_WORKOUT_EXERCISES.WORKOUT_ID, id)
                    .set(PERSONAL_WORKOUT_EXERCISES.EXERCISE_ID, e.exerciseId)
                    .set(PERSONAL_WORKOUT_EXERCISES.POSITION, i + 1)
                    .set(PERSONAL_WORKOUT_EXERCISES.MEASURE_TYPE, e.measureType)
                    .set(PERSONAL_WORKOUT_EXERCISES.SETS_COUNT, e.sets)
                    .set(PERSONAL_WORKOUT_EXERCISES.TARGET_REPS, e.targetReps)
                    .set(PERSONAL_WORKOUT_EXERCISES.TARGET_WEIGHT_KG, e.targetWeightKg)
                    .set(PERSONAL_WORKOUT_EXERCISES.TARGET_SECONDS, e.targetSeconds)
                    .set(PERSONAL_WORKOUT_EXERCISES.NOTES, e.notes?.trim()?.ifEmpty { null })
                    .execute()
            }
        }
        return get(me, id)
    }

    /** Gün, saat ve süreyi değiştirir. Yapılmış ya da seti girilmiş antrenman ileri bir güne taşınamaz. */
    fun move(me: User, id: UUID, body: PersonalWorkoutMove): PersonalWorkoutView {
        val workout = own(dsl, me, id)
        val startsAt = validStart(body.startsAt)
        if (!dayReached(startsAt) && (workout.doneAt != null || hasSets(dsl, id))) {
            throw conflict("already_done", "Yapılmış antrenman ileri bir güne taşınamaz")
        }
        workout.startsAt = startsAt
        body.durationMinutes?.let { workout.durationMinutes = validDuration(it) }
        workout.store()
        return get(me, id)
    }

    fun delete(me: User, id: UUID) {
        own(dsl, me, id).delete()
    }

    /**
     * "Yaptım". Hiç set girilmemişse hedefler yapılmış sayılıp set olarak yazılır (30 dk koşu hedefi, 30 dk koşu);
     * set girilmişse yalnızca girilenler kalır. Geri alınca setler silinmez.
     */
    fun setDone(me: User, id: UUID, body: PersonalWorkoutDone): PersonalWorkoutView {
        val done = body.done ?: throw badRequest("invalid_body", "done true ya da false olmalı")
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val workout = own(tx, me, id, lock = true)
            if (!done) {
                workout.doneAt = null
            } else if (workout.doneAt == null) {
                requireDayReached(workout)
                if (!hasSets(tx, id)) logTargets(tx, id)
                workout.doneAt = now()
            }
            workout.store()
        }
        return get(me, id)
    }

    fun logSet(me: User, id: UUID, exerciseId: UUID, setIndex: Int, body: LogSetRequest): PersonalWorkoutView {
        requireDayReached(own(dsl, me, id))
        if (setIndex !in 1..30) throw badRequest("invalid_set_index", "Set numarası 1 ile 30 arasında olmalı")
        validateValues(body.reps, body.weightKg, body.seconds)
        if (measureTypeOf(id, exerciseId) == MeasureType.TIME) {
            if (body.seconds == null) throw badRequest("seconds_required", "Süreyi gir")
        } else if (body.reps == null) {
            throw badRequest("reps_required", "Tekrar sayısını gir")
        }
        dsl.insertInto(PERSONAL_WORKOUT_SETS)
            .set(PERSONAL_WORKOUT_SETS.WORKOUT_EXERCISE_ID, exerciseId)
            .set(PERSONAL_WORKOUT_SETS.SET_INDEX, setIndex)
            .set(PERSONAL_WORKOUT_SETS.WEIGHT_KG, body.weightKg)
            .set(PERSONAL_WORKOUT_SETS.REPS, body.reps)
            .set(PERSONAL_WORKOUT_SETS.SECONDS, body.seconds)
            .set(PERSONAL_WORKOUT_SETS.LOGGED_AT, now())
            .onConflict(PERSONAL_WORKOUT_SETS.WORKOUT_EXERCISE_ID, PERSONAL_WORKOUT_SETS.SET_INDEX)
            .doUpdate()
            .set(PERSONAL_WORKOUT_SETS.WEIGHT_KG, body.weightKg)
            .set(PERSONAL_WORKOUT_SETS.REPS, body.reps)
            .set(PERSONAL_WORKOUT_SETS.SECONDS, body.seconds)
            .set(PERSONAL_WORKOUT_SETS.LOGGED_AT, now())
            .execute()
        return get(me, id)
    }

    fun deleteSet(me: User, id: UUID, exerciseId: UUID, setIndex: Int): PersonalWorkoutView {
        own(dsl, me, id)
        measureTypeOf(id, exerciseId)
        dsl.deleteFrom(PERSONAL_WORKOUT_SETS)
            .where(PERSONAL_WORKOUT_SETS.WORKOUT_EXERCISE_ID.eq(exerciseId)).and(PERSONAL_WORKOUT_SETS.SET_INDEX.eq(setIndex))
            .execute()
        return get(me, id)
    }

    /** Hocaya: öğrencinin son 30 ve gelecek 14 günü, yalnızca öğrenci bu hocaya gösteriyorsa ve çalışma sürüyorsa. */
    fun forTrainer(me: User, relationshipId: UUID): StudentPersonalWorkouts {
        val rel = relationships.requireParty(me, relationshipId)
        if (rel.trainerId != me.id || rel.status != RelationshipStatus.ACTIVE) throw forbidden()
        if (!rel.personalShared) return StudentPersonalWorkouts(false, emptyList())
        val rows = between(rel.studentId, now().minusDays(30), now().plusDays(14))
        return StudentPersonalWorkouts(true, views(rows, owner = false).reversed())
    }

    // ---- iç işler ----

    private fun now(): OffsetDateTime = OffsetDateTime.ofInstant(clock.instant(), SessionRules.ZONE)

    private fun between(userId: UUID, from: OffsetDateTime, to: OffsetDateTime): List<PersonalWorkoutsRecord> =
        dsl.selectFrom(PERSONAL_WORKOUTS)
            .where(PERSONAL_WORKOUTS.USER_ID.eq(userId))
            .and(PERSONAL_WORKOUTS.STARTS_AT.ge(from)).and(PERSONAL_WORKOUTS.STARTS_AT.lt(to))
            .orderBy(PERSONAL_WORKOUTS.STARTS_AT, PERSONAL_WORKOUTS.ID)
            .fetch()

    private fun own(tx: DSLContext, me: User, id: UUID, lock: Boolean = false): PersonalWorkoutsRecord {
        val query = tx.selectFrom(PERSONAL_WORKOUTS).where(PERSONAL_WORKOUTS.ID.eq(id)).and(PERSONAL_WORKOUTS.USER_ID.eq(me.id))
        return (if (lock) query.forUpdate().fetchOne() else query.fetchOne()) ?: throw notFound("Antrenman bulunamadı")
    }

    private fun ownDayName(me: User, dayId: UUID): String =
        dsl.select(PROGRAM_DAYS.NAME).from(PROGRAM_DAYS)
            .join(PROGRAMS).on(PROGRAMS.ID.eq(PROGRAM_DAYS.PROGRAM_ID))
            .where(PROGRAM_DAYS.ID.eq(dayId)).and(PROGRAMS.TRAINER_ID.eq(me.id)).and(PROGRAMS.ARCHIVED.isFalse)
            .fetchOne(PROGRAM_DAYS.NAME) ?: throw notFound("Program günü bulunamadı")

    private fun validStart(startsAt: OffsetDateTime?): OffsetDateTime {
        val start = startsAt ?: throw badRequest("invalid_time", "Gün ve saat seç")
        if (start.isBefore(now().minusDays(MAX_PAST_DAYS + 1)) || start.isAfter(now().plusDays(MAX_FUTURE_DAYS))) {
            throw badRequest("invalid_time", "Antrenman en fazla $MAX_PAST_DAYS gün geriye, $MAX_FUTURE_DAYS gün ileriye eklenebilir")
        }
        return start
    }

    private fun validDuration(minutes: Int): Int {
        if (minutes !in 5..600) throw badRequest("invalid_duration", "Süre 5 dakika ile 10 saat arasında olmalı")
        return minutes
    }

    private fun dayReached(startsAt: OffsetDateTime): Boolean =
        !startsAt.atZoneSameInstant(SessionRules.ZONE).toLocalDate().isAfter(now().toLocalDate())

    private fun requireDayReached(workout: PersonalWorkoutsRecord) {
        if (!dayReached(workout.startsAt)) throw conflict("not_started", "Antrenmanın günü gelince işaretleyebilirsin")
    }

    private fun hasSets(tx: DSLContext, id: UUID): Boolean = tx.fetchExists(
        DSL.selectOne().from(PERSONAL_WORKOUT_SETS)
            .join(PERSONAL_WORKOUT_EXERCISES).on(PERSONAL_WORKOUT_EXERCISES.ID.eq(PERSONAL_WORKOUT_SETS.WORKOUT_EXERCISE_ID))
            .where(PERSONAL_WORKOUT_EXERCISES.WORKOUT_ID.eq(id)),
    )

    private fun logTargets(tx: DSLContext, id: UUID) {
        val rows = tx.select(PERSONAL_WORKOUT_EXERCISES.asterisk(), EFFECTIVE_MEASURE).from(PERSONAL_WORKOUT_EXERCISES)
            .join(EXERCISES).on(EXERCISES.ID.eq(PERSONAL_WORKOUT_EXERCISES.EXERCISE_ID))
            .where(PERSONAL_WORKOUT_EXERCISES.WORKOUT_ID.eq(id)).fetch()
        for (row in rows) {
            val e = row.into(PERSONAL_WORKOUT_EXERCISES)
            val timed = row.get(EFFECTIVE_MEASURE) == MeasureType.TIME
            // Hedefi yazılmamış egzersizde ne yapıldığı bilinmez; set yazılmaz.
            if ((if (timed) e.targetSeconds else e.targetReps) == null) continue
            for (index in 1..e.setsCount) {
                tx.insertInto(PERSONAL_WORKOUT_SETS)
                    .set(PERSONAL_WORKOUT_SETS.WORKOUT_EXERCISE_ID, e.id)
                    .set(PERSONAL_WORKOUT_SETS.SET_INDEX, index)
                    .set(PERSONAL_WORKOUT_SETS.WEIGHT_KG, e.targetWeightKg)
                    .set(PERSONAL_WORKOUT_SETS.REPS, e.targetReps.takeUnless { timed })
                    .set(PERSONAL_WORKOUT_SETS.SECONDS, e.targetSeconds.takeIf { timed })
                    .set(PERSONAL_WORKOUT_SETS.LOGGED_AT, now())
                    .execute()
            }
        }
    }

    private fun measureTypeOf(workoutId: UUID, exerciseId: UUID): String =
        dsl.select(EFFECTIVE_MEASURE).from(PERSONAL_WORKOUT_EXERCISES)
            .join(EXERCISES).on(EXERCISES.ID.eq(PERSONAL_WORKOUT_EXERCISES.EXERCISE_ID))
            .where(PERSONAL_WORKOUT_EXERCISES.ID.eq(exerciseId)).and(PERSONAL_WORKOUT_EXERCISES.WORKOUT_ID.eq(workoutId))
            .fetchOne(EFFECTIVE_MEASURE) ?: throw notFound("Egzersiz bu antrenmanda bulunamadı")

    private fun views(workouts: List<PersonalWorkoutsRecord>, owner: Boolean): List<PersonalWorkoutView> {
        if (workouts.isEmpty()) return emptyList()
        val rows = dsl.select(PERSONAL_WORKOUT_EXERCISES.asterisk(), EXERCISES.asterisk())
            .from(PERSONAL_WORKOUT_EXERCISES)
            .join(EXERCISES).on(EXERCISES.ID.eq(PERSONAL_WORKOUT_EXERCISES.EXERCISE_ID))
            .where(PERSONAL_WORKOUT_EXERCISES.WORKOUT_ID.`in`(workouts.map { it.id }))
            .orderBy(PERSONAL_WORKOUT_EXERCISES.POSITION)
            .fetch()
        val sets = dsl.selectFrom(PERSONAL_WORKOUT_SETS)
            .where(PERSONAL_WORKOUT_SETS.WORKOUT_EXERCISE_ID.`in`(rows.map { it.get(PERSONAL_WORKOUT_EXERCISES.ID) }))
            .orderBy(PERSONAL_WORKOUT_SETS.SET_INDEX)
            .fetch().groupBy { it.workoutExerciseId }
        val exercises = rows.groupBy({ it.get(PERSONAL_WORKOUT_EXERCISES.WORKOUT_ID) }) { r ->
            val e = r.into(PERSONAL_WORKOUT_EXERCISES)
            WorkoutExerciseView(
                id = e.id,
                exercise = r.into(EXERCISES).toView(e.measureType),
                position = e.position,
                sets = e.setsCount,
                targetReps = e.targetReps,
                targetWeightKg = e.targetWeightKg,
                targetSeconds = e.targetSeconds,
                notes = e.notes,
                loggedSets = sets[e.id].orEmpty().map { LoggedSetView(it.setIndex, it.weightKg, it.reps, it.seconds, it.loggedAt.local()) },
                previous = null,
            )
        }
        return workouts.map {
            PersonalWorkoutView(
                it.id, it.name, it.startsAt.local(), it.startsAt.plusMinutes(it.durationMinutes.toLong()).local(), it.durationMinutes, it.doneAt?.local(), owner && dayReached(it.startsAt), it.programDayId, exercises[it.id].orEmpty(),
            )
        }
    }

    private fun OffsetDateTime.local(): OffsetDateTime = atZoneSameInstant(SessionRules.ZONE).toOffsetDateTime()

    companion object {
        private val EFFECTIVE_MEASURE =
            DSL.coalesce(PERSONAL_WORKOUT_EXERCISES.MEASURE_TYPE, EXERCISES.MEASURE_TYPE).`as`("effective_measure")
        private const val MAX_RANGE_DAYS = 62L
        private const val MAX_PAST_DAYS = 30L
        private const val MAX_FUTURE_DAYS = 365L
        private const val MAX_EXERCISES = 40
        private const val DEFAULT_DURATION = 60

        /** Hesap silinince. */
        fun deleteFor(tx: DSLContext, userId: UUID) {
            tx.deleteFrom(PERSONAL_WORKOUTS).where(PERSONAL_WORKOUTS.USER_ID.eq(userId)).execute()
        }
    }
}
