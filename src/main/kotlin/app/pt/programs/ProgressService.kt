package app.pt.programs

import app.pt.sessions.SessionRules
import java.time.LocalDate
import java.time.Clock
import java.time.temporal.ChronoUnit
import org.jooq.impl.DSL
import org.jooq.Condition
import app.pt.api.badRequest
import app.pt.api.forbidden
import app.pt.db.generated.Tables.EXERCISES
import app.pt.db.generated.Tables.TAGS
import app.pt.db.generated.Tables.EXERCISE_TAGS
import app.pt.db.generated.Tables.LOGGED_SETS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.db.generated.Tables.SESSION_WORKOUTS
import app.pt.db.generated.Tables.SESSION_WORKOUT_EXERCISES
import app.pt.db.generated.tables.records.RelationshipsRecord
import app.pt.relationships.RelationshipService
import app.pt.relationships.RelationshipStatus
import app.pt.sessions.SessionStatus
import app.pt.users.User
import org.jooq.DSLContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.OffsetDateTime
import java.util.UUID

/** Bir antrenmanın (yapılmış dersin) özeti; hacim sadece ağırlıklı setlerden hesaplanır. */
data class WorkoutVolume(
    val sessionId: UUID,
    val startsAt: OffsetDateTime,
    val name: String,
    val volumeKg: BigDecimal,
    val sets: Int,
)

/**
 * Bir egzersizin pencere içindeki gelişimi. `first` pencerede egzersizin yapıldığı ilk antrenmandaki,
 * `last` son antrenmandaki en iyi değerdir: ağırlıklıda en ağır set (kg), tekrarlıda en çok tekrar, sürelide en uzun süre (sn).
 * `firstEst1Rm`/`lastEst1Rm` ağırlıklı egzersizlerde Epley formülüyle tahmini tek tekrar maksimumu.
 */
data class ExerciseProgress(
    val exerciseId: UUID,
    val name: String,
    val measureType: String,
    val workouts: Int,
    val first: BigDecimal,
    val last: BigDecimal,
    val best: BigDecimal,
    val firstEst1Rm: BigDecimal?,
    val lastEst1Rm: BigDecimal?,
    val lastAt: OffsetDateTime,
)

data class TrainingProgress(
    val window: Int,
    val workoutsInWindow: Int,
    val volumeRecentKg: BigDecimal,
    /** Pencereden önceki aynı sayıda antrenmanın hacmi; yeterli antrenman yoksa null. */
    val volumePreviousKg: BigDecimal?,
    val exercises: List<ExerciseProgress>,
    /** Grafik için son antrenmanlar, eskiden yeniye. */
    val recentWorkouts: List<WorkoutVolume>,
)

data class SetEntry(val weightKg: BigDecimal?, val reps: Int?, val seconds: Int?)

/** Bir egzersizin tek antrenmandaki değerleri. Yeni bir hesaplama yöntemi buraya alan olarak eklenir. */
data class ExerciseSessionPoint(
    val sessionId: UUID,
    val startsAt: OffsetDateTime,
    val maxWeightKg: BigDecimal,
    /** Epley ile tahmini tek tekrar maksimumu. */
    val est1RmKg: BigDecimal,
    val volumeKg: BigDecimal,
    val maxReps: Int,
    val totalReps: Int,
    val maxSeconds: Int,
    val totalSeconds: Int,
    val sets: List<SetEntry>,
)

/** Grup görünümü için etiket. Hazır etiketler herkese, hocanın kendi etiket ve bağları sadece ona döner. */
data class ProgressTag(val id: UUID, val name: String, val category: String?)

/** Aynı egzersizin tekrarlı ve süreli yapılanları ayrı seridir; `key` seriye özeldir. */
data class ExerciseSeries(
    val key: String,
    val exerciseId: UUID,
    val name: String,
    val measureType: String,
    /** Eskiden yeniye. */
    val sessions: List<ExerciseSessionPoint>,
    val tags: List<ProgressTag>,
)

