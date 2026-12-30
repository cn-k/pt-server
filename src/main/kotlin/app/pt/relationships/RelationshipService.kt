package app.pt.relationships

import app.pt.programs.SetPermission
import app.pt.db.generated.Tables.SESSION_WORKOUTS
import app.pt.programs.ProgramAssignmentView
import app.pt.programs.ProgramHistory
import app.pt.programs.ProgramView
import app.pt.measurements.MeasurementPolicy
import app.pt.api.SqlState
import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.api.sqlStateOrNull
import app.pt.api.tooManyRequests
import app.pt.credits.CreditService
import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.PARQ_RESPONSES
import app.pt.db.generated.Tables.PROGRAMS
import app.pt.db.generated.Tables.PROGRAM_DAYS
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.RELATIONSHIP_REQUEST_ATTEMPTS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.db.generated.Tables.SESSION_SERIES
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.RelationshipsRecord
import app.pt.gyms.GymLinks
import app.pt.gyms.GymPackages
import app.pt.gyms.GymRef
import app.pt.users.ContactProfile
import app.pt.users.User
import app.pt.users.requireCanInvite
import app.pt.users.UserRef
import app.pt.users.UserService
import app.pt.users.toContactProfile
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
    /** Hoca paket kullanıyor: paketsiz öğrenci de "hak yok" sayılır. */
    val trainerUsesPackages: Boolean,
    /**
     * Hocanın bu öğrenciye atadığı program; yoksa veya arşivlendiyse null.
     * Öğrenci programı sadece çalışma sürerken görür.
     */
    val assignedProgram: ProgramRef?,
    /** Hoca programın ayrıntılarını öğrenciye gösteriyor mu (GET /api/relationships/{id}/program). */
    val programShared: Boolean,
    /** Hoca, öğrencinin kendi dolu/boş saatlerini görmesine izin veriyor mu (GET /api/relationships/{id}/busy). */
    val calendarShared: Boolean,
    /** Hoca, ölçüm ekranındaki renkli değerlendirmeyi öğrencinin de görmesine izin veriyor mu. */
    val measurementEvalShared: Boolean,
    /** Öğrenci kendi eklediği antrenmanları bu hocaya gösteriyor mu; öğrenci değiştirir. */
    val personalShared: Boolean,
    /** Bu kullanıcı bu bağlantıda ölçüm ekleyebilir mi ([MeasurementPolicy]). */
    val canAddMeasurement: Boolean,
    /** Sadece aktif bağlantıda hocaya: öğrencinin henüz görmediği bir sağlık formu var. */
    val parqReviewNeeded: Boolean = false,
    /** Sadece aktif bağlantıda hocaya: öğrenci sağlık formunu henüz hiç doldurmamış. */
    val parqMissing: Boolean = false,
    /** Sadece aktif bağlantıda hocaya: öğrenci sağlık verileri için açık rıza verdi mi; diğer durumlarda null. */
    val studentHealthConsent: Boolean? = null,
    /** Öğrencinin set girme yetkisi: "allow", "notify" (hocaya haber verilir) veya "deny". */
    val setPermission: String = SetPermission.ALLOW,
    /** Sadece aktif bağlantıda hocaya: öğrencinin set değiştirdiği, görülmemiş dersler; en yenisi ilk. */
    val unseenWorkoutSessionIds: List<UUID> = emptyList(),
    /** Aktif çalışmanın dersleri, paketi ve ücreti bu salonun yönetimine görünür; görünmüyorsa null. */
    val gym: GymRef? = null,
    /** Sadece hocaya: "Özel öğrencim" seçili, hiçbir salona görünmez. */
    val gymPrivate: Boolean = false,
    /** Sadece aktif bağlantıda hocaya: öğrenciyle ortak salonları; hangisine görüneceğini seçebilir. */
    val sharedGyms: List<GymRef> = emptyList(),
)

/** private: true ise hiçbir salona görünmez. false ise `gymId` (ortak salonlardan biri; boşsa ilki). */
data class RelationshipGymRequest(val private: Boolean?, val gymId: UUID? = null)

/** Atanmış programın adı ve günlerinin adları; ayrıntılar (egzersizler) paylaşım iznine bağlı. */
data class ProgramRef(val id: UUID, val name: String, val dayNames: List<String> = emptyList())

data class AssignProgramRequest(val programId: UUID?)

data class ProgramSharingRequest(val shared: Boolean?)

data class CalendarSharingRequest(val shared: Boolean?)

