package app.pt.programs

import app.pt.api.badRequest
import app.pt.api.forbidden
import app.pt.db.generated.Tables.EXERCISES
import app.pt.db.generated.Tables.LOGGED_SETS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.db.generated.Tables.SESSION_WORKOUTS
import app.pt.db.generated.Tables.SESSION_WORKOUT_EXERCISES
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

/** Derslerde girilen setlerden antrenman gelişimi. Bağlantının iki tarafı da görür. */
class ProgressService(
    private val dsl: DSLContext,
    private val relationships: RelationshipService,
) {
    fun progress(me: User, relationshipId: UUID, window: Int?): TrainingProgress {
        val rel = relationships.requireParty(me, relationshipId)
        // Antrenman verisinde olduğu gibi: bağlantı bitince hoca göremez, öğrenci görür.
        if (rel.trainerId == me.id && rel.status != RelationshipStatus.ACTIVE) throw forbidden()
        val n = window ?: DEFAULT_WINDOW
        if (n !in 1..MAX_WINDOW) throw badRequest("invalid_window", "Antrenman sayısı 1 ile $MAX_WINDOW arasında olmalı")

        // Setleri girilmiş, yapılmış dersler; en yeniden eskiye.
        val sessionIds = dsl.selectDistinct(SESSIONS.ID, SESSIONS.STARTS_AT)
            .from(SESSIONS)
            .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .join(SESSION_WORKOUTS).on(SESSION_WORKOUTS.SESSION_ID.eq(SESSIONS.ID))
            .join(SESSION_WORKOUT_EXERCISES).on(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(SESSION_WORKOUTS.ID))
            .join(LOGGED_SETS).on(LOGGED_SETS.WORKOUT_EXERCISE_ID.eq(SESSION_WORKOUT_EXERCISES.ID))
            .where(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(relationshipId))
            .and(SESSIONS.STATUS.eq(SessionStatus.COMPLETED))
            .orderBy(SESSIONS.STARTS_AT.desc())
            .limit(maxOf(2 * n, CHART_WORKOUTS))
            .fetch(SESSIONS.ID)

        val rows = if (sessionIds.isEmpty()) emptyList() else dsl.select(
            SESSIONS.ID, SESSIONS.STARTS_AT, SESSION_WORKOUTS.NAME,
            EXERCISES.ID, EXERCISES.NAME, EXERCISES.MEASURE_TYPE,
            LOGGED_SETS.WEIGHT_KG, LOGGED_SETS.REPS, LOGGED_SETS.SECONDS,
        )
            .from(SESSIONS)
            .join(SESSION_WORKOUTS).on(SESSION_WORKOUTS.SESSION_ID.eq(SESSIONS.ID))
            .join(SESSION_WORKOUT_EXERCISES).on(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(SESSION_WORKOUTS.ID))
            .join(EXERCISES).on(EXERCISES.ID.eq(SESSION_WORKOUT_EXERCISES.EXERCISE_ID))
            .join(LOGGED_SETS).on(LOGGED_SETS.WORKOUT_EXERCISE_ID.eq(SESSION_WORKOUT_EXERCISES.ID))
            .where(SESSIONS.ID.`in`(sessionIds))
            .fetch()
            .map {
                SetRow(
                    sessionId = it.get(SESSIONS.ID),
                    startsAt = it.get(SESSIONS.STARTS_AT),
                    workoutName = it.get(SESSION_WORKOUTS.NAME),
                    exerciseId = it.get(EXERCISES.ID),
                    exerciseName = it.get(EXERCISES.NAME),
                    measureType = it.get(EXERCISES.MEASURE_TYPE),
                    weightKg = it.get(LOGGED_SETS.WEIGHT_KG),
                    reps = it.get(LOGGED_SETS.REPS),
                    seconds = it.get(LOGGED_SETS.SECONDS),
                )
            }

        // Antrenmanlar, en yeniden eskiye.
        val workouts = rows.groupBy { it.sessionId }.values
            .map { sets ->
                val head = sets.first()
                WorkoutVolume(head.sessionId, head.startsAt, head.workoutName, sets.sumOf { it.volume() }.scaled(), sets.size)
            }
            .sortedByDescending { it.startsAt }

        val recent = workouts.take(n)
        val previous = workouts.drop(n).take(n)
        val recentIds = recent.map { it.sessionId }.toSet()

        val exercises = rows.filter { it.sessionId in recentIds }
            .groupBy { it.exerciseId }
            .map { (exerciseId, sets) -> exerciseProgress(exerciseId, sets) }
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
        val weightKg: BigDecimal?,
        val reps: Int?,
        val seconds: Int?,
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
    }
}