/** Atanmış programlardaki bir egzersiz; `key` [ExerciseSeries.key] ile aynıdır. `current`: güncel programda var. */
data class ProgramExerciseRef(
    val key: String,
    val exerciseId: UUID,
    val name: String,
    val measureType: String,
    val current: Boolean,
)

data class ProgressHistory(
    val weeks: Int,
    /** Dönemin ilk günü (pazartesi). */
    val from: LocalDate,
    /** Eskiden yeniye. */
    val workouts: List<WorkoutVolume>,
    val exercises: List<ExerciseSeries>,
    /** Güncel ve geçmiş programlardaki egzersizler, güncel program önce; henüz yapılmamış olanlar da vardır. */
    val programExercises: List<ProgramExerciseRef>,
)

/** Derslerde girilen setlerden antrenman gelişimi. Bağlantının iki tarafı da görür. */
class ProgressService(
    private val dsl: DSLContext,
    private val relationships: RelationshipService,
    private val clock: Clock,
) {
    /**
     * Son `weeks` takvim haftasının (bu hafta dahil) antrenmanları ve egzersiz bazında seyri. `all`: ilk antrenmanın
     * haftasından bu haftaya kadar, en fazla [MAX_WEEKS] hafta.
     */
    fun history(me: User, relationshipId: UUID, weeks: Int?, all: Boolean = false): ProgressHistory {
        val rel = requireViewer(me, relationshipId)
        val requested = weeks ?: DEFAULT_WEEKS
        if (!all && requested !in 1..MAX_WEEKS) throw badRequest("invalid_weeks", "Hafta sayısı 1 ile $MAX_WEEKS arasında olmalı")
        val today = clock.instant().atZone(SessionRules.ZONE).toLocalDate()
        val thisMonday = today.minusDays(today.dayOfWeek.value - 1L)
        val ids = completedWithSets(
            relationshipId,
            if (all) DSL.noCondition() else SESSIONS.STARTS_AT.ge(thisMonday.minusWeeks(requested - 1L).atStartOfDay(SessionRules.ZONE).toOffsetDateTime()),
            limit = MAX_HISTORY_WORKOUTS,
        )
        var rows = setRows(relationshipId, ids)
        val n = if (all) {
            val first = rows.minOfOrNull { it.startsAt.atZoneSameInstant(SessionRules.ZONE).toLocalDate() } ?: today
            val firstMonday = first.minusDays(first.dayOfWeek.value - 1L)
            (ChronoUnit.WEEKS.between(firstMonday, thisMonday).toInt() + 1).coerceIn(1, MAX_WEEKS)
        } else requested
        val from = thisMonday.minusWeeks(n - 1L)
        val since = from.atStartOfDay(SessionRules.ZONE).toOffsetDateTime()
        if (all) rows = rows.filter { !it.startsAt.isBefore(since) }
        val tags = tagsFor(me, rows.map { it.exerciseId }.distinct())
        val exercises = rows.groupBy { it.exerciseId to it.measureType }
            .map { (group, sets) ->
                val exerciseId = group.first
                val head = sets.first()
                val points = sets.groupBy { it.sessionId }.values.map { point(it) }.sortedBy { it.startsAt }
                ExerciseSeries(
                    seriesKey(exerciseId, head.measureType, head.overridden),
                    exerciseId, head.exerciseName, head.measureType, points, tags[exerciseId].orEmpty(),
                )
            }
            .sortedWith(compareByDescending<ExerciseSeries> { it.sessions.size }.thenBy { it.name })
        return ProgressHistory(n, from, volumes(rows).reversed(), exercises, programExercises(me, rel, exercises))
    }

    /** Hoca programı paylaşmadıysa öğrenci yalnızca zaten yaptığı egzersizleri görür. */
    private fun programExercises(me: User, rel: RelationshipsRecord, done: List<ExerciseSeries>): List<ProgramExerciseRef> {
        val all = ProgramHistory.contents(dsl, rel.id)
            .flatMap { (current, program) ->
                program.days.flatMap { it.exercises }.map { row ->
                    val e = row.exercise
                    val overridden = e.measureType != e.defaultMeasureType
                    ProgramExerciseRef(
                        seriesKey(e.id, e.measureType, overridden), e.id,
                        seriesName(e.name, e.measureType, overridden), e.measureType, current,
                    )
                }
            }
            .distinctBy { it.key }
        if (rel.studentId != me.id || (rel.status == RelationshipStatus.ACTIVE && rel.programShared)) return all
        val known = done.map { it.key }.toSet()
        return all.filter { it.key in known }
    }

    private fun seriesKey(exerciseId: UUID, measureType: String, overridden: Boolean): String =
        if (overridden) "$exerciseId:$measureType" else exerciseId.toString()

    private fun seriesName(name: String, measureType: String, overridden: Boolean): String = when {
        !overridden -> name
        measureType == MeasureType.TIME -> "$name (süre)"
        else -> "$name (tekrar)"
    }

    private fun tagsFor(me: User, exerciseIds: List<UUID>): Map<UUID, List<ProgressTag>> =
        if (exerciseIds.isEmpty()) emptyMap() else dsl
            .selectDistinct(EXERCISE_TAGS.EXERCISE_ID, TAGS.ID, TAGS.NAME, TAGS.CATEGORY, TAGS.POSITION)
            .from(EXERCISE_TAGS)
            .join(TAGS).on(TAGS.ID.eq(EXERCISE_TAGS.TAG_ID))
            .where(EXERCISE_TAGS.EXERCISE_ID.`in`(exerciseIds))
            .and(EXERCISE_TAGS.OWNER_ID.isNull.or(EXERCISE_TAGS.OWNER_ID.eq(me.id)))
            .orderBy(TAGS.POSITION, TAGS.NAME)
            .fetch()
            .groupBy({ it.get(EXERCISE_TAGS.EXERCISE_ID)!! }, {
                ProgressTag(it.get(TAGS.ID)!!, it.get(TAGS.NAME)!!, it.get(TAGS.CATEGORY))
            })

    private fun point(sets: List<SetRow>): ExerciseSessionPoint {
        val ordered = sets.sortedBy { it.setIndex }
        return ExerciseSessionPoint(
            sessionId = sets.first().sessionId,
            startsAt = sets.first().startsAt.atZoneSameInstant(SessionRules.ZONE).toOffsetDateTime(),
            maxWeightKg = sets.maxOf { it.weightKg ?: BigDecimal.ZERO }.scaled(),
            est1RmKg = sets.maxOf { it.est1Rm() }.scaled(),
            volumeKg = sets.sumOf { it.volume() }.scaled(),
            maxReps = sets.maxOf { it.reps ?: 0 },
            totalReps = sets.sumOf { it.reps ?: 0 },
            maxSeconds = sets.maxOf { it.seconds ?: 0 },
            totalSeconds = sets.sumOf { it.seconds ?: 0 },
            sets = ordered.map { SetEntry(it.weightKg, it.reps, it.seconds) },
        )
    }

    /** Antrenman verisinde olduğu gibi: bağlantı bitince hoca göremez, öğrenci görür. */
    private fun requireViewer(me: User, relationshipId: UUID): RelationshipsRecord {
        val rel = relationships.requireParty(me, relationshipId)
        if (rel.trainerId == me.id && rel.status != RelationshipStatus.ACTIVE) throw forbidden()
        return rel
    }

    /** Setleri girilmiş, yapılmış dersler; en yeniden eskiye. */
    private fun completedWithSets(relationshipId: UUID, filter: Condition, limit: Int): List<UUID> =
        dsl.selectDistinct(SESSIONS.ID, SESSIONS.STARTS_AT)
            .from(SESSIONS)
            .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .join(SESSION_WORKOUTS).on(
                SESSION_WORKOUTS.SESSION_ID.eq(SESSIONS.ID)
                    .and(SESSION_WORKOUTS.STUDENT_ID.eq(SESSION_PARTICIPANTS.STUDENT_ID)),
            )
            .join(SESSION_WORKOUT_EXERCISES).on(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(SESSION_WORKOUTS.ID))
            .join(LOGGED_SETS).on(LOGGED_SETS.WORKOUT_EXERCISE_ID.eq(SESSION_WORKOUT_EXERCISES.ID))
            .where(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(relationshipId))
            .and(SESSIONS.STATUS.eq(SessionStatus.COMPLETED))
            .and(filter)
            .orderBy(SESSIONS.STARTS_AT.desc())
            .limit(limit)
            .fetch(SESSIONS.ID)

    private fun setRows(relationshipId: UUID, sessionIds: List<UUID>): List<SetRow> =
        if (sessionIds.isEmpty()) emptyList() else dsl.select(
            SESSIONS.ID, SESSIONS.STARTS_AT, SESSION_WORKOUTS.NAME,
            EXERCISES.ID, EXERCISES.NAME, EXERCISES.MEASURE_TYPE, SESSION_WORKOUT_EXERCISES.MEASURE_TYPE,
            LOGGED_SETS.WEIGHT_KG, LOGGED_SETS.REPS, LOGGED_SETS.SECONDS, LOGGED_SETS.SET_INDEX,
        )
            .from(SESSIONS)
            .join(SESSION_PARTICIPANTS).on(
                SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID)
                    .and(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(relationshipId)),
            )
            .join(SESSION_WORKOUTS).on(
                SESSION_WORKOUTS.SESSION_ID.eq(SESSIONS.ID)
                    .and(SESSION_WORKOUTS.STUDENT_ID.eq(SESSION_PARTICIPANTS.STUDENT_ID)),
            )
            .join(SESSION_WORKOUT_EXERCISES).on(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(SESSION_WORKOUTS.ID))
            .join(EXERCISES).on(EXERCISES.ID.eq(SESSION_WORKOUT_EXERCISES.EXERCISE_ID))
            .join(LOGGED_SETS).on(LOGGED_SETS.WORKOUT_EXERCISE_ID.eq(SESSION_WORKOUT_EXERCISES.ID))
            .where(SESSIONS.ID.`in`(sessionIds))
            .fetch()
            .map {
                val override = it.get(SESSION_WORKOUT_EXERCISES.MEASURE_TYPE)
                val measureType = override ?: it.get(EXERCISES.MEASURE_TYPE)
                SetRow(
                    sessionId = it.get(SESSIONS.ID),
                    startsAt = it.get(SESSIONS.STARTS_AT),
                    workoutName = it.get(SESSION_WORKOUTS.NAME),
                    exerciseId = it.get(EXERCISES.ID),
                    exerciseName = seriesName(it.get(EXERCISES.NAME), measureType, override != null),
                    measureType = measureType,
                    overridden = override != null,
                    weightKg = it.get(LOGGED_SETS.WEIGHT_KG),
                    reps = it.get(LOGGED_SETS.REPS),
                    seconds = it.get(LOGGED_SETS.SECONDS),
                    setIndex = it.get(LOGGED_SETS.SET_INDEX).toInt(),
                )
            }

    /** Antrenmanlar, en yeniden eskiye. */
    private fun volumes(rows: List<SetRow>): List<WorkoutVolume> =
        rows.groupBy { it.sessionId }.values
            .map { sets ->
                val head = sets.first()
                WorkoutVolume(head.sessionId, head.startsAt, head.workoutName, sets.sumOf { it.volume() }.scaled(), sets.size)
            }
            .sortedByDescending { it.startsAt }

    fun progress(me: User, relationshipId: UUID, window: Int?): TrainingProgress {
        requireViewer(me, relationshipId)
        val n = window ?: DEFAULT_WINDOW
        if (n !in 1..MAX_WINDOW) throw badRequest("invalid_window", "Antrenman sayısı 1 ile $MAX_WINDOW arasında olmalı")

        val rows = setRows(relationshipId, completedWithSets(relationshipId, DSL.noCondition(), limit = maxOf(2 * n, CHART_WORKOUTS)))
        val workouts = volumes(rows)

        val recent = workouts.take(n)
        val previous = workouts.drop(n).take(n)
        val recentIds = recent.map { it.sessionId }.toSet()

        val exercises = rows.filter { it.sessionId in recentIds }
            .groupBy { it.exerciseId to it.measureType }
            .map { (group, sets) -> exerciseProgress(group.first, sets) }
            .sortedWith(compareByDescending<ExerciseProgress> { it.workouts }.thenBy { it.name })

        return TrainingProgress(
            window = n,
            workoutsInWindow = recent.size,
            volumeRecentKg = recent.sumOf { it.volumeKg }.scaled(),
            volumePreviousKg = if (previous.size == n) previous.sumOf { it.volumeKg }.scaled() else null,
            exercises = exercises,
            recentWorkouts = workouts.take(CHART_WORKOUTS).reversed(),
        )
    }

    private fun exerciseProgress(exerciseId: UUID, sets: List<SetRow>): ExerciseProgress {
        val head = sets.first()
        val bySession = sets.groupBy { it.sessionId }.values.sortedBy { it.first().startsAt }
        val bests = bySession.map { s -> s.maxOf { it.score() } }
        val est = if (head.measureType == MeasureType.WEIGHT_REPS) bySession.map { s -> s.maxOf { it.est1Rm() } } else null
        return ExerciseProgress(
            exerciseId = exerciseId,
            name = head.exerciseName,
            measureType = head.measureType,
            workouts = bySession.size,
            first = bests.first().scaled(),
            last = bests.last().scaled(),
            best = bests.max().scaled(),
            firstEst1Rm = est?.first()?.scaled(),
            lastEst1Rm = est?.last()?.scaled(),
            lastAt = bySession.last().first().startsAt,
        )
    }

    private data class SetRow(
        val sessionId: UUID,
        val startsAt: OffsetDateTime,
        val workoutName: String,
        val exerciseId: UUID,
        val exerciseName: String,
        val measureType: String,
        val overridden: Boolean,
        val weightKg: BigDecimal?,
        val reps: Int?,
        val seconds: Int?,
        val setIndex: Int,
    ) {
        fun volume(): BigDecimal =
            if (measureType == MeasureType.WEIGHT_REPS && weightKg != null && reps != null) weightKg * BigDecimal(reps) else BigDecimal.ZERO

        /** Egzersizin türüne göre bir setin "en iyi" karşılaştırma değeri. */
        fun score(): BigDecimal = when (measureType) {
            MeasureType.WEIGHT_REPS -> weightKg ?: BigDecimal.ZERO
            MeasureType.TIME -> BigDecimal(seconds ?: 0)
            else -> BigDecimal(reps ?: 0)
        }

        /** Epley: ağırlık × (1 + tekrar / 30); tek tekrarda ağırlığın kendisi. */
        fun est1Rm(): BigDecimal {
            val w = weightKg ?: return BigDecimal.ZERO
            val r = reps ?: return w
            if (r <= 1) return w
            return w * (BigDecimal.ONE + BigDecimal(r).divide(BigDecimal(30), 4, RoundingMode.HALF_UP))
        }
    }

    private fun BigDecimal.scaled(): BigDecimal = setScale(1, RoundingMode.HALF_UP)

    companion object {
        const val DEFAULT_WINDOW = 4
        const val MAX_WINDOW = 20
        const val CHART_WORKOUTS = 12
        const val DEFAULT_WEEKS = 12
        const val MAX_WEEKS = 104
        private const val MAX_HISTORY_WORKOUTS = 400
    }
}
