package app.pt.programs

import app.pt.notifications.NotificationService
import java.time.Clock
import java.time.Duration
import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.db.generated.Tables.EXERCISES
import app.pt.db.generated.Tables.LOGGED_SETS
import app.pt.db.generated.Tables.PROGRAMS
import app.pt.db.generated.Tables.PROGRAM_DAYS
import app.pt.db.generated.Tables.PROGRAM_DAY_EXERCISES
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.db.generated.Tables.SESSION_WORKOUTS
import app.pt.db.generated.Tables.SESSION_WORKOUT_EXERCISES
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.SessionsRecord
import app.pt.relationships.RelationshipStatus
import app.pt.sessions.SessionRules
import app.pt.sessions.SessionStatus
import app.pt.users.User
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Derse antrenman ekleme: `programDayId` ile program gününün kopyası, ya da `empty: true` ile programsız boş antrenman
 * (egzersizler derste tek tek eklenir; `name` verilmezse "Serbest antrenman").
 */
data class AttachWorkoutRequest(
    val programDayId: UUID? = null,
    val empty: Boolean? = null,
    val name: String? = null,
    /** Grup dersinde aynı antrenmanı tüm katılımcılara ver; seti girilmiş olanlar atlanır. */
    val allStudents: Boolean? = null,
)

/** Derse özel egzersizin hedefleri; programın kendisini etkilemez. */
data class WorkoutExerciseUpdate(
    val sets: Int?,
    val targetReps: Int? = null,
    val targetWeightKg: BigDecimal? = null,
    val targetSeconds: Int? = null,
    val notes: String? = null,
    /** Verilmezse satırın türü değişmez; seti girilmiş egzersizde değiştirilemez. */
    val measureType: String? = null,
)

/** "up" veya "down". */
data class MoveExerciseRequest(val direction: String?)

object SetPermission {
    const val ALLOW = "allow"
    const val NOTIFY = "notify"
    const val DENY = "deny"
    val ALL = setOf(ALLOW, NOTIFY, DENY)
}

data class LogSetRequest(val weightKg: BigDecimal? = null, val reps: Int? = null, val seconds: Int? = null)

data class LoggedSetView(
    val setIndex: Int,
    val weightKg: BigDecimal?,
    val reps: Int?,
    val seconds: Int?,
    val loggedAt: OffsetDateTime,
    /** Sadece hocaya: seti son giren öğrenci. */
    val byStudent: Boolean = false,
)

/** Aynı egzersizin öğrencinin bir önceki dersindeki setleri. */
data class PreviousPerformance(val sessionStartsAt: OffsetDateTime, val sets: List<LoggedSetView>)

data class WorkoutExerciseView(
    val id: UUID,
    val exercise: ExerciseView,
    val position: Int,
    val sets: Int,
    val targetReps: Int?,
    val targetWeightKg: BigDecimal?,
    val targetSeconds: Int?,
    val notes: String?,
    val loggedSets: List<LoggedSetView>,
    val previous: PreviousPerformance?,
)

data class WorkoutView(
    val id: UUID,
    val sessionId: UUID,
    /** Antrenmanın sahibi olan katılımcı. */
    val studentId: UUID,
    val name: String,
    /** Hoca, hiç set girilmemişken günü değiştirip antrenmanı kaldırabilir. */
    val canEditPlan: Boolean,
    /** Hoca, set girilmiş olsa bile derse özel egzersiz ekleyip çıkarabilir, hedefleri ve sırayı değiştirebilir. */
    val canEditExercises: Boolean,
    val canLog: Boolean,
    val exercises: List<WorkoutExerciseView>,
    /** canLog false ise neden: "status" (ders onaysız/iptal), "not_started" (ders başlamadı), "denied" (hoca kapattı), "expired" (süre doldu). */
    val logLock: String? = null,
    /** Sadece hocaya: öğrencinin değiştirdiği, henüz görülmemiş setler var. */
    val studentChanged: Boolean = false,
    /** Antrenman programdan otomatik eklendi (ilişkideki "otomatik antrenman" ayarı); hoca değiştirince false olur. */
    val autoAssigned: Boolean = false,
)

/** Öğrenciye atanmış programda sıradaki gün; sadece hocaya ve antrenmanı henüz eklenmemiş derste döner. */
data class SuggestedDay(val programDayId: UUID, val name: String, val programName: String)

/** Bir programdan eklenmiş, henüz başlamamış derslerin antrenmanları: kaç antrenman, kaç öğrenci. */
data class UpcomingFromProgram(val workouts: Int, val students: Int)

data class RefreshResult(val updated: Int)

/** Antrenman yoksa workout null döner; hocaya, atanmış programdan sıradaki gün önerisi de gelebilir. */
data class WorkoutEnvelope(val workout: WorkoutView?, val suggestion: SuggestedDay? = null)

