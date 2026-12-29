package app.pt.gyms

import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.db.generated.Tables.CLASS_SERIES
import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_INVITES
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.ORGANIZATIONS
import app.pt.db.generated.Tables.ORGANIZATION_ADMINS
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.USERS
import app.pt.notifications.NotificationService
import app.pt.sessions.SessionRules
import app.pt.sessions.SessionStatus
import app.pt.users.User
import app.pt.users.UserRef
import app.pt.users.requireCanInvite
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

/** admin: kurum yöneticisi (bütün şubeler). gyms: yönettiği açık şubeler. */
data class ManagerView(val user: UserRef, val phone: String?, val email: String?, val admin: Boolean, val gyms: List<GymRef>)

/** branches: kurumun açık şubeleri. */
data class ManagersView(val managers: List<ManagerView>, val branches: List<GymRef>)

/** admin false ise gymIds en az bir şube olmalı; admin true ise bakılmaz. */
data class ManagerAccessRequest(val admin: Boolean?, val gymIds: List<UUID>? = null)

data class ClosedGymView(val id: UUID, val name: String, val closedAt: OffsetDateTime)

/** Kurumun yöneticileri ve şubelerin kapatılıp açılması; hepsi yalnızca kurum yöneticisine. */
class GymManagerService(private val dsl: DSLContext, private val gyms: GymService, private val clock: Clock = Clock.systemUTC()) {

    fun list(me: User, gymId: UUID): ManagersView {
        val organizationId = gyms.requireAdmin(me, gymId)
        val branches = branches(dsl, organizationId)
        val admins = dsl.select(ORGANIZATION_ADMINS.USER_ID).from(ORGANIZATION_ADMINS)
            .where(ORGANIZATION_ADMINS.ORGANIZATION_ID.eq(organizationId)).fetchSet(ORGANIZATION_ADMINS.USER_ID)
        val managed = dsl.select(GYM_MEMBERS.USER_ID, GYM_MEMBERS.GYM_ID).from(GYM_MEMBERS)
            .join(GYMS).on(GYMS.ID.eq(GYM_MEMBERS.GYM_ID))
            .where(GYMS.ORGANIZATION_ID.eq(organizationId)).and(GYM_MEMBERS.ROLE.eq(GymRole.MANAGER))
            .fetch().groupBy({ it.value1() }, { it.value2() })
        val managers = dsl.select(USERS.ID, USERS.DISPLAY_NAME, USERS.PHONE, USERS.EMAIL).from(USERS)
            .where(USERS.ID.`in`(admins + managed.keys))
            .orderBy(USERS.DISPLAY_NAME, USERS.ID)
            .fetch { r ->
                ManagerView(
                    user = UserRef(r.value1(), r.value2()),
                    phone = r.value3(),
                    email = r.value4(),
                    admin = r.value1() in admins,
                    gyms = branches.filter { it.id in managed[r.value1()].orEmpty() },
                )
            }
        return ManagersView(managers.sortedByDescending { it.admin }, branches)
    }

    /** Tek kullanımlık, 7 gün geçerli yönetici kodu. */
    fun invite(me: User, gymId: UUID, body: ManagerAccessRequest): GymInviteView {
        val organizationId = gyms.requireAdmin(me, gymId)
        requireCanInvite(me)
        val admin = body.admin == true
        val chosen = if (admin) listOf(gymId) else chosenBranches(dsl, organizationId, body)
        return gyms.staffInvite(me, chosen, if (admin) GymRole.ADMIN else GymRole.MANAGER)
    }

    /** Yöneticinin seviyesini ya da şubelerini değiştirir. */
    fun update(me: User, gymId: UUID, userId: UUID, body: ManagerAccessRequest) {
        val organizationId = gyms.requireAdmin(me, gymId)
        val admin = body.admin ?: throw badRequest("invalid_body", "admin alanı gerekli")
        change(me, organizationId, userId) { tx, wasAdmin ->
            if (admin) {
                GymService.makeAdmin(tx, organizationId, userId)
            } else {
                val chosen = chosenBranches(tx, organizationId, body)
                if (wasAdmin) removeAdmin(tx, organizationId, userId)
                // Kurum yöneticisiyken gelen kapalı şubeler de kalkar; şube yöneticisinin kapalı şubesi yerinde kalır.
                val dropped = if (wasAdmin) allGyms(tx, organizationId) else branches(tx, organizationId).map { it.id }
                removeManager(tx, dropped - chosen.toSet(), userId)
                chosen.forEach { GymService.insertManager(tx, it, userId) }
            }
            if (userId != me.id) {
                NotificationService.enqueue(tx, userId, "Yöneticilik yetkin değişti", accessText(tx, organizationId, userId), forManager = true)
            }
        }
    }

