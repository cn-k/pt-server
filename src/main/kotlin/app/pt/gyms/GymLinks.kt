package app.pt.gyms

import app.pt.api.conflict
import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.GYM_STUDENTS
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.notifications.NotificationService
import app.pt.sessions.SessionStatus
import org.jooq.Condition
import org.jooq.DSLContext
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Hoca-öğrenci çalışmasının salona bağı. İkisi aynı şubedeyse bağ kendiliğinden kurulur ve o andan sonraki dersler,
 * paket ve ücret şubenin yöneticisine görünür; hoca "Özel öğrencim" dediyse (`gym_private`) kurulmaz.
 * Üyelik ya da çalışma durumu değişen her işlem önce [lock], sonra [link] veya [unlink] çağırır.
 */
object GymLinks {
    private const val LOCK_KEY = 7_038_001L
    private val SP_OF_SESSION = SESSION_PARTICIPANTS.`as`("sp")

    /**
     * Hoca ve öğrenci aynı anda katılırsa bağ kaçmasın diye bu işlemler sıraya girer. Kilitlenme olmaması için
     * işlemin ilk adımı olmalı (kullanıcı ve ders kilitlerinden önce).
     */
    fun lock(tx: DSLContext) {
        tx.execute("SELECT pg_advisory_xact_lock($LOCK_KEY)")
    }

    fun isManager(tx: DSLContext, userId: UUID): Boolean =
        tx.fetchExists(GYM_MEMBERS, GYM_MEMBERS.USER_ID.eq(userId).and(GYM_MEMBERS.ROLE.eq(GymRole.MANAGER)))

    /** Yönetici hesabı hoca olabilir ama öğrenci olamaz: ne bir hocanın öğrencisi ne salonun üyesi. */
    fun requireCanBeStudent(tx: DSLContext, userId: UUID) {
        if (isManager(tx, userId)) {
            throw conflict("manager_cannot_be_student", "Yönetici hesabı öğrenci olamaz. Bunun için ayrı bir e-postayla hesap açın.")
        }
    }

    fun linkUser(tx: DSLContext, userId: UUID, now: OffsetDateTime) =
        link(tx, RELATIONSHIPS.TRAINER_ID.eq(userId).or(RELATIONSHIPS.STUDENT_ID.eq(userId)), now)

    fun linkRelationship(tx: DSLContext, id: UUID, now: OffsetDateTime) = link(tx, RELATIONSHIPS.ID.eq(id), now)

    fun linkRelationships(tx: DSLContext, ids: Collection<UUID>, now: OffsetDateTime) = link(tx, RELATIONSHIPS.ID.`in`(ids), now)