data class MeasurementEvaluationRequest(val shared: Boolean?)

data class PersonalSharingRequest(val shared: Boolean?)

data class SetPermissionRequest(val permission: String?)

/**
 * Bağlantılar tek yönlüdür: sadece hoca öğrenci ekler. counterpartRole verilmezse "student" kabul edilir;
 * "trainer" (öğrencinin hocaya istek atması) artık reddedilir.
 */
data class CreateRelationshipRequest(val email: String?, val counterpartRole: String?)

data class RespondRequest(val accept: Boolean?)

/** E-postayla isteğin yanıtı her durumda aynıdır; hedef hesabın var olup olmadığı anlaşılmaz. */
data class EmailRequestResult(val message: String = EMAIL_REQUEST_MESSAGE)

const val EMAIL_REQUEST_MESSAGE =
    "Bu adres e-postayla bağlantı isteği kabul ediyorsa isteğin iletildi. Kabul edilirse bağlantılarında görünür."

/** Bir kullanıcının 24 saatte gönderebileceği e-postayla istek sayısı (hedef kayıtlı olsun olmasın). */
const val MAX_EMAIL_REQUESTS_PER_DAY = 10

class RelationshipService(
    private val dsl: DSLContext,
    private val users: UserService,
    private val credits: CreditService,
) {
    fun list(me: User): List<RelationshipView> {
        val trainer = USERS.`as`("trainer")
        val student = USERS.`as`("student")
        val rows = dsl.select(RELATIONSHIPS.asterisk(), trainer.DISPLAY_NAME, trainer.EMAIL, student.DISPLAY_NAME, student.EMAIL, PROGRAMS.ID, PROGRAMS.NAME)
            .from(RELATIONSHIPS)
            .join(trainer).on(trainer.ID.eq(RELATIONSHIPS.TRAINER_ID))
            .join(student).on(student.ID.eq(RELATIONSHIPS.STUDENT_ID))
            .leftJoin(PROGRAMS).on(PROGRAMS.ID.eq(RELATIONSHIPS.ASSIGNED_PROGRAM_ID)).and(PROGRAMS.ARCHIVED.isFalse)
            .where(RELATIONSHIPS.TRAINER_ID.eq(me.id).or(RELATIONSHIPS.STUDENT_ID.eq(me.id)))
            // Gönderdiğim bekleyen veya reddedilen istekler bana gösterilmez: aksi hâlde e-postayla gönderilen
            // isteğin listede belirip belirmemesinden hedef hesabın varlığı ve ayarı anlaşılırdı.
            .andNot(
                RELATIONSHIPS.INITIATED_BY.eq(me.id)
                    .and(RELATIONSHIPS.STATUS.`in`(RelationshipStatus.PENDING, RelationshipStatus.REJECTED)),
            )
            .orderBy(RELATIONSHIPS.CREATED_AT.desc())
            .fetch()
        val remaining = credits.remainingByRelationship(rows.map { it.get(RELATIONSHIPS.ID) })
        val usingPackages = credits.relationshipsUsingPackages(dsl, rows.map { it.get(RELATIONSHIPS.ID) })
        val programIds = rows.mapNotNull { it.get(PROGRAMS.ID) }.distinct()
        val dayNames = if (programIds.isEmpty()) {
            emptyMap()
        } else {
            dsl.select(PROGRAM_DAYS.PROGRAM_ID, PROGRAM_DAYS.NAME)
                .from(PROGRAM_DAYS)
                .where(PROGRAM_DAYS.PROGRAM_ID.`in`(programIds))
                .orderBy(PROGRAM_DAYS.POSITION)
                .fetch()
                .groupBy({ it.value1() }, { it.value2() })
        }
        val myStudents = rows.map { it.into(RELATIONSHIPS) }
            .filter { it.trainerId == me.id && it.status == RelationshipStatus.ACTIVE }
            .map { it.studentId }
        val consented: Set<UUID> = dsl.select(USERS.ID)
            .from(USERS)
            .where(USERS.ID.`in`(myStudents))
            .and(USERS.HEALTH_CONSENT_AT.isNotNull)
            .fetch { it.value1()!! }
            .toSet()
        val latestParq: Map<UUID, UUID> = dsl.select(PARQ_RESPONSES.USER_ID, PARQ_RESPONSES.ID)
            .from(PARQ_RESPONSES)
            .where(PARQ_RESPONSES.USER_ID.`in`(myStudents))
            .orderBy(PARQ_RESPONSES.CREATED_AT)
            .fetch()
            .associate { it.value1() to it.value2() }
        val unseen: Map<UUID, List<UUID>> = dsl.select(SESSION_PARTICIPANTS.RELATIONSHIP_ID, SESSIONS.ID)
            .from(SESSION_WORKOUTS)
            .join(SESSIONS).on(SESSIONS.ID.eq(SESSION_WORKOUTS.SESSION_ID))
            .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
            .where(SESSIONS.TRAINER_ID.eq(me.id))
            .and(SESSION_WORKOUTS.STUDENT_ID.eq(SESSION_PARTICIPANTS.STUDENT_ID))
            .and(SESSION_WORKOUTS.STUDENT_CHANGED_AT.isNotNull)
            .orderBy(SESSIONS.STARTS_AT.desc())
            .fetch()
            .groupBy({ it.value1()!! }, { it.value2()!! })
        val gymNames = dsl.select(GYMS.ID, GYMS.NAME).from(GYMS)
            .where(GYMS.ID.`in`(rows.mapNotNull { it.get(RELATIONSHIPS.GYM_ID) }.distinct()))
            .fetchMap(GYMS.ID, GYMS.NAME)
        val sharedGyms = GymLinks.sharedGyms(
            dsl,
            rows.map { it.into(RELATIONSHIPS) }.filter { it.trainerId == me.id && it.status == RelationshipStatus.ACTIVE }.map { it.id },
        )
        return rows.map { r ->
            val rel = r.into(RELATIONSHIPS)
            // E-posta, bağlantı bittikten sonra karşı tarafa gösterilmez.
            val showEmail = rel.status == RelationshipStatus.ACTIVE || rel.status == RelationshipStatus.PENDING
            toView(
                rel,
                me,
                UserRef(rel.trainerId, r.get(trainer.DISPLAY_NAME), r.get(trainer.EMAIL).takeIf { showEmail }),
                UserRef(rel.studentId, r.get(student.DISPLAY_NAME), r.get(student.EMAIL).takeIf { showEmail }),
                remaining[rel.id],
                rel.id in usingPackages,
                // Öğrenci, çalışma bitince atanmış programı (adını da) görmez.
                r.get(PROGRAMS.ID)
                    ?.takeIf { rel.trainerId == me.id || rel.status == RelationshipStatus.ACTIVE }
                    ?.let { ProgramRef(it, r.get(PROGRAMS.NAME), dayNames[it].orEmpty()) },
                parqReviewNeeded = rel.trainerId == me.id && rel.status == RelationshipStatus.ACTIVE &&
                    latestParq[rel.studentId]?.let { it != rel.parqReviewedId } == true,
                parqMissing = rel.trainerId == me.id && rel.status == RelationshipStatus.ACTIVE && rel.studentId !in latestParq,
                studentHealthConsent = (rel.studentId in consented)
                    .takeIf { rel.trainerId == me.id && rel.status == RelationshipStatus.ACTIVE },
                unseenWorkoutSessionIds = unseen[rel.id].orEmpty()
                    .takeIf { rel.trainerId == me.id && rel.status == RelationshipStatus.ACTIVE }.orEmpty(),
                gym = rel.gymId?.takeIf { rel.status == RelationshipStatus.ACTIVE }?.let { GymRef(it, gymNames.getValue(it)) },
                sharedGyms = sharedGyms[rel.id].orEmpty(),
            )
        }
    }

    fun get(me: User, id: UUID): RelationshipView =
        list(me).firstOrNull { it.id == id } ?: throw notFound("İlişki bulunamadı")

    /**
     * E-postayla bağlantı isteği. Yanıt, hedef hesap yokken, ayarı kapalıyken, zaten bağlantı varken ve istek
     * iletildiğinde aynıdır. İstek sadece hedef `acceptsEmailRequests` açıksa ve e-postası doğrulanmışsa oluşturulur.
     */
    fun request(me: User, body: CreateRelationshipRequest): EmailRequestResult {
        val email = body.email?.trim()?.lowercase()?.takeIf { it.contains("@") }
            ?: throw badRequest("invalid_email", "Geçerli bir e-posta girin")
        if (email == me.email?.lowercase()) throw badRequest("self_relationship", "Kendinizi ekleyemezsiniz")
        when (body.counterpartRole ?: "student") {
            "student" -> Unit
            "trainer" -> throw badRequest("trainer_request_not_allowed", "Bağlantıyı hoca kurar. Hocanızdan davet kodu isteyin.")
            else -> throw badRequest("invalid_role", "counterpartRole 'student' olmalı")
        }
        requireCanInvite(me)

        val since = OffsetDateTime.now().minusHours(24)
        val recent = dsl.fetchCount(
            RELATIONSHIP_REQUEST_ATTEMPTS,
            RELATIONSHIP_REQUEST_ATTEMPTS.REQUESTER_ID.eq(me.id).and(RELATIONSHIP_REQUEST_ATTEMPTS.CREATED_AT.gt(since)),
        )
        if (recent >= MAX_EMAIL_REQUESTS_PER_DAY) {
            throw tooManyRequests("too_many_requests", "Bugün çok fazla istek gönderdiniz. Yarın tekrar deneyin veya davet linkini paylaşın.")
        }
        dsl.insertInto(RELATIONSHIP_REQUEST_ATTEMPTS)
            .set(RELATIONSHIP_REQUEST_ATTEMPTS.ID, UUID.randomUUID())
            .set(RELATIONSHIP_REQUEST_ATTEMPTS.REQUESTER_ID, me.id)
            .execute()

        val other = users.findByEmail(email)?.takeIf { it.acceptsEmailRequests && it.emailVerified && it.id != me.id }
            ?: return EmailRequestResult()
        // Yönetici öğrenci olamaz; yanıt yine aynıdır.
        if (GymLinks.isManager(dsl, other.id)) return EmailRequestResult()
        val (trainerId, studentId) = me.id to other.id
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
            // Zaten bekleyen veya aktif bağlantı varsa da aynı yanıt döner.
            if (e.sqlStateOrNull() == SqlState.UNIQUE_VIOLATION) return EmailRequestResult()
            throw e
        }
        return EmailRequestResult()
    }

    fun respond(me: User, id: UUID, body: RespondRequest): RelationshipView {
        val accept = body.accept ?: throw badRequest("invalid_body", "accept alanı gerekli")
        val rel = loadForParty(me, id)
        if (rel.status != RelationshipStatus.PENDING) throw conflict("not_pending", "Bu istek artık beklemede değil")
        if (rel.initiatedBy == me.id) throw forbidden("Kendi gönderdiğiniz isteği yanıtlayamazsınız")

        val resultId = dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            GymLinks.lock(tx)
            if (accept) GymLinks.requireCanBeStudent(tx, rel.studentId)
            // Aynı hocayla daha önce çalışılmışsa eski kayıt yeniden açılır, bekleyen istek kaydı silinir.
            val previous = if (accept) endedFor(tx, rel.trainerId, rel.studentId) else null
            val resultId = if (previous != null) {
                tx.deleteFrom(RELATIONSHIPS).where(RELATIONSHIPS.ID.eq(id)).execute()
                reactivate(tx, previous)
                previous.id
            } else {
                tx.update(RELATIONSHIPS)
                    .set(RELATIONSHIPS.STATUS, if (accept) RelationshipStatus.ACTIVE else RelationshipStatus.REJECTED)
                    .set(RELATIONSHIPS.STARTED_AT, if (accept) OffsetDateTime.now() else null)
                    .where(RELATIONSHIPS.ID.eq(id))
                    .execute()
                id
            }
            GymLinks.linkRelationship(tx, resultId, OffsetDateTime.now())
            resultId
        }
        return get(me, resultId)
    }

    /** Aynı hoca-öğrenci çiftinin en son biten bağlantısı (yeniden açmak için). */
    fun endedFor(tx: DSLContext, trainerId: UUID, studentId: UUID): RelationshipsRecord? =
        tx.selectFrom(RELATIONSHIPS)
            .where(RELATIONSHIPS.TRAINER_ID.eq(trainerId))
            .and(RELATIONSHIPS.STUDENT_ID.eq(studentId))
            .and(RELATIONSHIPS.STATUS.eq(RelationshipStatus.ENDED))
            .orderBy(RELATIONSHIPS.ENDED_AT.desc().nullsLast())
            .limit(1)
            .forUpdate()
            .fetchOne()

    /**
     * Biten bağlantıyı yeniden aktif eder: kalan haklar, geçmiş dersler, ölçümler, gelişim ve atanmış program
     * aynen geri gelir. İlk başlangıç tarihi korunur.
     */
    fun reactivate(tx: DSLContext, rel: RelationshipsRecord) {
        tx.update(RELATIONSHIPS)
            .set(RELATIONSHIPS.STATUS, RelationshipStatus.ACTIVE)
            .set(RELATIONSHIPS.ENDED_AT, null as OffsetDateTime?)
            .set(RELATIONSHIPS.STARTED_AT, rel.startedAt ?: OffsetDateTime.now())
            .where(RELATIONSHIPS.ID.eq(rel.id))
            .execute()
    }

    /**
     * İlişkiyi bitirir. Geçmiş dersler olduğu gibi kalır (eski hoca etiketiyle görünür);
     * gelecekteki bekleyen ve planlı dersler iptal edilir, tekrarlayan seriler sonlandırılır.
     */
    fun end(me: User, id: UUID): RelationshipView {
        val rel = loadForParty(me, id)
        if (rel.status != RelationshipStatus.ACTIVE) throw conflict("not_active", "Sadece aktif bağlantı sonlandırılabilir")
        dsl.transaction { cfg -> endInTx(cfg.dsl(), id, me.id) }
        return get(me, id)
    }

    /**
     * Hesap silinirken: kişinin aktif bağlantıları biter (gelecek dersler iptal, haklar iade),
     * bekleyen istekleri silinir. Geçmiş dersler ve paketler karşı tarafta kalır.
     */
    fun endAllForDeletion(tx: DSLContext, userId: UUID) {
        tx.select(RELATIONSHIPS.ID).from(RELATIONSHIPS)
            .where(RELATIONSHIPS.TRAINER_ID.eq(userId).or(RELATIONSHIPS.STUDENT_ID.eq(userId)))
            .and(RELATIONSHIPS.STATUS.eq(RelationshipStatus.ACTIVE))
            .fetch(RELATIONSHIPS.ID)
            .forEach { endInTx(tx, it, userId) }
        tx.deleteFrom(RELATIONSHIPS)
            .where(RELATIONSHIPS.TRAINER_ID.eq(userId).or(RELATIONSHIPS.STUDENT_ID.eq(userId)))
            .and(RELATIONSHIPS.STATUS.eq(RelationshipStatus.PENDING))
            .execute()
    }

    private fun endInTx(tx: DSLContext, id: UUID, byUserId: UUID) {
        val now = OffsetDateTime.now()
        run {
            tx.update(RELATIONSHIPS)
                .set(RELATIONSHIPS.STATUS, RelationshipStatus.ENDED)
                .set(RELATIONSHIPS.ENDED_AT, now)
                .where(RELATIONSHIPS.ID.eq(id))
                .execute()
            ProgramHistory.close(tx, id, now)

            val upcoming = tx.select(SESSIONS.ID)
                .from(SESSIONS)
                .join(SESSION_PARTICIPANTS).on(SESSION_PARTICIPANTS.SESSION_ID.eq(SESSIONS.ID))
                .where(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(id))
                .and(SESSIONS.STARTS_AT.gt(now))
                .and(SESSIONS.STATUS.`in`("requested", "scheduled"))
                .fetch(SESSIONS.ID)
            // Grup dersi iptal edilmez; sadece bağlantısı biten öğrenci dersten çıkar.
            val groupIds = upcoming.filter { tx.fetchCount(SESSION_PARTICIPANTS, SESSION_PARTICIPANTS.SESSION_ID.eq(it)) > 1 }
            for (sessionId in groupIds) {
                val studentId = tx.update(SESSION_PARTICIPANTS)
                    .set(SESSION_PARTICIPANTS.STATUS, "cancelled")
                    .set(SESSION_PARTICIPANTS.CANCELLED_BY, byUserId)
                    .where(SESSION_PARTICIPANTS.SESSION_ID.eq(sessionId))
                    .and(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(id))
                    .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
                    .returning(SESSION_PARTICIPANTS.STUDENT_ID)
                    .fetchOne()?.studentId ?: continue
                credits.onCancelled(tx, listOf(sessionId), cancelledBy = byUserId, burnAllowed = false, only = studentId)
                val anyoneLeft = tx.fetchExists(
                    SESSION_PARTICIPANTS,
                    SESSION_PARTICIPANTS.SESSION_ID.eq(sessionId).and(SESSION_PARTICIPANTS.STATUS.ne("cancelled")),
                )
                if (!anyoneLeft) {
                    tx.update(SESSIONS)
                        .set(SESSIONS.STATUS, "cancelled")
                        .set(SESSIONS.CANCELLED_BY, byUserId)
                        .set(SESSIONS.UPDATED_AT, now)
                        .where(SESSIONS.ID.eq(sessionId))
                        .execute()
                }
            }
            val futureSessionIds = upcoming - groupIds.toSet()
            if (futureSessionIds.isNotEmpty()) {
                tx.update(SESSIONS)
                    .set(SESSIONS.STATUS, "cancelled")
                    .set(SESSIONS.CANCELLED_BY, byUserId)
                    .set(SESSIONS.CANCEL_REASON, "Bağlantı sonlandırıldı")
                    .set(SESSIONS.UPDATED_AT, now)
                    .where(SESSIONS.ID.`in`(futureSessionIds))
                    .execute()
                tx.update(SESSION_PARTICIPANTS)
                    .set(SESSION_PARTICIPANTS.STATUS, "cancelled")
                    .where(SESSION_PARTICIPANTS.SESSION_ID.`in`(futureSessionIds))
                    .execute()
                // Bağlantı bitince gelecekteki derslerin hakları her durumda iade edilir.
                credits.onCancelled(tx, futureSessionIds, cancelledBy = byUserId, burnAllowed = false)
            }
            tx.update(SESSION_SERIES)
                .set(SESSION_SERIES.STATUS, "ended")
                .where(SESSION_SERIES.RELATIONSHIP_ID.eq(id))
                .and(SESSION_SERIES.STATUS.`in`("requested", "active"))
                .execute()
        }
    }

    /** Hoca, aktif bağlantıdaki öğrenciye kendi programlarından birini atar; `programId` null ise atamayı kaldırır. */
    fun assignProgram(me: User, id: UUID, body: AssignProgramRequest): RelationshipView {
        val rel = loadForParty(me, id)
        if (rel.trainerId != me.id) throw forbidden("Sadece hoca program atayabilir")
        if (rel.status != RelationshipStatus.ACTIVE) throw conflict("not_active", "Bu bağlantı aktif değil")
        val programId = body.programId
        if (programId != null) {
            val owned = dsl.fetchExists(
                dsl.selectFrom(PROGRAMS)
                    .where(PROGRAMS.ID.eq(programId))
                    .and(PROGRAMS.TRAINER_ID.eq(me.id))
                    .and(PROGRAMS.ARCHIVED.isFalse),
            )
            if (!owned) throw notFound("Program bulunamadı")
        }
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            // Kilit: aynı anda iki atama iki açık kayıt bırakmasın.
            val current = tx.select(RELATIONSHIPS.ASSIGNED_PROGRAM_ID).from(RELATIONSHIPS)
                .where(RELATIONSHIPS.ID.eq(id)).forUpdate()
                .fetchSingle().value1()
            if (current == programId) return@transaction
            val now = OffsetDateTime.now()
            ProgramHistory.close(tx, id, now)
            if (programId != null) {
                tx.update(RELATIONSHIPS)
                    .set(RELATIONSHIPS.ASSIGNED_PROGRAM_ID, programId)
                    .where(RELATIONSHIPS.ID.eq(id))
                    .execute()
                ProgramHistory.open(tx, id, programId, now)
            }
        }
        return get(me, id)
    }

    /** Hoca, atanmış programın ayrıntılarını öğrenciye gösterir veya gizler. */
    fun setProgramSharing(me: User, id: UUID, body: ProgramSharingRequest): RelationshipView {
        val shared = body.shared ?: throw badRequest("invalid_shared", "shared alanı gerekli")
        val rel = loadForParty(me, id)
        if (rel.trainerId != me.id) throw forbidden("Sadece hoca program paylaşımını değiştirebilir")
        if (rel.status != RelationshipStatus.ACTIVE) throw conflict("not_active", "Bu bağlantı aktif değil")
        dsl.update(RELATIONSHIPS)
            .set(RELATIONSHIPS.PROGRAM_SHARED, shared)
            .where(RELATIONSHIPS.ID.eq(id))
            .execute()
        return get(me, id)
    }

    /** Hoca, öğrencinin kendi dolu/boş saatlerini görmesine izin verir veya kapatır. */
    fun setCalendarSharing(me: User, id: UUID, body: CalendarSharingRequest): RelationshipView {
        val shared = body.shared ?: throw badRequest("invalid_shared", "shared alanı gerekli")
        val rel = loadForParty(me, id)
        if (rel.trainerId != me.id) throw forbidden("Sadece hoca takvim paylaşımını değiştirebilir")
        if (rel.status != RelationshipStatus.ACTIVE) throw conflict("not_active", "Bu bağlantı aktif değil")
        dsl.update(RELATIONSHIPS)
            .set(RELATIONSHIPS.CALENDAR_SHARED, shared)
            .where(RELATIONSHIPS.ID.eq(id))
            .execute()
        return get(me, id)
    }

    /** Öğrenci, kendi eklediği antrenmanları bu hocaya göstermeyi açar veya kapatır. */
    fun setPersonalSharing(me: User, id: UUID, body: PersonalSharingRequest): RelationshipView {
        val shared = body.shared ?: throw badRequest("invalid_body", "shared true ya da false olmalı")
        val rel = requireActiveForParty(me, id)
        if (rel.studentId != me.id) throw forbidden("Bunu sadece öğrenci değiştirebilir")
        dsl.update(RELATIONSHIPS).set(RELATIONSHIPS.PERSONAL_SHARED, shared).where(RELATIONSHIPS.ID.eq(id)).execute()
        return get(me, id)
    }

    /** Hoca, ölçüm değerlendirmesinin (renkli aralıklar) öğrenciye görünmesini açar veya kapatır. */
    fun setMeasurementEvaluation(me: User, id: UUID, body: MeasurementEvaluationRequest): RelationshipView {
        val shared = body.shared ?: throw badRequest("invalid_shared", "shared alanı gerekli")
        val rel = loadForParty(me, id)
        if (rel.trainerId != me.id) throw forbidden("Sadece hoca ölçüm değerlendirmesinin paylaşımını değiştirebilir")
        if (rel.status != RelationshipStatus.ACTIVE) throw conflict("not_active", "Bu bağlantı aktif değil")
        dsl.update(RELATIONSHIPS)
            .set(RELATIONSHIPS.MEASUREMENT_EVAL_SHARED, shared)
            .where(RELATIONSHIPS.ID.eq(id))
            .execute()
        return get(me, id)
    }

    /** Hoca, öğrencinin hangi ortak salona görüneceğini seçer ya da onu özel öğrencisi yapar. */
    fun setGym(me: User, id: UUID, body: RelationshipGymRequest): RelationshipView {
        val private = body.private ?: throw badRequest("invalid_private", "private alanı gerekli")
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            GymLinks.lock(tx)
            val rel = loadForParty(me, id)
            if (rel.trainerId != me.id) throw forbidden("Bunu sadece hoca değiştirebilir")
            if (rel.status != RelationshipStatus.ACTIVE) throw conflict("not_active", "Bu bağlantı aktif değil")
            val movesAway = private || (body.gymId != null && body.gymId != rel.gymId)
            if (movesAway && rel.gymId != null &&
                GymPackages.hasOpen(tx, rel.gymId, RELATIONSHIPS.ID.eq(id), java.time.LocalDate.now(app.pt.sessions.SessionRules.ZONE))
            ) {
                throw conflict("has_gym_packages", "Salonun sattığı paket bitmeden değiştirilemez")
            }
            if (private) {
                GymLinks.clear(tx, RELATIONSHIPS.ID.eq(id))
                tx.update(RELATIONSHIPS).set(RELATIONSHIPS.GYM_PRIVATE, true).where(RELATIONSHIPS.ID.eq(id)).execute()
                return@transaction
            }
            val shared = GymLinks.sharedGyms(tx, listOf(id))[id].orEmpty()
            val target = if (body.gymId == null) {
                shared.firstOrNull { it.id == rel.gymId } ?: shared.firstOrNull()
            } else {
                shared.firstOrNull { it.id == body.gymId } ?: throw badRequest("invalid_gym", "Öğrenciyle ortak salonunuz değil")
            }
            if (target == null) {
                tx.update(RELATIONSHIPS).set(RELATIONSHIPS.GYM_PRIVATE, false).where(RELATIONSHIPS.ID.eq(id)).execute()
            } else if (target.id != rel.gymId) {
                GymLinks.set(tx, id, target.id, OffsetDateTime.now())
                GymLinks.notifyStudent(tx, rel.studentId, rel.trainerId, target.name)
            }
        }
        return get(me, id)
    }

    /** Hoca, öğrencinin set girip giremeyeceğini seçer. */
    fun setSetPermission(me: User, id: UUID, body: SetPermissionRequest): RelationshipView {
        val permission = body.permission?.takeIf { it in SetPermission.ALL }
            ?: throw badRequest("invalid_permission", "permission 'allow', 'notify' veya 'deny' olmalı")
        val rel = loadForParty(me, id)
        if (rel.trainerId != me.id) throw forbidden("Sadece hoca set yetkisini değiştirebilir")
        if (rel.status != RelationshipStatus.ACTIVE) throw conflict("not_active", "Bu bağlantı aktif değil")
        dsl.update(RELATIONSHIPS)
            .set(RELATIONSHIPS.SET_PERMISSION, permission)
            .where(RELATIONSHIPS.ID.eq(id))
            .execute()
        return get(me, id)
    }

    /**
     * Atanmış programın kimliği, ayrıntılarını görme izni varsa. Hoca her zaman görür; öğrenci sadece
     * çalışma sürerken ve hoca paylaşmışsa. Program yoksa veya arşivlendiyse 404.
     */
    fun sharedProgramId(me: User, id: UUID): UUID {
        val rel = loadForParty(me, id)
        if (rel.studentId == me.id) {
            if (rel.status != RelationshipStatus.ACTIVE) throw forbidden("Bu programı artık göremezsiniz")
            if (!rel.programShared) throw forbidden("Hocanız bu programın ayrıntılarını paylaşmadı")
        }
        val programId = rel.assignedProgramId ?: throw notFound("Atanmış program yok")
        val visible = dsl.fetchExists(
            dsl.selectFrom(PROGRAMS).where(PROGRAMS.ID.eq(programId)).and(PROGRAMS.ARCHIVED.isFalse),
        )
        if (!visible) throw notFound("Atanmış program yok")
        return programId
    }

    /** Atanan programların geçmişi. Öğrenci, çalışma bitince program adlarını da görmez. */
    fun programHistory(me: User, id: UUID): List<ProgramAssignmentView> {
        val rel = loadForParty(me, id)
        if (rel.studentId == me.id && rel.status != RelationshipStatus.ACTIVE) return emptyList()
        return ProgramHistory.list(dsl, rel.id)
    }

    /** Geçmişteki (ya da güncel) bir programın içeriği; öğrenci için paylaşım kuralı aynen geçerli. */
    fun assignedProgramContent(me: User, id: UUID, assignmentId: UUID): ProgramView {
        val rel = loadForParty(me, id)
        if (rel.studentId == me.id) {
            if (rel.status != RelationshipStatus.ACTIVE) throw forbidden("Bu programı artık göremezsiniz")
            if (!rel.programShared) throw forbidden("Hocanız program ayrıntılarını paylaşmadı")
        }
        return ProgramHistory.program(dsl, rel.id, assignmentId) ?: throw notFound("Program bulunamadı")
    }

    /** Karşı tarafın profili (e-posta, doğum tarihi, cinsiyet, telefon; hocaya öğrencinin boyu da); sadece bağlantı aktifken. */
    fun counterpartProfile(me: User, id: UUID): ContactProfile {
        val rel = requireActiveForParty(me, id)
        val otherId = if (rel.trainerId == me.id) rel.studentId else rel.trainerId
        val other = users.get(otherId) ?: throw notFound("Kullanıcı bulunamadı")
        return other.toContactProfile().copy(heightCm = if (rel.trainerId == me.id) other.heightCm else null)
    }

    /** Kullanıcının taraf olduğu ilişki (durumu ne olursa olsun). */
    fun requireParty(me: User, id: UUID): RelationshipsRecord = loadForParty(me, id)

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

    private fun toView(
        rel: RelationshipsRecord,
        me: User,
        trainer: UserRef,
        student: UserRef,
        creditsRemaining: Int?,
        trainerUsesPackages: Boolean,
        assignedProgram: ProgramRef?,
        parqReviewNeeded: Boolean,
        parqMissing: Boolean,
        studentHealthConsent: Boolean?,
        unseenWorkoutSessionIds: List<UUID>,
        gym: GymRef?,
        sharedGyms: List<GymRef>,
    ) = RelationshipView(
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
        trainerUsesPackages = trainerUsesPackages,
        assignedProgram = assignedProgram,
        programShared = rel.programShared,
        calendarShared = rel.calendarShared,
        measurementEvalShared = rel.measurementEvalShared,
        personalShared = rel.personalShared,
        canAddMeasurement = MeasurementPolicy.canAdd(isTrainer = rel.trainerId == me.id),
        parqReviewNeeded = parqReviewNeeded,
        parqMissing = parqMissing,
        studentHealthConsent = studentHealthConsent,
        setPermission = rel.setPermission,
        unseenWorkoutSessionIds = unseenWorkoutSessionIds,
        gym = gym,
        gymPrivate = rel.trainerId == me.id && rel.gymPrivate,
        sharedGyms = sharedGyms,
    )
}