    /** Yöneticiliği kaldırır; aynı kişi hocaysa hocalığı sürer. */
    fun remove(me: User, gymId: UUID, userId: UUID) {
        val organizationId = gyms.requireAdmin(me, gymId)
        change(me, organizationId, userId) { tx, wasAdmin ->
            if (wasAdmin) removeAdmin(tx, organizationId, userId)
            removeManager(tx, allGyms(tx, organizationId), userId)
            if (userId != me.id) {
                val name = tx.select(ORGANIZATIONS.NAME).from(ORGANIZATIONS).where(ORGANIZATIONS.ID.eq(organizationId)).fetchSingle(ORGANIZATIONS.NAME)
                NotificationService.enqueue(tx, userId, "Yöneticiliğin kaldırıldı", "$name kurumunun yöneticisi değilsin artık")
            }
        }
    }

    /**
     * Şubeyi kapatır: listelerden, takvimden ve ders eklemeden kalkar, yalnızca raporlarda kalır. Üyelikler durur ki geri
     * açılınca yerine gelsin; hoca-öğrenci bağları çözülür (ortak başka şube varsa oraya geçer).
     */
    fun close(me: User, gymId: UUID) {
        val organizationId = gyms.requireAdmin(me, gymId)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            GymLinks.lock(tx)
            lockOrganization(tx, organizationId)
            // Ders ekleme şube satırını paylaşımlı kilitler: kapanırken yeni ders eklenemez.
            val gym = tx.selectFrom(GYMS).where(GYMS.ID.eq(gymId)).forUpdate().fetchSingle()
            if (gym.closedAt != null) throw conflict("already_closed", "Bu şube zaten kapalı")
            if (branches(tx, organizationId).size == 1) throw conflict("last_branch", "Kurumun tek açık şubesi kapatılamaz")
            val classes = tx.fetchCount(
                SESSIONS,
                SESSIONS.GYM_ID.eq(gymId).and(SESSIONS.CAPACITY.isNotNull)
                    .and(SESSIONS.STATUS.eq(SessionStatus.SCHEDULED)).and(SESSIONS.ENDS_AT.gt(now())),
            )
            if (classes > 0) throw conflict("has_classes", "Önce şubedeki gelecek $classes grup dersini iptal edin")
            val today = now().atZoneSameInstant(SessionRules.ZONE).toLocalDate()
            if (GymPackages.hasOpen(tx, gymId, DSL.noCondition(), today)) {
                throw conflict("has_gym_packages", "Bu şubenin sattığı, bitmemiş paketler var. Önce onları tamamlayın ya da kapatın")
            }
            tx.update(CLASS_SERIES).set(CLASS_SERIES.STATUS, ClassService.SERIES_ENDED)
                .where(CLASS_SERIES.GYM_ID.eq(gymId)).and(CLASS_SERIES.STATUS.eq(ClassService.SERIES_ACTIVE)).execute()
            tx.update(GYMS).set(GYMS.CLOSED_AT, now()).where(GYMS.ID.eq(gymId)).execute()
            val linked = RELATIONSHIPS.GYM_ID.eq(gymId)
            val ids = tx.select(RELATIONSHIPS.ID).from(RELATIONSHIPS).where(linked).fetch(RELATIONSHIPS.ID)
            GymLinks.clear(tx, linked)
            GymLinks.linkRelationships(tx, ids, now())
        }
    }

    /** Geri açılan şubeye üyeler, hocalar ve hoca-öğrenci bağları yeniden gelir; bağ o andan sonrası içindir. */
    fun reopen(me: User, gymId: UUID): GymView {
        val organizationId = gyms.requireAdmin(me, gymId, includeClosed = true)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            GymLinks.lock(tx)
            lockOrganization(tx, organizationId)
            GymService.requireRoomForBranch(tx, organizationId)
            val opened = tx.update(GYMS).setNull(GYMS.CLOSED_AT).where(GYMS.ID.eq(gymId)).and(GYMS.CLOSED_AT.isNotNull).execute()
            if (opened == 0) throw conflict("not_closed", "Bu şube zaten açık")
            GymLinks.linkGym(tx, gymId, now())
        }
        return gyms.requireMember(me, gymId)
    }

    /** Kurum yöneticisinin kapalı şubeleri, en son kapanan ilk. */
    fun closed(me: User): List<ClosedGymView> = dsl.select(GYMS.ID, GYMS.NAME, GYMS.CLOSED_AT).from(GYMS)
        .join(ORGANIZATION_ADMINS).on(ORGANIZATION_ADMINS.ORGANIZATION_ID.eq(GYMS.ORGANIZATION_ID))
        .where(ORGANIZATION_ADMINS.USER_ID.eq(me.id)).and(GYMS.CLOSED_AT.isNotNull)
        .orderBy(GYMS.CLOSED_AT.desc(), GYMS.ID)
        .fetch { ClosedGymView(it.value1(), it.value2(), it.value3()) }

    /** Yetki değişiklikleri sıraya girer; değişiklikten sonra kurumda en az bir kurum yöneticisi kalmalı. */
    private fun change(me: User, organizationId: UUID, userId: UUID, action: (DSLContext, Boolean) -> Unit) = dsl.transaction { cfg ->
        val tx = cfg.dsl()
        GymLinks.lock(tx)
        lockOrganization(tx, organizationId)
        // Bu arada kendi yetkisi kalkmış olabilir.
        if (!GymService.isAdmin(tx, organizationId, me.id)) throw forbidden(ADMIN_ONLY)
        val wasAdmin = GymService.isAdmin(tx, organizationId, userId)
        val isManager = tx.fetchExists(
            GYM_MEMBERS,
            GYM_MEMBERS.USER_ID.eq(userId).and(GYM_MEMBERS.ROLE.eq(GymRole.MANAGER)).and(GYM_MEMBERS.GYM_ID.`in`(allGyms(tx, organizationId))),
        )
        if (!wasAdmin && !isManager) throw notFound("Bu kişi kurumun yöneticisi değil")
        action(tx, wasAdmin)
        if (!tx.fetchExists(ORGANIZATION_ADMINS, ORGANIZATION_ADMINS.ORGANIZATION_ID.eq(organizationId))) {
            throw conflict("last_admin", "Kurumda en az bir kurum yöneticisi kalmalı. Önce başka birini kurum yöneticisi yapın")
        }
    }

    private fun removeAdmin(tx: DSLContext, organizationId: UUID, userId: UUID) {
        tx.deleteFrom(ORGANIZATION_ADMINS)
            .where(ORGANIZATION_ADMINS.ORGANIZATION_ID.eq(organizationId)).and(ORGANIZATION_ADMINS.USER_ID.eq(userId)).execute()
        // Verdiği kullanılmamış yönetici kodları da geçersiz olur.
        tx.deleteFrom(GYM_INVITES).where(GYM_INVITES.CREATED_BY.eq(userId)).and(GYM_INVITES.USED_AT.isNull)
            .and(GYM_INVITES.ROLE.`in`(GymRole.MANAGER, GymRole.ADMIN))
            .and(GYM_INVITES.GYM_ID.`in`(allGyms(tx, organizationId))).execute()
    }

    /** Yöneticilikle birlikte o şubeler için verdiği kullanılmamış hoca kodları da kalkar. */
    private fun removeManager(tx: DSLContext, gymIds: Collection<UUID>, userId: UUID) {
        tx.deleteFrom(GYM_MEMBERS).where(GYM_MEMBERS.USER_ID.eq(userId)).and(GYM_MEMBERS.ROLE.eq(GymRole.MANAGER))
            .and(GYM_MEMBERS.GYM_ID.`in`(gymIds)).execute()
        GymService.deleteTrainerCodes(tx, gymIds, userId)
    }

    private fun chosenBranches(tx: DSLContext, organizationId: UUID, body: ManagerAccessRequest): List<UUID> {
        val chosen = body.gymIds.orEmpty().distinct()
        if (chosen.isEmpty() || !branches(tx, organizationId).map { it.id }.containsAll(chosen)) {
            throw badRequest("invalid_branch", "Kurumun en az bir açık şubesini seçin")
        }
        return chosen
    }

    private fun accessText(tx: DSLContext, organizationId: UUID, userId: UUID): String {
        if (GymService.isAdmin(tx, organizationId, userId)) return "Artık kurum yöneticisisin, bütün şubeleri yönetirsin"
        val names = tx.select(GYMS.NAME).from(GYMS).join(GYM_MEMBERS).on(GYM_MEMBERS.GYM_ID.eq(GYMS.ID))
            .where(GYMS.ORGANIZATION_ID.eq(organizationId)).and(GYMS.CLOSED_AT.isNull)
            .and(GYM_MEMBERS.USER_ID.eq(userId)).and(GYM_MEMBERS.ROLE.eq(GymRole.MANAGER))
            .orderBy(GYMS.NAME).fetch(GYMS.NAME)
        return "Yönettiğin şubeler: ${names.joinToString(", ")}"
    }

    private fun branches(tx: DSLContext, organizationId: UUID): List<GymRef> = tx.select(GYMS.ID, GYMS.NAME).from(GYMS)
        .where(GYMS.ORGANIZATION_ID.eq(organizationId)).and(GYMS.CLOSED_AT.isNull)
        .orderBy(GYMS.NAME, GYMS.ID).fetch { GymRef(it.value1(), it.value2()) }

    private fun allGyms(tx: DSLContext, organizationId: UUID): List<UUID> =
        tx.select(GYMS.ID).from(GYMS).where(GYMS.ORGANIZATION_ID.eq(organizationId)).fetch(GYMS.ID).filterNotNull()

    private fun lockOrganization(tx: DSLContext, id: UUID) {
        tx.select(ORGANIZATIONS.ID).from(ORGANIZATIONS).where(ORGANIZATIONS.ID.eq(id)).forUpdate().fetch()
    }

    private fun now(): OffsetDateTime = OffsetDateTime.now(clock)

    companion object {
        const val ADMIN_ONLY = "Bunu sadece kurum yöneticisi yapabilir"
    }
}