class WorkoutService(
    private val dsl: DSLContext,
    private val clock: Clock,
) {
    private val zone = SessionRules.ZONE

    fun get(me: User, sessionId: UUID, studentId: UUID? = null): WorkoutEnvelope {
        val access = access(me, sessionId, studentId)
        val workout = load(access)
        return WorkoutEnvelope(workout, if (workout == null) suggestion(access) else null)
    }

    /** Hocanın bu programdan eklenmiş, başlamamış (gelecek) derslerdeki antrenmanları; set girilmiş olan yoktur ama yine de elenir. */
    private fun upcomingWorkouts(tx: DSLContext, me: User, programId: UUID): List<Triple<UUID, UUID, UUID>> {
        val hasSets = DSL.exists(
            DSL.selectOne().from(SESSION_WORKOUT_EXERCISES).join(LOGGED_SETS).on(LOGGED_SETS.WORKOUT_EXERCISE_ID.eq(SESSION_WORKOUT_EXERCISES.ID))
                .where(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(SESSION_WORKOUTS.ID)),
        )
        return tx.select(SESSION_WORKOUTS.ID, SESSION_WORKOUTS.PROGRAM_DAY_ID, SESSION_WORKOUTS.STUDENT_ID)
            .from(SESSION_WORKOUTS)
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_WORKOUTS.SESSION_ID))
            .join(PROGRAM_DAYS).on(PROGRAM_DAYS.ID.eq(SESSION_WORKOUTS.PROGRAM_DAY_ID))
            .where(PROGRAM_DAYS.PROGRAM_ID.eq(programId))
            .and(SESSIONS.TRAINER_ID.eq(me.id))
            .and(SESSIONS.STATUS.`in`(SessionStatus.REQUESTED, SessionStatus.SCHEDULED))
            .and(SESSIONS.STARTS_AT.gt(OffsetDateTime.ofInstant(clock.instant(), zone)))
            .and(DSL.not(hasSets))
            .fetch()
            .map { Triple(it.get(SESSION_WORKOUTS.ID), it.get(SESSION_WORKOUTS.PROGRAM_DAY_ID)!!, it.get(SESSION_WORKOUTS.STUDENT_ID)) }
    }

    /**
     * Ayarı ("otomatik antrenman") açık, aktif ilişkilerde 24 saat içinde başlayacak, onaylı ve antrenmanı olmayan derslere
     * atanmış programın sıradaki gününü ekler. Dersler başlangıç sırasıyla işlenir, böylece art arda dersler art arda günleri alır;
     * iptal edilen ders hiç eklenmediği için sırayı ilerletmez. Sıra değişirse (araya ders eklendi, önceki ders gelinmedi vb.) otomatik
     * eklenmiş, seti olmayan antrenmanlar yeni sıraya göre yenilenir; hocanın seçtiği ya da kaldırdığı antrenmana dokunulmaz.
     * Yinelenen çalışma zararsızdır. Eklenen ya da yenilenen antrenman sayısını döner.
     */
    fun attachUpcoming(): Int {
        val now = OffsetDateTime.ofInstant(clock.instant(), zone)
        fun workoutOf() = SESSION_WORKOUTS.SESSION_ID.eq(SESSIONS.ID).and(SESSION_WORKOUTS.STUDENT_ID.eq(SESSION_PARTICIPANTS.STUDENT_ID))
        val hasWorkout = DSL.exists(DSL.selectOne().from(SESSION_WORKOUTS).where(workoutOf()))
        val hasSets = DSL.exists(
            DSL.selectOne().from(SESSION_WORKOUTS)
                .join(SESSION_WORKOUT_EXERCISES).on(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(SESSION_WORKOUTS.ID))
                .join(LOGGED_SETS).on(LOGGED_SETS.WORKOUT_EXERCISE_ID.eq(SESSION_WORKOUT_EXERCISES.ID))
                .where(workoutOf()),
        )
        val autoUntouched = DSL.exists(
            DSL.selectOne().from(SESSION_WORKOUTS).where(workoutOf()).and(SESSION_WORKOUTS.AUTO_ASSIGNED.isTrue),
        ).and(DSL.not(hasSets))
        val candidates = dsl.select(SESSIONS.ID, SESSION_PARTICIPANTS.STUDENT_ID)
            .from(SESSIONS)
            .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .join(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(SESSION_PARTICIPANTS.RELATIONSHIP_ID))
            .join(USERS).on(USERS.ID.eq(SESSIONS.TRAINER_ID))
            .where(SESSIONS.STATUS.eq(SessionStatus.SCHEDULED))
            .and(SESSIONS.STARTS_AT.gt(now)).and(SESSIONS.STARTS_AT.le(now.plusHours(AUTO_ATTACH_HOURS)))
            .and(SESSION_PARTICIPANTS.STATUS.eq("confirmed"))
            .and(USERS.AUTO_WORKOUT.isTrue).and(RELATIONSHIPS.STATUS.eq(RelationshipStatus.ACTIVE))
            .and(RELATIONSHIPS.ASSIGNED_PROGRAM_ID.isNotNull)
            // Antrenmanı olmayan dersler (hoca kaldırdıysa hariç) ve otomatik eklenmiş, seti olmayan, hoca değiştirmemiş antrenmanlar.
            .and(DSL.not(hasWorkout).and(SESSION_PARTICIPANTS.WORKOUT_AUTO_SKIPPED.isFalse).or(autoUntouched))
            .orderBy(SESSIONS.STARTS_AT, SESSIONS.ID)
            .fetch()
        var changed = 0
        for (row in candidates) {
            val session = dsl.selectFrom(SESSIONS).where(SESSIONS.ID.eq(row.get(SESSIONS.ID))).fetchOne() ?: continue
            val studentId = row.get(SESSION_PARTICIPANTS.STUDENT_ID)
            val day = suggestFor(session, studentId) ?: continue
            val current = dsl.select(SESSION_WORKOUTS.ID, SESSION_WORKOUTS.PROGRAM_DAY_ID).from(SESSION_WORKOUTS)
                .where(SESSION_WORKOUTS.SESSION_ID.eq(session.id)).and(SESSION_WORKOUTS.STUDENT_ID.eq(studentId)).fetchOne()
            // Araya ders eklenmesi gibi sıra değişince otomatik eklenen antrenman yeni sıraya göre yenilenir.
            if (current != null && current.get(SESSION_WORKOUTS.PROGRAM_DAY_ID) == day.programDayId) continue
            changed += dsl.transactionResult { cfg ->
                val tx = cfg.dsl()
                if (current != null) deleteExisting(tx, session.id, studentId)
                val workoutId = UUID.randomUUID()
                val inserted = tx.insertInto(SESSION_WORKOUTS)
                    .set(SESSION_WORKOUTS.ID, workoutId)
                    .set(SESSION_WORKOUTS.SESSION_ID, session.id)
                    .set(SESSION_WORKOUTS.STUDENT_ID, studentId)
                    .set(SESSION_WORKOUTS.PROGRAM_DAY_ID, day.programDayId)
                    .set(SESSION_WORKOUTS.NAME, day.name)
                    .set(SESSION_WORKOUTS.CREATED_BY, session.trainerId)
                    .set(SESSION_WORKOUTS.AUTO_ASSIGNED, true)
                    .onConflictDoNothing()
                    .execute()
                if (inserted > 0) copyExercises(tx, day.programDayId, workoutId)
                inserted
            }
        }
        return changed
    }

    private fun requireOwnProgram(me: User, programId: UUID) {
        if (!dsl.fetchExists(DSL.selectOne().from(PROGRAMS).where(PROGRAMS.ID.eq(programId)).and(PROGRAMS.TRAINER_ID.eq(me.id)))) {
            throw notFound("Program bulunamadı")
        }
    }

    fun upcomingFromProgram(me: User, programId: UUID): UpcomingFromProgram {
        requireOwnProgram(me, programId)
        val rows = upcomingWorkouts(dsl, me, programId)
        return UpcomingFromProgram(rows.size, rows.map { it.third }.distinct().size)
    }

    /**
     * Programın şu anki günlerini, bu programdan eklenmiş ve başlamamış derslerin antrenmanlarına uygular: ad ve egzersizler
     * yenilenir (derse özel değişiklikler de). Başlamış ya da seti girilmiş, programsız ve silinmiş günden gelen antrenmanlara dokunulmaz.
     */
    fun refreshFromProgram(me: User, programId: UUID): RefreshResult {
        requireOwnProgram(me, programId)
        return dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            val dayNames = tx.select(PROGRAM_DAYS.ID, PROGRAM_DAYS.NAME).from(PROGRAM_DAYS)
                .where(PROGRAM_DAYS.PROGRAM_ID.eq(programId)).fetch().associate { it.get(PROGRAM_DAYS.ID) to it.get(PROGRAM_DAYS.NAME) }
            val rows = upcomingWorkouts(tx, me, programId)
            for ((workoutId, dayId, _) in rows) {
                tx.deleteFrom(SESSION_WORKOUT_EXERCISES).where(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(workoutId)).execute()
                tx.update(SESSION_WORKOUTS).set(SESSION_WORKOUTS.NAME, dayNames.getValue(dayId)).where(SESSION_WORKOUTS.ID.eq(workoutId)).execute()
                copyExercises(tx, dayId, workoutId)
            }
            RefreshResult(rows.size)
        }
    }

    /**
     * Atanmış programın günleri eklenme sırasıyla döner: öğrencinin bu dersten önceki son antrenmanının gününden sonraki gün,
     * hiç yoksa ilk gün. "Önceki antrenman" olarak yalnızca gerçekten yapılanlar (set girilmiş tamamlanmış dersler) ve
     * planlanmış (onaylı, henüz yapılmamış) derslere eklenenler sayılır; iptal edilen ders sırayı ilerletmez.
     */
    private fun suggestion(access: Access): SuggestedDay? {
        if (!access.isTrainer || access.session.status !in ATTACHABLE) return null
        return suggestFor(access.session, access.studentId)
    }

    /** [studentId]'nin bu dersten önceki son antrenmanına göre atanmış programın sıradaki günü; program yoksa null. */
    private fun suggestFor(session: SessionsRecord, studentId: UUID): SuggestedDay? {
        val rel = dsl.select(SESSION_PARTICIPANTS.RELATIONSHIP_ID, RELATIONSHIPS.ASSIGNED_PROGRAM_ID)
            .from(SESSION_PARTICIPANTS)
            .join(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(SESSION_PARTICIPANTS.RELATIONSHIP_ID))
            .where(SESSION_PARTICIPANTS.SESSION_ID.eq(session.id))
            .and(SESSION_PARTICIPANTS.STUDENT_ID.eq(studentId))
            .fetchOne() ?: return null
        val relationshipId = rel.get(SESSION_PARTICIPANTS.RELATIONSHIP_ID) ?: return null
        val programId = rel.get(RELATIONSHIPS.ASSIGNED_PROGRAM_ID) ?: return null
        val program = dsl.selectFrom(PROGRAMS).where(PROGRAMS.ID.eq(programId)).and(PROGRAMS.ARCHIVED.isFalse).fetchOne() ?: return null
        val days = dsl.select(PROGRAM_DAYS.ID, PROGRAM_DAYS.NAME)
            .from(PROGRAM_DAYS).where(PROGRAM_DAYS.PROGRAM_ID.eq(programId)).orderBy(PROGRAM_DAYS.POSITION).fetch()
        if (days.isEmpty()) return null

        val lastDayId = dsl.select(SESSION_WORKOUTS.PROGRAM_DAY_ID)
            .from(SESSION_WORKOUTS)
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_WORKOUTS.SESSION_ID))
            .join(SESSION_PARTICIPANTS).on(
                SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID).and(SESSION_PARTICIPANTS.STUDENT_ID.eq(SESSION_WORKOUTS.STUDENT_ID)),
            )
            .where(SESSION_WORKOUTS.STUDENT_ID.eq(studentId))
            .and(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(relationshipId))
            .and(SESSION_WORKOUTS.PROGRAM_DAY_ID.`in`(days.map { it.get(PROGRAM_DAYS.ID) }))
            .and(SESSIONS.STARTS_AT.lt(session.startsAt))
            .and(
                SESSIONS.STATUS.eq(SessionStatus.SCHEDULED).and(SESSION_PARTICIPANTS.STATUS.eq("confirmed"))
                    .or(SESSIONS.STATUS.eq(SessionStatus.COMPLETED).and(SESSION_PARTICIPANTS.STATUS.eq("attended"))),
            )
            .orderBy(SESSIONS.STARTS_AT.desc())
            .limit(1)
            .fetchOne(SESSION_WORKOUTS.PROGRAM_DAY_ID)
        val last = days.indexOfFirst { it.get(PROGRAM_DAYS.ID) == lastDayId }
        val next = days[if (last < 0) 0 else (last + 1) % days.size]
        return SuggestedDay(next.get(PROGRAM_DAYS.ID), next.get(PROGRAM_DAYS.NAME), program.name)
    }

    /** Hoca bir program gününü derse bağlar. Gün kopyalanır; daha önce bağlı antrenman varsa (set girilmemişse) değiştirilir. */
    fun attach(me: User, sessionId: UUID, body: AttachWorkoutRequest, studentId: UUID? = null): WorkoutEnvelope {
        val access = access(me, sessionId, studentId)
        if (!access.isTrainer) throw forbidden("Derse antrenmanı sadece hoca ekleyebilir")
        if (access.session.status !in ATTACHABLE) throw conflict("not_attachable", "İptal edilmiş veya reddedilmiş derse antrenman eklenemez")
        val empty = body.empty == true
        val dayId = if (empty) null else body.programDayId ?: throw badRequest("invalid_body", "programDayId veya empty gerekli")
        val workoutName = if (dayId == null) {
            body.name?.trim()?.ifEmpty { null } ?: "Serbest antrenman"
        } else {
            dsl.select(PROGRAM_DAYS.NAME)
                .from(PROGRAM_DAYS)
                .join(PROGRAMS).on(PROGRAMS.ID.eq(PROGRAM_DAYS.PROGRAM_ID))
                .where(PROGRAM_DAYS.ID.eq(dayId)).and(PROGRAMS.TRAINER_ID.eq(me.id))
                .fetchOne(PROGRAM_DAYS.NAME) ?: throw notFound("Program günü bulunamadı")
        }
        if (workoutName.length > 200) throw badRequest("invalid_name", "Antrenman adı en fazla 200 karakter olabilir")

        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val targets = if (body.allStudents == true) {
                activeStudentIds(tx, sessionId).filterNot { hasLogs(tx, sessionId, it) }
                    .ifEmpty { throw conflict("has_logged_sets", "Herkese set girilmiş, antrenman değiştirilemez") }
            } else {
                listOf(access.studentId)
            }
            for (target in targets) {
                deleteExisting(tx, sessionId, target)
                val workoutId = UUID.randomUUID()
                tx.insertInto(SESSION_WORKOUTS)
                    .set(SESSION_WORKOUTS.ID, workoutId)
                    .set(SESSION_WORKOUTS.SESSION_ID, sessionId)
                    .set(SESSION_WORKOUTS.STUDENT_ID, target)
                    .set(SESSION_WORKOUTS.PROGRAM_DAY_ID, dayId)
                    .set(SESSION_WORKOUTS.NAME, workoutName)
                    .set(SESSION_WORKOUTS.CREATED_BY, me.id)
                    .execute()
                if (dayId != null) copyExercises(tx, dayId, workoutId)
            }
        }
        return WorkoutEnvelope(load(access))
    }

    private fun copyExercises(tx: DSLContext, dayId: UUID, workoutId: UUID) {
        tx.insertInto(
            SESSION_WORKOUT_EXERCISES,
            SESSION_WORKOUT_EXERCISES.ID,
            SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID,
            SESSION_WORKOUT_EXERCISES.EXERCISE_ID,
            SESSION_WORKOUT_EXERCISES.POSITION,
            SESSION_WORKOUT_EXERCISES.MEASURE_TYPE,
            SESSION_WORKOUT_EXERCISES.SETS_COUNT,
            SESSION_WORKOUT_EXERCISES.TARGET_REPS,
            SESSION_WORKOUT_EXERCISES.TARGET_WEIGHT_KG,
            SESSION_WORKOUT_EXERCISES.TARGET_SECONDS,
            SESSION_WORKOUT_EXERCISES.NOTES,
        ).select(
            DSL.select(
                DSL.field("gen_random_uuid()", UUID::class.java),
                DSL.`val`(workoutId),
                PROGRAM_DAY_EXERCISES.EXERCISE_ID,
                PROGRAM_DAY_EXERCISES.POSITION,
                PROGRAM_DAY_EXERCISES.MEASURE_TYPE,
                PROGRAM_DAY_EXERCISES.SETS_COUNT,
                PROGRAM_DAY_EXERCISES.TARGET_REPS,
                PROGRAM_DAY_EXERCISES.TARGET_WEIGHT_KG,
                PROGRAM_DAY_EXERCISES.TARGET_SECONDS,
                PROGRAM_DAY_EXERCISES.NOTES,
            ).from(PROGRAM_DAY_EXERCISES).where(PROGRAM_DAY_EXERCISES.PROGRAM_DAY_ID.eq(dayId)),
        ).execute()
    }

    /** Derse özel antrenmanın sonuna egzersiz ekler. Programın kendisi değişmez. */
    fun addExercise(me: User, sessionId: UUID, body: ProgramExerciseInput, studentId: UUID? = null, allStudents: Boolean = false): WorkoutEnvelope {
        val (access, workoutId) = requireExerciseEditor(me, sessionId, studentId)
        val exerciseId = body.exerciseId ?: throw badRequest("invalid_exercise", "Egzersiz seçilmeli")
        val own = dsl.select(EXERCISES.MEASURE_TYPE).from(EXERCISES).where(EXERCISES.ID.eq(exerciseId))
            .and(EXERCISES.OWNER_ID.isNull.or(EXERCISES.OWNER_ID.eq(me.id)))
            .fetchOne(EXERCISES.MEASURE_TYPE) ?: throw badRequest("invalid_exercise", "Egzersiz bulunamadı")
        validateTargets(body.sets, body.targetReps, body.targetWeightKg, body.targetSeconds)
        val override = measureOverride(own, body.measureType, body.targetReps, body.targetSeconds)
        val notes = validNotes(body.notes)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            fun count(id: UUID) = tx.fetchCount(SESSION_WORKOUT_EXERCISES, SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(id))
            if (count(workoutId) >= MAX_EXERCISES) {
                throw badRequest("too_many_exercises", "Bir antrenmanda en fazla $MAX_EXERCISES egzersiz olabilir")
            }
            val peers = if (allStudents) peerWorkouts(tx, access, workoutId) else emptyList()
            for (target in listOf(workoutId) + peers) {
                val size = count(target)
                if (size >= MAX_EXERCISES) continue
                tx.insertInto(SESSION_WORKOUT_EXERCISES)
                    .set(SESSION_WORKOUT_EXERCISES.ID, UUID.randomUUID())
                    .set(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID, target)
                    .set(SESSION_WORKOUT_EXERCISES.EXERCISE_ID, exerciseId)
                    .set(SESSION_WORKOUT_EXERCISES.POSITION, size + 1)
                    .set(SESSION_WORKOUT_EXERCISES.MEASURE_TYPE, override)
                    .set(SESSION_WORKOUT_EXERCISES.SETS_COUNT, body.sets)
                    .set(SESSION_WORKOUT_EXERCISES.TARGET_REPS, body.targetReps)
                    .set(SESSION_WORKOUT_EXERCISES.TARGET_WEIGHT_KG, body.targetWeightKg)
                    .set(SESSION_WORKOUT_EXERCISES.TARGET_SECONDS, body.targetSeconds)
                    .set(SESSION_WORKOUT_EXERCISES.NOTES, notes)
                    .execute()
            }
        }
        return WorkoutEnvelope(load(access))
    }

    /** Derse özel egzersizin set sayısını, hedeflerini ve notunu değiştirir. */
    fun updateExercise(me: User, sessionId: UUID, workoutExerciseId: UUID, body: WorkoutExerciseUpdate, studentId: UUID? = null, allStudents: Boolean = false): WorkoutEnvelope {
        val (access, workoutId) = requireExerciseEditor(me, sessionId, studentId)
        requireExerciseIn(workoutId, workoutExerciseId)
        validateTargets(body.sets, body.targetReps, body.targetWeightKg, body.targetSeconds)
        val notes = validNotes(body.notes)
        val current = workoutExerciseMeasureType(access, workoutExerciseId)
        val type = body.measureType ?: current
        val own = dsl.select(EXERCISES.MEASURE_TYPE).from(SESSION_WORKOUT_EXERCISES)
            .join(EXERCISES).on(EXERCISES.ID.eq(SESSION_WORKOUT_EXERCISES.EXERCISE_ID))
            .where(SESSION_WORKOUT_EXERCISES.ID.eq(workoutExerciseId))
            .fetchSingle(EXERCISES.MEASURE_TYPE)!!
        val override = measureOverride(own, type, body.targetReps, body.targetSeconds)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            if (type != current && hasSets(tx, workoutExerciseId)) {
                throw conflict("has_logged_sets", "Bu egzersize set girilmiş. Tekrar ya da süreye çevirmek için önce setleri silin.")
            }
            // Başka öğrencide seti girilmiş ve türü farklıysa onunki olduğu gibi kalır.
            val targets = targetsOf(tx, access, workoutId, workoutExerciseId, allStudents).map { it.second }
                .filter { it == workoutExerciseId || !hasSets(tx, it) || measureTypeOf(tx, it) == type }
            tx.update(SESSION_WORKOUT_EXERCISES)
                .set(SESSION_WORKOUT_EXERCISES.MEASURE_TYPE, override)
                .set(SESSION_WORKOUT_EXERCISES.SETS_COUNT, body.sets)
                .set(SESSION_WORKOUT_EXERCISES.TARGET_REPS, body.targetReps)
                .set(SESSION_WORKOUT_EXERCISES.TARGET_WEIGHT_KG, body.targetWeightKg)
                .set(SESSION_WORKOUT_EXERCISES.TARGET_SECONDS, body.targetSeconds)
                .set(SESSION_WORKOUT_EXERCISES.NOTES, notes)
                .where(SESSION_WORKOUT_EXERCISES.ID.`in`(targets))
                .execute()
        }
        return WorkoutEnvelope(load(access))
    }

    /** Derse özel egzersizi çıkarır; seti girilmişse kayıt kaybolmasın diye reddedilir. */
    fun removeExercise(me: User, sessionId: UUID, workoutExerciseId: UUID, studentId: UUID? = null, allStudents: Boolean = false): WorkoutEnvelope {
        val (access, workoutId) = requireExerciseEditor(me, sessionId, studentId)
        requireExerciseIn(workoutId, workoutExerciseId)
        if (hasSets(dsl, workoutExerciseId)) {
            throw conflict("has_logged_sets", "Bu egzersize set girilmiş. Çıkarmak için önce setleri silin.")
        }
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            // Başka öğrencide seti girilmişse onunki kalır.
            for ((target, id) in targetsOf(tx, access, workoutId, workoutExerciseId, allStudents)) {
                if (hasSets(tx, id)) continue
                tx.deleteFrom(SESSION_WORKOUT_EXERCISES).where(SESSION_WORKOUT_EXERCISES.ID.eq(id)).execute()
                renumber(tx, target, orderedIds(tx, target))
            }
        }
        return WorkoutEnvelope(load(access))
    }

    /** Egzersizi bir üste veya bir alta taşır; uçtaysa bir şey değişmez. */
    fun moveExercise(me: User, sessionId: UUID, workoutExerciseId: UUID, body: MoveExerciseRequest, studentId: UUID? = null, allStudents: Boolean = false): WorkoutEnvelope {
        val (access, workoutId) = requireExerciseEditor(me, sessionId, studentId)
        requireExerciseIn(workoutId, workoutExerciseId)
        val step = when (body.direction) {
            "up" -> -1
            "down" -> 1
            else -> throw badRequest("invalid_direction", "direction \"up\" veya \"down\" olmalı")
        }
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            for ((target, id) in targetsOf(tx, access, workoutId, workoutExerciseId, allStudents)) {
                val ids = orderedIds(tx, target).toMutableList()
                val i = ids.indexOf(id)
                val j = i + step
                if (j in ids.indices) {
                    ids[i] = ids[j].also { ids[j] = ids[i] }
                    renumber(tx, target, ids)
                }
            }
        }
        return WorkoutEnvelope(load(access))
    }

    fun detach(me: User, sessionId: UUID, studentId: UUID? = null): WorkoutEnvelope {
        val access = access(me, sessionId, studentId)
        if (!access.isTrainer) throw forbidden("Antrenmanı sadece hoca kaldırabilir")
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            deleteExisting(tx, sessionId, access.studentId)
            // Hoca bilerek kaldırdı: otomatik ekleme bu derste öğrenci için tekrar eklemez.
            tx.update(SESSION_PARTICIPANTS).set(SESSION_PARTICIPANTS.WORKOUT_AUTO_SKIPPED, true)
                .where(SESSION_PARTICIPANTS.SESSION_ID.eq(sessionId)).and(SESSION_PARTICIPANTS.STUDENT_ID.eq(access.studentId)).execute()
        }
        return WorkoutEnvelope(null)
    }

    /** Tek bir seti kaydeder; aynı set daha önce girildiyse üzerine yazar. */
    fun logSet(me: User, sessionId: UUID, workoutExerciseId: UUID, setIndex: Int, body: LogSetRequest, studentId: UUID? = null): WorkoutEnvelope {
        val access = access(me, sessionId, studentId)
        requireLoggable(access, me)
        if (setIndex !in 1..30) throw badRequest("invalid_set_index", "Set numarası 1 ile 30 arasında olmalı")
        val measureType = workoutExerciseMeasureType(access, workoutExerciseId)
        validateValues(body.reps, body.weightKg, body.seconds)
        when (measureType) {
            MeasureType.WEIGHT_REPS -> if (body.reps == null) throw badRequest("reps_required", "Tekrar sayısını girin")
            MeasureType.REPS -> if (body.reps == null) throw badRequest("reps_required", "Tekrar sayısını girin")
            MeasureType.TIME -> if (body.seconds == null) throw badRequest("seconds_required", "Süreyi saniye olarak girin")
        }
        val now = OffsetDateTime.now()
        dsl.insertInto(LOGGED_SETS)
            .set(LOGGED_SETS.ID, UUID.randomUUID())
            .set(LOGGED_SETS.WORKOUT_EXERCISE_ID, workoutExerciseId)
            .set(LOGGED_SETS.SET_INDEX, setIndex)
            .set(LOGGED_SETS.WEIGHT_KG, body.weightKg)
            .set(LOGGED_SETS.REPS, body.reps)
            .set(LOGGED_SETS.SECONDS, body.seconds)
            .set(LOGGED_SETS.LOGGED_BY, me.id)
            .set(LOGGED_SETS.LOGGED_AT, now)
            .onConflict(LOGGED_SETS.WORKOUT_EXERCISE_ID, LOGGED_SETS.SET_INDEX)
            .doUpdate()
            .set(LOGGED_SETS.WEIGHT_KG, body.weightKg)
            .set(LOGGED_SETS.REPS, body.reps)
            .set(LOGGED_SETS.SECONDS, body.seconds)
            .set(LOGGED_SETS.LOGGED_BY, me.id)
            .set(LOGGED_SETS.LOGGED_AT, now)
            .execute()
        flagStudentChange(access, me)
        return WorkoutEnvelope(load(access))
    }

    fun deleteSet(me: User, sessionId: UUID, workoutExerciseId: UUID, setIndex: Int, studentId: UUID? = null): WorkoutEnvelope {
        val access = access(me, sessionId, studentId)
        requireLoggable(access, me)
        workoutExerciseMeasureType(access, workoutExerciseId)
        val deleted = dsl.deleteFrom(LOGGED_SETS)
            .where(LOGGED_SETS.WORKOUT_EXERCISE_ID.eq(workoutExerciseId))
            .and(LOGGED_SETS.SET_INDEX.eq(setIndex))
            .execute()
        if (deleted > 0) flagStudentChange(access, me)
        return WorkoutEnvelope(load(access))
    }

    // ---- iç işler ----

    /** Hocanın gördüğünü işaretler: öğrencinin değiştirdiği setler uyarısı kalkar. */
    fun review(me: User, sessionId: UUID, studentId: UUID? = null): WorkoutEnvelope {
        val access = access(me, sessionId, studentId)
        if (!access.isTrainer) throw forbidden("Bunu sadece hoca işaretleyebilir")
        dsl.update(SESSION_WORKOUTS)
            .setNull(SESSION_WORKOUTS.STUDENT_CHANGED_AT)
            .where(SESSION_WORKOUTS.SESSION_ID.eq(sessionId))
            .and(SESSION_WORKOUTS.STUDENT_ID.eq(access.studentId))
            .execute()
        return WorkoutEnvelope(load(access))
    }

    /** "Haber ver" yetkisinde öğrencinin ilk değişikliği hocaya bildirilir; hoca görene kadar tekrarlanmaz. */
    private fun flagStudentChange(access: Access, me: User) {
        if (access.isTrainer || access.setPermission != SetPermission.NOTIFY) return
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val first = tx.update(SESSION_WORKOUTS)
                .set(SESSION_WORKOUTS.STUDENT_CHANGED_AT, clock.instant().atZone(zone).toOffsetDateTime())
                .where(SESSION_WORKOUTS.SESSION_ID.eq(access.session.id))
                .and(SESSION_WORKOUTS.STUDENT_ID.eq(access.studentId))
                .and(SESSION_WORKOUTS.STUDENT_CHANGED_AT.isNull)
                .execute() == 1
            if (first) {
                NotificationService.enqueue(
                    tx, access.session.trainerId, "Antrenman girildi: ${me.displayName}",
                    "Öğrencinin girdiği setlere bak.", sessionId = access.session.id,
                )
            }
        }
    }

    /** Öğrenci, ders gününden sonraki günün sonuna kadar değiştirebilir. */
    private fun studentDeadlinePassed(session: SessionsRecord): Boolean {
        val end = session.startsAt.atZoneSameInstant(zone).toLocalDate().plusDays(2).atStartOfDay(zone).toInstant()
        return !clock.instant().isBefore(end)
    }

    private fun logLock(access: Access): String? = when {
        access.session.status !in LOGGABLE || (!access.isTrainer && access.participantStatus in setOf("cancelled", "invited")) -> "status"
        // Olmamış ders için set girilemez; hazırlık için başlangıçtan biraz önce açılır.
        clock.instant().isBefore(access.session.startsAt.toInstant().minus(Duration.ofMinutes(EARLY_LOG_MINUTES))) -> "not_started"
        access.isTrainer -> null
        access.setPermission == SetPermission.DENY -> "denied"
        studentDeadlinePassed(access.session) -> "expired"
        else -> null
    }

    private data class Access(
        val session: SessionsRecord,
        /** Antrenmanı açılan katılımcı. */
        val studentId: UUID,
        val participantStatus: String,
        val isTrainer: Boolean,
        /** İsteyen öğrenciyse kendi yetkisi. */
        val setPermission: String? = null,
    )

    /**
     * Derse erişim: hoca veya katılımcı öğrenci. Bağlantı bittikten sonra hoca ders kaydını görebilir
     * ama antrenman ve set verisini göremez (öğrencinin verisi öğrenciye aittir).
     */
    private fun access(me: User, sessionId: UUID, studentId: UUID?): Access {
        val session = dsl.selectFrom(SESSIONS).where(SESSIONS.ID.eq(sessionId)).and(SESSIONS.CAPACITY.isNull).fetchOne()
            ?: throw notFound("Ders bulunamadı")
        val participants = dsl.select(
            SESSION_PARTICIPANTS.STUDENT_ID, SESSION_PARTICIPANTS.STATUS, RELATIONSHIPS.STATUS, RELATIONSHIPS.SET_PERMISSION,
        )
            .from(SESSION_PARTICIPANTS)
            .leftJoin(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(SESSION_PARTICIPANTS.RELATIONSHIP_ID))
            .where(SESSION_PARTICIPANTS.SESSION_ID.eq(sessionId))
            .orderBy(SESSION_PARTICIPANTS.STUDENT_ID)
            .fetch()
        val isTrainer = session.trainerId == me.id
        // Öğrenci her zaman kendi antrenmanını görür; hoca studentId ile seçer (verilmezse ilk katılan).
        val target = if (isTrainer) {
            if (studentId != null) {
                participants.firstOrNull { it.get(SESSION_PARTICIPANTS.STUDENT_ID) == studentId }
                    ?: throw notFound("Öğrenci bu derste yok")
            } else {
                participants.firstOrNull { it.get(SESSION_PARTICIPANTS.STATUS) != "cancelled" } ?: participants.firstOrNull()
            }
        } else {
            participants.firstOrNull { it.get(SESSION_PARTICIPANTS.STUDENT_ID) == me.id }
        } ?: throw notFound("Ders bulunamadı")
        val status = target.get(RELATIONSHIPS.STATUS)
        if (isTrainer && status != null && status != RelationshipStatus.ACTIVE) {
            throw forbidden("Bağlantı sona erdiği için bu dersin antrenman verisi görüntülenemez")
        }
        return Access(
            session,
            target.get(SESSION_PARTICIPANTS.STUDENT_ID),
            target.get(SESSION_PARTICIPANTS.STATUS),
            isTrainer,
            target.get(RELATIONSHIPS.SET_PERMISSION).takeUnless { isTrainer },
        )
    }

    private fun activeStudentIds(tx: DSLContext, sessionId: UUID): List<UUID> =
        tx.select(SESSION_PARTICIPANTS.STUDENT_ID).from(SESSION_PARTICIPANTS)
            .where(SESSION_PARTICIPANTS.SESSION_ID.eq(sessionId))
            .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
            .fetch(SESSION_PARTICIPANTS.STUDENT_ID)

    private fun requireExerciseEditor(me: User, sessionId: UUID, studentId: UUID?): kotlin.Pair<Access, UUID> {
        val access = access(me, sessionId, studentId)
        if (!access.isTrainer) throw forbidden("Antrenmanı sadece hoca düzenleyebilir")
        if (access.session.status !in ATTACHABLE) {
            throw conflict("not_editable", "İptal edilmiş veya reddedilmiş dersin antrenmanı düzenlenemez")
        }
        val workoutId = dsl.select(SESSION_WORKOUTS.ID).from(SESSION_WORKOUTS)
            .where(SESSION_WORKOUTS.SESSION_ID.eq(sessionId))
            .and(SESSION_WORKOUTS.STUDENT_ID.eq(access.studentId))
            .fetchOne(SESSION_WORKOUTS.ID) ?: throw notFound("Bu derste antrenman yok")
        return access to workoutId
    }

    /** Grup dersindeki diğer aktif katılımcıların antrenmanları. */
    private fun peerWorkouts(tx: DSLContext, access: Access, workoutId: UUID): List<UUID> =
        tx.select(SESSION_WORKOUTS.ID)
            .from(SESSION_WORKOUTS)
            .join(SESSION_PARTICIPANTS).on(
                SESSION_PARTICIPANTS.SESSION_ID.eq(SESSION_WORKOUTS.SESSION_ID)
                    .and(SESSION_PARTICIPANTS.STUDENT_ID.eq(SESSION_WORKOUTS.STUDENT_ID)),
            )
            .leftJoin(RELATIONSHIPS).on(RELATIONSHIPS.ID.eq(SESSION_PARTICIPANTS.RELATIONSHIP_ID))
            .where(SESSION_WORKOUTS.SESSION_ID.eq(access.session.id))
            .and(SESSION_WORKOUTS.ID.ne(workoutId))
            .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
            .and(RELATIONSHIPS.STATUS.isNull.or(RELATIONSHIPS.STATUS.eq(RelationshipStatus.ACTIVE)))
            .fetch(SESSION_WORKOUTS.ID)

    /**
     * Değişikliğin uygulanacağı (antrenman, egzersiz satırı) çiftleri. Herkese uygulanırken diğerlerinde aynı hareket
     * aranır (antrenmanda iki kez varsa sırasıyla eşlenir); o hareketi olmayan atlanır.
     */
    private fun targetsOf(
        tx: DSLContext, access: Access, workoutId: UUID, workoutExerciseId: UUID, allStudents: Boolean,
    ): List<kotlin.Pair<UUID, UUID>> {
        val own = listOf(workoutId to workoutExerciseId)
        if (!allStudents) return own
        val exerciseId = tx.select(SESSION_WORKOUT_EXERCISES.EXERCISE_ID).from(SESSION_WORKOUT_EXERCISES)
            .where(SESSION_WORKOUT_EXERCISES.ID.eq(workoutExerciseId))
            .fetchSingle(SESSION_WORKOUT_EXERCISES.EXERCISE_ID)
        fun same(id: UUID): List<UUID> = tx.select(SESSION_WORKOUT_EXERCISES.ID).from(SESSION_WORKOUT_EXERCISES)
            .where(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(id))
            .and(SESSION_WORKOUT_EXERCISES.EXERCISE_ID.eq(exerciseId))
            .orderBy(SESSION_WORKOUT_EXERCISES.POSITION, SESSION_WORKOUT_EXERCISES.ID)
            .fetch(SESSION_WORKOUT_EXERCISES.ID)
        val occurrence = same(workoutId).indexOf(workoutExerciseId)
        return own + peerWorkouts(tx, access, workoutId).mapNotNull { peer -> same(peer).getOrNull(occurrence)?.let { peer to it } }
    }

    private fun requireExerciseIn(workoutId: UUID, workoutExerciseId: UUID) {
        val found = dsl.fetchExists(
            dsl.selectFrom(SESSION_WORKOUT_EXERCISES)
                .where(SESSION_WORKOUT_EXERCISES.ID.eq(workoutExerciseId))
                .and(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(workoutId)),
        )
        if (!found) throw notFound("Egzersiz bu derste bulunamadı")
    }

    private fun validNotes(notes: String?): String? {
        val n = notes?.trim()?.ifEmpty { null }
        if ((n?.length ?: 0) > 500) throw badRequest("invalid_notes", "Egzersiz notu en fazla 500 karakter olabilir")
        return n
    }

    private fun orderedIds(tx: DSLContext, workoutId: UUID): List<UUID> =
        tx.select(SESSION_WORKOUT_EXERCISES.ID).from(SESSION_WORKOUT_EXERCISES)
            .where(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(workoutId))
            .orderBy(SESSION_WORKOUT_EXERCISES.POSITION, SESSION_WORKOUT_EXERCISES.ID)
            .fetch(SESSION_WORKOUT_EXERCISES.ID)

    private fun renumber(tx: DSLContext, workoutId: UUID, ids: List<UUID>) {
        ids.forEachIndexed { i, id ->
            tx.update(SESSION_WORKOUT_EXERCISES)
                .set(SESSION_WORKOUT_EXERCISES.POSITION, i + 1)
                .where(SESSION_WORKOUT_EXERCISES.ID.eq(id)).and(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(workoutId))
                .execute()
        }
    }

    private fun requireLoggable(access: Access, me: User) {
        when (logLock(access)) {
            "status" -> throw conflict("not_loggable", "Set sadece planlanmış veya tamamlanmış derslere girilebilir")
            "not_started" -> throw conflict("not_started", "Set, ders başlayınca girilebilir")
            "denied" -> throw forbidden("Bu öğrencide set girişini sadece hoca yapabilir")
            "expired" -> throw conflict("log_expired", "Süre doldu: setleri artık sadece hocan değiştirebilir")
        }
    }

    private fun hasSets(tx: DSLContext, workoutExerciseId: UUID): Boolean =
        tx.fetchExists(tx.selectFrom(LOGGED_SETS).where(LOGGED_SETS.WORKOUT_EXERCISE_ID.eq(workoutExerciseId)))

    private fun measureTypeOf(tx: DSLContext, workoutExerciseId: UUID): String =
        tx.select(EFFECTIVE_MEASURE).from(SESSION_WORKOUT_EXERCISES)
            .join(EXERCISES).on(EXERCISES.ID.eq(SESSION_WORKOUT_EXERCISES.EXERCISE_ID))
            .where(SESSION_WORKOUT_EXERCISES.ID.eq(workoutExerciseId))
            .fetchSingle(EFFECTIVE_MEASURE)!!

    private fun workoutExerciseMeasureType(access: Access, workoutExerciseId: UUID): String =
        dsl.select(EFFECTIVE_MEASURE)
            .from(SESSION_WORKOUT_EXERCISES)
            .join(SESSION_WORKOUTS).on(SESSION_WORKOUTS.ID.eq(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID))
            .join(EXERCISES).on(EXERCISES.ID.eq(SESSION_WORKOUT_EXERCISES.EXERCISE_ID))
            .where(SESSION_WORKOUT_EXERCISES.ID.eq(workoutExerciseId))
            .and(SESSION_WORKOUTS.SESSION_ID.eq(access.session.id))
            .and(SESSION_WORKOUTS.STUDENT_ID.eq(access.studentId))
            .fetchOne(EFFECTIVE_MEASURE) ?: throw notFound("Egzersiz bu derste bulunamadı")

    private fun hasLogs(tx: DSLContext, sessionId: UUID, studentId: UUID): Boolean =
        tx.fetchExists(
            DSL.selectOne().from(LOGGED_SETS)
                .join(SESSION_WORKOUT_EXERCISES).on(SESSION_WORKOUT_EXERCISES.ID.eq(LOGGED_SETS.WORKOUT_EXERCISE_ID))
                .join(SESSION_WORKOUTS).on(SESSION_WORKOUTS.ID.eq(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID))
                .where(SESSION_WORKOUTS.SESSION_ID.eq(sessionId))
                .and(SESSION_WORKOUTS.STUDENT_ID.eq(studentId)),
        )

    private fun deleteExisting(tx: DSLContext, sessionId: UUID, studentId: UUID) {
        if (hasLogs(tx, sessionId, studentId)) {
            throw conflict("has_logged_sets", "Bu derse set girilmiş, antrenman değiştirilemez veya kaldırılamaz")
        }
        tx.deleteFrom(SESSION_WORKOUTS)
            .where(SESSION_WORKOUTS.SESSION_ID.eq(sessionId))
            .and(SESSION_WORKOUTS.STUDENT_ID.eq(studentId))
            .execute()
    }

    private fun load(access: Access): WorkoutView? {
        val workout = dsl.selectFrom(SESSION_WORKOUTS)
            .where(SESSION_WORKOUTS.SESSION_ID.eq(access.session.id))
            .and(SESSION_WORKOUTS.STUDENT_ID.eq(access.studentId))
            .fetchOne() ?: return null
        val rows = dsl.select(SESSION_WORKOUT_EXERCISES.asterisk(), EXERCISES.asterisk())
            .from(SESSION_WORKOUT_EXERCISES)
            .join(EXERCISES).on(EXERCISES.ID.eq(SESSION_WORKOUT_EXERCISES.EXERCISE_ID))
            .where(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID.eq(workout.id))
            .orderBy(SESSION_WORKOUT_EXERCISES.POSITION)
            .fetch()
        val ids = rows.map { it.get(SESSION_WORKOUT_EXERCISES.ID) }
        val logged = dsl.selectFrom(LOGGED_SETS)
            .where(LOGGED_SETS.WORKOUT_EXERCISE_ID.`in`(ids))
            .orderBy(LOGGED_SETS.SET_INDEX)
            .fetch()
            .groupBy { it.workoutExerciseId }
        val previous = previousPerformance(access, rows.map { it.get(SESSION_WORKOUT_EXERCISES.EXERCISE_ID) }.toSet())

        return WorkoutView(
            id = workout.id,
            sessionId = workout.sessionId,
            studentId = workout.studentId,
            name = workout.name,
            canEditPlan = access.isTrainer && logged.isEmpty() && access.session.status in ATTACHABLE,
            canEditExercises = access.isTrainer && access.session.status in ATTACHABLE,
            canLog = logLock(access) == null,
            logLock = logLock(access),
            studentChanged = access.isTrainer && workout.studentChangedAt != null,
            autoAssigned = workout.autoAssigned,
            exercises = rows.map { r ->
                val e = r.into(SESSION_WORKOUT_EXERCISES)
                val exercise = r.into(EXERCISES).toView(e.measureType)
                WorkoutExerciseView(
                    id = e.id,
                    exercise = exercise,
                    position = e.position,
                    sets = e.setsCount,
                    targetReps = e.targetReps,
                    targetWeightKg = e.targetWeightKg,
                    targetSeconds = e.targetSeconds,
                    notes = e.notes,
                    loggedSets = logged[e.id].orEmpty().map { it.toView(access) },
                    previous = previous[e.exerciseId to exercise.measureType],
                )
            },
        )
    }

    /** Her egzersiz ve ölçü türü için öğrencinin bu dersten önceki en son dersindeki setler (süreli squat, tekrarlıyla karışmaz). */
    private fun previousPerformance(access: Access, exerciseIds: Set<UUID>): Map<kotlin.Pair<UUID, String>, PreviousPerformance> {
        val studentId = access.studentId
        if (exerciseIds.isEmpty()) return emptyMap()
        val rows = dsl.select(SESSION_WORKOUT_EXERCISES.EXERCISE_ID, EFFECTIVE_MEASURE, SESSIONS.ID, SESSIONS.STARTS_AT, LOGGED_SETS.asterisk())
            .from(LOGGED_SETS)
            .join(SESSION_WORKOUT_EXERCISES).on(SESSION_WORKOUT_EXERCISES.ID.eq(LOGGED_SETS.WORKOUT_EXERCISE_ID))
            .join(EXERCISES).on(EXERCISES.ID.eq(SESSION_WORKOUT_EXERCISES.EXERCISE_ID))
            .join(SESSION_WORKOUTS).on(SESSION_WORKOUTS.ID.eq(SESSION_WORKOUT_EXERCISES.SESSION_WORKOUT_ID))
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_WORKOUTS.SESSION_ID))
            .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .where(SESSION_PARTICIPANTS.STUDENT_ID.eq(studentId))
            .and(SESSION_WORKOUTS.STUDENT_ID.eq(studentId))
            .and(SESSION_WORKOUT_EXERCISES.EXERCISE_ID.`in`(exerciseIds))
            .and(SESSIONS.STARTS_AT.lt(access.session.startsAt))
            .and(SESSIONS.ID.ne(access.session.id))
            .orderBy(SESSIONS.STARTS_AT.desc(), LOGGED_SETS.SET_INDEX)
            .limit(1000)
            .fetch()
        return rows.groupBy { it.get(SESSION_WORKOUT_EXERCISES.EXERCISE_ID) to it.get(EFFECTIVE_MEASURE) }.mapValues { (_, list) ->
            val latestSession = list.first().get(SESSIONS.ID)
            val sameSession = list.filter { it.get(SESSIONS.ID) == latestSession }
            PreviousPerformance(
                sessionStartsAt = sameSession.first().get(SESSIONS.STARTS_AT).atZoneSameInstant(zone).toOffsetDateTime(),
                sets = sameSession.map { it.into(LOGGED_SETS).toView(access) },
            )
        }
    }

    private fun app.pt.db.generated.tables.records.LoggedSetsRecord.toView(access: Access) = LoggedSetView(
        setIndex, weightKg, reps, seconds, loggedAt.atZoneSameInstant(zone).toOffsetDateTime(),
        byStudent = access.isTrainer && loggedBy != access.session.trainerId,
    )

    companion object {
        /** Satırda geçerli tür: satırdaki seçim, yoksa egzersizin kendi türü. */
        internal val EFFECTIVE_MEASURE = DSL.coalesce(SESSION_WORKOUT_EXERCISES.MEASURE_TYPE, EXERCISES.MEASURE_TYPE).`as`("effective_measure")
        private val ATTACHABLE = setOf(SessionStatus.REQUESTED, SessionStatus.SCHEDULED, SessionStatus.COMPLETED)
        private val LOGGABLE = setOf(SessionStatus.SCHEDULED, SessionStatus.COMPLETED)
        /** Set girişi, ders başlamadan bu kadar dakika önce açılır. */
        private const val EARLY_LOG_MINUTES = 15L

        /** Otomatik antrenman, dersin başlamasına bu kadar saat kala eklenir. */
        private const val AUTO_ATTACH_HOURS = 24L
        private const val MAX_EXERCISES = 40
    }
}