    /** Geri açılan şubenin hocalarının çalışmaları. */
    fun linkGym(tx: DSLContext, gymId: UUID, now: OffsetDateTime) = link(
        tx,
        RELATIONSHIPS.TRAINER_ID.`in`(
            tx.select(GYM_MEMBERS.USER_ID).from(GYM_MEMBERS).where(GYM_MEMBERS.GYM_ID.eq(gymId)).and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER)),
        ),
        now,
    )

    /** Hocanın ve öğrencinin ortak açık şubeleri, ada göre. */
    fun sharedGyms(tx: DSLContext, relationshipIds: Collection<UUID>): Map<UUID, List<GymRef>> {
        if (relationshipIds.isEmpty()) return emptyMap()
        return tx.select(RELATIONSHIPS.ID, GYMS.ID, GYMS.NAME)
            .from(RELATIONSHIPS)
            .join(GYM_MEMBERS).on(GYM_MEMBERS.USER_ID.eq(RELATIONSHIPS.TRAINER_ID)).and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER))
            .join(GYM_STUDENTS).on(GYM_STUDENTS.STUDENT_ID.eq(RELATIONSHIPS.STUDENT_ID)).and(GYM_STUDENTS.GYM_ID.eq(GYM_MEMBERS.GYM_ID))
            .join(GYMS).on(GYMS.ID.eq(GYM_MEMBERS.GYM_ID))
            .where(RELATIONSHIPS.ID.`in`(relationshipIds)).and(GYMS.CLOSED_AT.isNull)
            .orderBy(GYMS.NAME, GYMS.ID)
            .fetch()
            .groupBy({ it.value1() }, { GymRef(it.value2(), it.value3()) })
    }

    /** Hocanın (ya da öğrencinin) ayrıldığı şubenin bağları kalkar; başka ortak şube varsa oraya geçer. */
    fun unlink(tx: DSLContext, gymId: UUID, userId: UUID, role: String, now: OffsetDateTime) {
        val party = if (role == GymRole.TRAINER) RELATIONSHIPS.TRAINER_ID else RELATIONSHIPS.STUDENT_ID
        clear(tx, RELATIONSHIPS.GYM_ID.eq(gymId).and(party.eq(userId)))
        linkUser(tx, userId, now)
    }

    fun clear(tx: DSLContext, which: Condition) {
        keepPastLessons(tx, which)
        tx.update(RELATIONSHIPS)
            .setNull(RELATIONSHIPS.GYM_ID)
            .setNull(RELATIONSHIPS.GYM_SHARED_FROM)
            .where(which)
            .execute()
    }

    fun set(tx: DSLContext, relationshipId: UUID, gymId: UUID, now: OffsetDateTime) {
        keepPastLessons(tx, RELATIONSHIPS.ID.eq(relationshipId))
        tx.update(RELATIONSHIPS)
            .set(RELATIONSHIPS.GYM_ID, gymId)
            .set(RELATIONSHIPS.GYM_SHARED_FROM, now)
            .set(RELATIONSHIPS.GYM_PRIVATE, false)
            .where(RELATIONSHIPS.ID.eq(relationshipId))
            .execute()
    }

    /** Bağ kalkmadan önce, salona sayılmış geçmiş dersleri salona yazar; geçmiş ayların raporu değişmez. */
    private fun keepPastLessons(tx: DSLContext, which: Condition) {
        val rels = tx.select(RELATIONSHIPS.ID, RELATIONSHIPS.GYM_ID, RELATIONSHIPS.GYM_SHARED_FROM).from(RELATIONSHIPS)
            .where(which).and(RELATIONSHIPS.GYM_ID.isNotNull).fetch()
        for (r in rels) {
            tx.update(SESSION_PARTICIPANTS)
                .set(SESSION_PARTICIPANTS.GYM_ID, r.value2())
                .where(SESSION_PARTICIPANTS.RELATIONSHIP_ID.eq(r.value1()))
                .and(SESSION_PARTICIPANTS.GYM_ID.isNull)
                .and(
                    SESSION_PARTICIPANTS.SESSION_ID.`in`(
                        tx.select(SESSIONS.ID).from(SESSIONS)
                            .join(SP_OF_SESSION).on(SP_OF_SESSION.SESSION_ID.eq(SESSIONS.ID))
                            .where(SP_OF_SESSION.RELATIONSHIP_ID.eq(r.value1()))
                            .and(SESSIONS.STARTS_AT.ge(r.value3()))
                            .and(SESSIONS.STATUS.`in`(SessionStatus.COMPLETED, SessionStatus.NO_SHOW, SessionStatus.CANCELLED)),
                    ),
                )
                .execute()
        }
    }

    fun notifyStudent(tx: DSLContext, studentId: UUID, trainerId: UUID, gymName: String) {
        NotificationService.enqueue(
            tx, studentId, "Derslerin $gymName salonuna görünür",
            "${NotificationService.nameOf(tx, trainerId)} ile bundan sonraki derslerini, paketini ve ücretini salon yönetimi görebilir. " +
                "Ölçümlerin, sağlık formun ve antrenmanların görünmez.",
        )
    }

    private fun link(tx: DSLContext, which: Condition, now: OffsetDateTime) {
        val open = tx.selectFrom(RELATIONSHIPS)
            .where(which)
            .and(RELATIONSHIPS.STATUS.eq("active"))
            .and(RELATIONSHIPS.GYM_ID.isNull)
            .and(RELATIONSHIPS.GYM_PRIVATE.isFalse)
            .fetch()
        val shared = sharedGyms(tx, open.map { it.id })
        val linked = open.mapNotNull { rel -> shared[rel.id]?.first()?.let { rel to it } }
        for ((rel, gym) in linked) {
            set(tx, rel.id, gym.id, now)
            notifyStudent(tx, rel.studentId, rel.trainerId, gym.name)
        }
        // Birçok öğrencisi aynı anda bağlanan hocaya tek bildirim gider.
        for ((key, group) in linked.groupBy { (rel, gym) -> rel.trainerId to gym }) {
            val (trainerId, gym) = key
            val who = if (group.size == 1) NotificationService.nameOf(tx, group[0].first.studentId) else "${group.size} öğrencin"
            NotificationService.enqueue(
                tx, trainerId, "$who ${gym.name} salonuna görünür",
                "Bundan sonraki dersleri, paketi ve ücreti salon yönetimi görebilir. " +
                    "Özel öğrencinse öğrencinin sayfasındaki İzinler'den kapatabilirsin.",
            )
        }
    }
}
