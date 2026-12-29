package app.pt.gyms

import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_INVITES
import app.pt.db.generated.Tables.GYM_INVITE_BRANCHES
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.GYM_STUDENTS
import app.pt.db.generated.Tables.ORGANIZATIONS
import app.pt.db.generated.Tables.ORGANIZATION_ADMINS
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.SessionsRecord
import app.pt.notifications.NotificationService
import app.pt.sessions.SessionStatus
import app.pt.users.User
import app.pt.users.UserRef
import app.pt.users.parsePhone
import app.pt.users.requireCanInvite
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.util.Locale
import java.util.UUID

object GymRole {
    const val MANAGER = "manager"
    const val TRAINER = "trainer"
    const val STUDENT = "student"

    /** Yalnızca davet kodunda: kurum yöneticisi (`organization_admins`). Şubedeki rolü yine [MANAGER]'dır. */
    const val ADMIN = "admin"
}

/** roles: bu kişinin şubedeki rolleri (manager, trainer, student); birden fazla olabilir. admin: kurumun yöneticisi mi. */
data class GymView(
    val id: UUID,
    val name: String,
    val organizationName: String?,
    val roles: List<String>,
    val address: String?,
    val phone: String?,
    val admin: Boolean,
)

/**
 * Yönetici ve hocanın gördüğü şube ayrıntısı. Öğrenci listesi ve öğrenci kodu dışındaki işlemler yöneticiye aittir;
 * hoca öğrencilerin adını görmez (`students` boş), sayısını görür.
 */
data class GymDetail(
    val gym: GymView,
    val trainers: List<UserRef>,
    val studentCount: Int,
    val students: List<UserRef>,
    /** Öğrencilerin üye olmak için girdiği kod; henüz oluşturulmadıysa null. */
    val studentCode: String?,
    /** Aynı kurumda bu kişinin yönettiği şubeler, bu şube dahil; hocaya boş. */
    val branches: List<GymRef>,
    /** `branches` içindeki diğer şubelerde olup burada olmayan hocalar; yönetici kodsuz ekleyebilir. Hocaya boş. */
    val otherTrainers: List<UserRef>,
    /** Paketleri kim girer: trainer ya da gym. */
    val packagesBy: String,
    /** Hoca -> o hocanın paketlerini kim girer (şube ayarından farklıysa istisnadır); hocaya boş. */
    val packagesByTrainer: Map<UUID, String>,
    /** Hoca -> iletişim bilgisi; hocaya boş. */
    val trainerContacts: Map<UUID, ContactView>,
)

data class ContactView(val phone: String?, val email: String?)

/** phone: salonla paylaşılacak telefon, profile de yazılır. Profilde telefon varsa gönderilmeyebilir. */
data class JoinGymRequest(val code: String?, val phone: String? = null)

/** Şube bilgileri; ad ve telefon zorunlu, adres isteğe bağlı. */
data class GymInfoRequest(val name: String?, val address: String? = null, val phone: String?)

/** fromGymId: aynı kurumda, bu kişinin yönettiği şube. */
data class CreateGymRequest(val fromGymId: UUID?, val name: String?, val address: String? = null, val phone: String?)

/** Davetin oluşturulduğu şubeye ek olarak hocanın bağlanacağı şubeler. */
data class InviteTrainerRequest(val otherGymIds: List<UUID>?)

data class AddTrainerRequest(val userId: UUID?)

data class GymInviteView(val code: String, val expiresAt: OffsetDateTime?)

/** teaching: yönetici ders de veriyor mu. gymIds: ders verdiği, yönettiği şubeler; boşsa hepsi. */
data class TeachingRequest(val teaching: Boolean?, val gymIds: List<UUID>? = null)

/** by: trainer ya da gym. */
data class PackagesByRequest(val by: String?)

data class LeaveGymRequest(val role: String?)

/**
 * Salon (şube) üyeliği. Kurumu, ilk şubeyi ve yöneticiyi platform sahibi oluşturur (scripts/create-gym.sql);
 * kurum yöneticisi sonraki şubeleri kendisi açar ([create]). Kapalı şube (`closed_at`) [rolesByGym] ile her yerden kalkar,
 * yalnızca raporlar görür; yöneticiler ve şube kapatma [GymManagerService]'te.
 * Yönetici hocayı tek kullanımlık kodla bir ya da birden fazla şubesine ekler, öğrenci şubenin ortak koduyla üye olur.
 * Hoca ve öğrencisi aynı şubedeyse çalışmaları yöneticiye görünür olur ([GymLinks]).
 */
class GymService(private val dsl: DSLContext, private val clock: Clock = Clock.systemUTC()) {
    private val random = SecureRandom()

    fun list(me: User): List<GymView> {
        val roles = rolesByGym(me.id)
        if (roles.isEmpty()) return emptyList()
        val organizations = dsl.select(ORGANIZATION_ADMINS.ORGANIZATION_ID).from(ORGANIZATION_ADMINS)
            .where(ORGANIZATION_ADMINS.USER_ID.eq(me.id)).fetchSet(ORGANIZATION_ADMINS.ORGANIZATION_ID)
        return dsl.select(GYMS.ID, GYMS.NAME, ORGANIZATIONS.NAME, GYMS.ADDRESS, GYMS.PHONE, GYMS.ORGANIZATION_ID).from(GYMS)
            .leftJoin(ORGANIZATIONS).on(ORGANIZATIONS.ID.eq(GYMS.ORGANIZATION_ID))
            .where(GYMS.ID.`in`(roles.keys))
            .orderBy(GYMS.NAME)
            .fetch {
                GymView(it.value1(), it.value2(), it.value3(), roles.getValue(it.value1()), it.value4(), it.value5(), it.value6() in organizations)
            }
    }

    fun detail(me: User, gymId: UUID): GymDetail {
        val gym = requireStaff(me, gymId)
        val isManager = GymRole.MANAGER in gym.roles
        val students = dsl.select(USERS.ID, USERS.DISPLAY_NAME).from(GYM_STUDENTS)
            .join(USERS).on(USERS.ID.eq(GYM_STUDENTS.STUDENT_ID))
            .where(GYM_STUDENTS.GYM_ID.eq(gymId))
            .orderBy(USERS.DISPLAY_NAME)
            .fetch { UserRef(it.value1(), it.value2()) }
        val trainers = trainers(gymId)
        val branches = if (isManager) managedBranches(me, gymId) else emptyList()
        return GymDetail(
            gym = gym,
            trainers = trainers,
            studentCount = students.size,
            students = if (isManager) students else emptyList(),
            studentCode = dsl.select(GYM_INVITES.CODE).from(GYM_INVITES)
                .where(GYM_INVITES.GYM_ID.eq(gymId)).and(GYM_INVITES.ROLE.eq(GymRole.STUDENT))
                .fetchOne(GYM_INVITES.CODE),
            branches = branches,
            otherTrainers = trainersOf(branches.map { it.id } - gymId) - trainers.toSet(),
            packagesBy = dsl.select(GYMS.PACKAGES_BY).from(GYMS).where(GYMS.ID.eq(gymId)).fetchSingle(GYMS.PACKAGES_BY)!!,
            packagesByTrainer = if (isManager) GymPackages.byTrainer(dsl, gymId) else emptyMap(),
            trainerContacts = if (isManager) trainerContacts(gymId) else emptyMap(),
        )
    }

    /** Kurum yöneticisi yeni şube açar; kurumun bütün yöneticileri onu da yönetir, paket ayarı `fromGymId` şubesinden gelir. */
    fun create(me: User, body: CreateGymRequest): GymView {
        val from = body.fromGymId ?: throw badRequest("invalid_body", "fromGymId gerekli")
        val organizationId = requireAdmin(me, from)
        requireCanInvite(me)
        val info = gymInfo(body.name, body.address, body.phone)
        val id = UUID.randomUUID()
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val source = tx.selectFrom(GYMS).where(GYMS.ID.eq(from)).fetchSingle()
            requireFreeName(tx, organizationId, info.name, except = null)
            requireRoomForBranch(tx, organizationId)
            tx.insertInto(GYMS)
                .set(GYMS.ID, id)
                .set(GYMS.ORGANIZATION_ID, organizationId)
                .set(GYMS.NAME, info.name)
                .set(GYMS.ADDRESS, info.address)
                .set(GYMS.PHONE, info.phone)
                .set(GYMS.PACKAGES_BY, source.packagesBy)
                .execute()
            tx.select(ORGANIZATION_ADMINS.USER_ID).from(ORGANIZATION_ADMINS)
                .where(ORGANIZATION_ADMINS.ORGANIZATION_ID.eq(organizationId))
                .fetch(ORGANIZATION_ADMINS.USER_ID).forEach { insertManager(tx, id, it!!) }
        }
        return requireMember(me, id)
    }

    fun update(me: User, gymId: UUID, body: GymInfoRequest): GymView {
        requireManager(me, gymId)
        val info = gymInfo(body.name, body.address, body.phone)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val organizationId = tx.select(GYMS.ORGANIZATION_ID).from(GYMS).where(GYMS.ID.eq(gymId)).fetchSingle(GYMS.ORGANIZATION_ID)
            if (organizationId != null) requireFreeName(tx, organizationId, info.name, except = gymId)
            tx.update(GYMS)
                .set(GYMS.NAME, info.name)
                .set(GYMS.ADDRESS, info.address)
                .set(GYMS.PHONE, info.phone)
                .where(GYMS.ID.eq(gymId))
                .execute()
        }
        return requireMember(me, gymId)
    }

    private class GymInfo(val name: String, val address: String?, val phone: String)

    private fun gymInfo(name: String?, address: String?, phone: String?): GymInfo {
        val cleanName = name?.trim().orEmpty()
        if (cleanName.isEmpty() || cleanName.length > 100) throw badRequest("invalid_name", "Şube adı 1 ile 100 karakter arasında olmalı")
        val cleanAddress = address?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanAddress != null && cleanAddress.length > 500) throw badRequest("invalid_address", "Adres en fazla 500 karakter olabilir")
        val cleanPhone = parsePhone(phone) ?: throw badRequest("phone_required", "Şubenin telefonunu girin")
        return GymInfo(cleanName, cleanAddress, cleanPhone)
    }

    /** Aynı kurumda aynı adlı iki şube olmaz; kurum satırı kilitlenir ki eş zamanlı iki kayıt sıraya girsin. */
    private fun requireFreeName(tx: DSLContext, organizationId: UUID, name: String, except: UUID?) {
        tx.select(ORGANIZATIONS.ID).from(ORGANIZATIONS).where(ORGANIZATIONS.ID.eq(organizationId)).forUpdate().fetch()
        val key = name.lowercase(TURKISH)
        val taken = tx.select(GYMS.ID, GYMS.NAME, GYMS.CLOSED_AT).from(GYMS).where(GYMS.ORGANIZATION_ID.eq(organizationId)).fetch()
            .firstOrNull { it.value1() != except && it.value2().trim().lowercase(TURKISH) == key } ?: return
        throw conflict("name_taken", if (taken.value3() == null) "Bu adla bir şubeniz zaten var" else "Bu adla kapalı bir şubeniz var, onu geri açabilirsiniz")
    }

    private fun trainerContacts(gymId: UUID): Map<UUID, ContactView> =
        dsl.select(USERS.ID, USERS.PHONE, USERS.EMAIL).from(GYM_MEMBERS)
            .join(USERS).on(USERS.ID.eq(GYM_MEMBERS.USER_ID))
            .where(GYM_MEMBERS.GYM_ID.eq(gymId)).and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER))
            .fetch().associate { it.value1() to ContactView(it.value2(), it.value3()) }

    /** Şubede yeni paketleri kimin gireceği; istisna yapılan hocalar etkilenmez, var olan paketlerin sahibi değişmez. */
    fun setPackagesBy(me: User, gymId: UUID, body: PackagesByRequest) = changePackagesBy(me, gymId, body) { tx, by ->
        tx.update(GYMS).set(GYMS.PACKAGES_BY, by).where(GYMS.ID.eq(gymId)).execute()
    }

    /** Tek bir hoca için şube ayarından farklı seçim; şube ayarıyla aynıysa istisna kalkar. */
    fun setTrainerPackagesBy(me: User, gymId: UUID, trainerId: UUID, body: PackagesByRequest) = changePackagesBy(me, gymId, body) { tx, by ->
        val branch = tx.select(GYMS.PACKAGES_BY).from(GYMS).where(GYMS.ID.eq(gymId)).fetchSingle(GYMS.PACKAGES_BY)
        val updated = tx.update(GYM_MEMBERS).set(GYM_MEMBERS.PACKAGES_BY, by.takeIf { it != branch })
            .where(GYM_MEMBERS.GYM_ID.eq(gymId)).and(GYM_MEMBERS.USER_ID.eq(trainerId)).and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER))
            .execute()
        if (updated == 0) throw notFound("Bu hoca salonda yok")
    }

    /** Değişiklikten etkilenen hocalara haber verir. */
    private fun changePackagesBy(me: User, gymId: UUID, body: PackagesByRequest, change: (DSLContext, String) -> Unit) {
        requireManager(me, gymId)
        val by = body.by?.takeIf { it in PackagesBy.ALL } ?: throw badRequest("invalid_by", "by 'trainer' veya 'gym' olmalı")
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            GymLinks.lock(tx)
            val before = GymPackages.byTrainer(tx, gymId)
            change(tx, by)
            val name = tx.select(GYMS.NAME).from(GYMS).where(GYMS.ID.eq(gymId)).fetchSingle(GYMS.NAME)
            GymPackages.byTrainer(tx, gymId).filter { (id, now) -> id != me.id && before[id] != now }.forEach { (id, now) ->
                if (now == PackagesBy.GYM) {
                    NotificationService.enqueue(tx, id, "Paketleri artık salon giriyor", "$name öğrencilerinin yeni paketlerini salon yönetimi ekler. Eklediğin paketler sende kalır.")
                } else {
                    NotificationService.enqueue(tx, id, "Paketleri artık sen giriyorsun", "$name öğrencilerinin yeni paketlerini sen eklersin. Salonun sattığı paketleri salon yönetir.")
                }
            }
        }
    }

    /** Hoca daveti: tek kullanımlık, 7 gün geçerli. Hoca tek kodla seçilen şubelerin hepsine bağlanır. */
    fun inviteTrainer(me: User, gymId: UUID, body: InviteTrainerRequest): GymInviteView {
        requireManager(me, gymId)
        requireCanInvite(me)
        val others = body.otherGymIds.orEmpty().toSet() - gymId
        if (!managedBranches(me, gymId).map { it.id }.containsAll(others)) {
            throw badRequest("invalid_branch", "Sadece yönettiğiniz şubelere hoca davet edebilirsiniz")
        }
        return staffInvite(me, listOf(gymId) + others, GymRole.TRAINER)
    }

    /** Hoca ve yönetici kodu; `gymIds`in ilki davetin ana şubesi. Yetkiyi çağıran kontrol eder. */
    fun staffInvite(me: User, gymIds: List<UUID>, role: String): GymInviteView {
        val expiresAt = now().plus(STAFF_INVITE_VALIDITY)
        val code = dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            val code = insertCode(tx, me, gymIds.first(), role, expiresAt)
            val inviteId = tx.select(GYM_INVITES.ID).from(GYM_INVITES).where(GYM_INVITES.CODE.eq(code)).fetchSingle(GYM_INVITES.ID)
            gymIds.drop(1).forEach {
                tx.insertInto(GYM_INVITE_BRANCHES)
                    .set(GYM_INVITE_BRANCHES.INVITE_ID, inviteId)
                    .set(GYM_INVITE_BRANCHES.GYM_ID, it)
                    .execute()
            }
            code
        }
        return GymInviteView(code, expiresAt)
    }

    /** Yönetici, aynı kurumda yönettiği başka bir şubenin hocasını kodsuz ekler; hocaya haber gider. */
    fun addTrainer(me: User, gymId: UUID, body: AddTrainerRequest) {
        requireManager(me, gymId)
        val userId = body.userId ?: throw badRequest("invalid_body", "userId gerekli")
        val others = managedBranches(me, gymId).map { it.id } - gymId
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            GymLinks.lock(tx)
            // Hocanın salondan ayrılmasıyla sıraya girer.
            tx.select(USERS.ID).from(USERS).where(USERS.ID.eq(userId)).forUpdate().fetch()
            val known = tx.fetchExists(
                GYM_MEMBERS,
                GYM_MEMBERS.USER_ID.eq(userId).and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER)).and(GYM_MEMBERS.GYM_ID.`in`(others)),
            )
            if (!known) throw notFound("Hoca diğer şubelerinizde yok")
            if (!insertTrainer(tx, gymId, userId)) throw conflict("already_member", "Bu hoca zaten bu şubede")
            if (userId != me.id) {
                val name = tx.select(GYMS.NAME).from(GYMS).where(GYMS.ID.eq(gymId)).fetchSingle(GYMS.NAME)
                NotificationService.enqueue(tx, userId, "Yeni şubeye eklendin", "$name şubesinde grup dersi açabilirsin")
            }
            GymLinks.linkUser(tx, userId, now())
        }
    }

    /** Öğrencilerin ortak kodunu oluşturur ya da yeniler; eski kod artık çalışmaz, üyeler etkilenmez. */
    fun renewStudentCode(me: User, gymId: UUID): GymInviteView {
        requireManager(me, gymId)
        requireCanInvite(me)
        val code = dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            // Aynı anda iki yenileme sıraya girsin.
            tx.selectFrom(GYMS).where(GYMS.ID.eq(gymId)).forUpdate().fetch()
            tx.deleteFrom(GYM_INVITES).where(GYM_INVITES.GYM_ID.eq(gymId)).and(GYM_INVITES.ROLE.eq(GymRole.STUDENT)).execute()
            insertCode(tx, me, gymId, GymRole.STUDENT, expiresAt = null)
        }
        return GymInviteView(code, null)
    }

    /** Bağlanılan şubeleri döndürür; hoca kodu birden fazla şube için olabilir. Telefon zorunludur, salon yönetimi görür. */
    fun join(me: User, body: JoinGymRequest): List<GymView> {
        val code = body.code?.trim()?.uppercase()?.takeIf { it.length == CODE_LENGTH }
            ?: throw badRequest("invalid_code", "Salon kodu $CODE_LENGTH karakter olmalı")
        val phone = parsePhone(body.phone)
        val joined = dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            GymLinks.lock(tx)
            val invite = tx.selectFrom(GYM_INVITES).where(GYM_INVITES.CODE.eq(code)).forUpdate().fetchOne()
                ?: throw notFound("Salon kodu bulunamadı")
            if (invite.usedAt != null) throw conflict("invite_used", "Bu kod zaten kullanılmış")
            if (invite.expiresAt?.isBefore(now()) == true) throw conflict("invite_expired", "Bu kodun süresi dolmuş")
            val branches = openGyms(
                tx,
                tx.select(GYM_INVITE_BRANCHES.GYM_ID).from(GYM_INVITE_BRANCHES)
                    .where(GYM_INVITE_BRANCHES.INVITE_ID.eq(invite.id)).fetch(GYM_INVITE_BRANCHES.GYM_ID) + invite.gymId,
            )
            // Kurum yöneticisi kodu şubeye değil kuruma aittir.
            if (branches.isEmpty() && invite.role != GymRole.ADMIN) throw conflict("gym_closed", "Bu şube kapalı")
            val added = if (invite.role == GymRole.TRAINER) {
                branches.filter { insertTrainer(tx, it, me.id) }
            } else if (invite.role != GymRole.STUDENT) {
                joinAsManager(tx, me, invite.role, invite.gymId, branches)
            } else {
                GymLinks.requireCanBeStudent(tx, me.id)
                val inserted = tx.insertInto(GYM_STUDENTS)
                    .set(GYM_STUDENTS.GYM_ID, invite.gymId)
                    .set(GYM_STUDENTS.STUDENT_ID, me.id)
                    .onConflictDoNothing().execute()
                if (inserted == 1) listOf(invite.gymId) else emptyList()
            }
            if (added.isEmpty()) throw conflict("already_member", "Bu salona zaten bağlısınız")
            if (invite.role != GymRole.STUDENT) {
                tx.update(GYM_INVITES)
                    .set(GYM_INVITES.USED_BY, me.id)
                    .set(GYM_INVITES.USED_AT, now())
                    .where(GYM_INVITES.ID.eq(invite.id))
                    .execute()
            }
            val saved = tx.select(USERS.PHONE).from(USERS).where(USERS.ID.eq(me.id)).forUpdate().fetchSingle(USERS.PHONE)
            if (phone == null && saved == null) throw badRequest("phone_required", "Salona bağlanmak için telefon numaranızı girin")
            if (phone != null) tx.update(USERS).set(USERS.PHONE, phone).where(USERS.ID.eq(me.id)).execute()
            if (invite.role == GymRole.MANAGER || invite.role == GymRole.ADMIN) {
                val what = if (invite.role == GymRole.ADMIN) "Kurum yöneticisi" else "Şube yöneticisi"
                NotificationService.enqueue(
                    tx, invite.createdBy, "${NotificationService.nameOf(tx, me.id)} yönetici oldu", "$what olarak eklendi", forManager = true,
                )
            }
            GymLinks.linkUser(tx, me.id, now())
            added
        }
        return list(me).filter { it.id in joined }
    }

    /** Yeni yönettiği şubeler; zaten bu yetkisi varsa boş. */
    private fun joinAsManager(tx: DSLContext, me: User, role: String, gymId: UUID, branches: List<UUID>): List<UUID> {
        val isStudent = tx.fetchExists(GYM_STUDENTS, GYM_STUDENTS.STUDENT_ID.eq(me.id)) ||
            tx.fetchExists(RELATIONSHIPS, RELATIONSHIPS.STUDENT_ID.eq(me.id).and(RELATIONSHIPS.STATUS.`in`("pending", "active")))
        if (isStudent) {
            throw conflict("student_cannot_be_manager", "Bu hesap öğrenci olarak kullanılıyor. Yönetici olmak için ayrı bir e-postayla hesap açın.")
        }
        if (role == GymRole.MANAGER) return branches.filter { insertManager(tx, it, me.id) }
        val organizationId = tx.select(GYMS.ORGANIZATION_ID).from(GYMS).where(GYMS.ID.eq(gymId)).fetchSingle(GYMS.ORGANIZATION_ID)!!
        if (isAdmin(tx, organizationId, me.id)) return emptyList()
        return makeAdmin(tx, organizationId, me.id)
    }

    private fun openGyms(tx: DSLContext, ids: Collection<UUID>): List<UUID> =
        tx.select(GYMS.ID).from(GYMS).where(GYMS.ID.`in`(ids)).and(GYMS.CLOSED_AT.isNull).fetch(GYMS.ID).filterNotNull()

    /**
     * Yöneticinin "Ders de veriyorum" seçimi: kendisini kodsuz, seçtiği şubelerinin hocası yapar. Kapatınca hiçbir salonda
     * hoca kalmaz; aktif öğrencisi ya da gelecek grup dersi varken kapatılamaz.
     */
    fun setTeaching(me: User, body: TeachingRequest): List<GymView> {
        val teaching = body.teaching ?: throw badRequest("invalid_teaching", "teaching alanı gerekli")
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            GymLinks.lock(tx)
            // Kapatırken kapalı şubedeki hocalık da kalkar, şube geri açılınca dönmesin.
            val roles = rolesByGym(me.id, tx, includeClosed = !teaching)
            val managed = roles.filterValues { GymRole.MANAGER in it }.keys
            if (managed.isEmpty()) throw forbidden("Bunu sadece salon yöneticisi seçebilir")
            val current = roles.filterValues { GymRole.TRAINER in it }.keys
            if (teaching) {
                val chosen = body.gymIds?.toSet() ?: managed
                if (chosen.isEmpty() || !managed.containsAll(chosen)) {
                    throw badRequest("invalid_branch", "Yönettiğiniz en az bir şubeyi seçin")
                }
                ((current intersect managed) - chosen).forEach { removeRole(tx, it, me.id, GymRole.TRAINER) }
                (chosen - current).forEach { insertTrainer(tx, it, me.id) }
                GymLinks.linkUser(tx, me.id, now())
            } else {
                val hasStudents = tx.fetchExists(
                    RELATIONSHIPS, RELATIONSHIPS.TRAINER_ID.eq(me.id).and(RELATIONSHIPS.STATUS.eq("active")),
                )
                if (hasStudents) throw conflict("has_students", "Önce öğrencilerinizle çalışmayı bitirin")
                current.forEach { removeRole(tx, it, me.id, GymRole.TRAINER) }
            }
            tx.update(USERS).set(USERS.IS_TRAINER, teaching).where(USERS.ID.eq(me.id)).execute()
        }
        return list(me)
    }

    /** Kişi kendi hoca ya da öğrenci rolünden ayrılır. */
    fun leave(me: User, gymId: UUID, body: LeaveGymRequest) {
        val gym = requireMember(me, gymId)
        val role = body.role
        if (role == null || role !in gym.roles) throw badRequest("invalid_role", "Bu salonda böyle bir rolünüz yok")
        if (role == GymRole.MANAGER) throw conflict("manager_cannot_leave", "Yönetici salondan ayrılamaz")
        removeRole(gymId, me.id, role) { tx ->
            notifyLeft(tx, gymId, me.id, role, "salondan ayrıldı")
        }
    }

    /** Yönetici hocayı ya da öğrenciyi salondan çıkarır. */
    fun removeMember(me: User, gymId: UUID, userId: UUID, role: String?) {
        requireManager(me, gymId)
        if (role != GymRole.TRAINER && role != GymRole.STUDENT) throw badRequest("invalid_role", "Rol geçersiz")
        val gym = requireMember(me, gymId)
        removeRole(gymId, userId, role) { tx ->
            if (userId != me.id) {
                val (title, body) = if (role == GymRole.TRAINER) {
                    "Artık ${gym.name} hocası değilsin" to "Yönetici seni salondan çıkardı. Öğrencilerinle çalışman sürüyor."
                } else {
                    "${gym.name} üyeliğin bitti" to "Yönetici üyeliğini sonlandırdı. Bilgi için salonla görüşebilirsin."
                }
                NotificationService.enqueue(tx, userId, title, body)
            }
        }
    }

    /** Şubenin diğer yöneticilerine haber verir. Hocanın ayrılması telefona da gider, üyeninki yalnızca listede görünür. */
    private fun notifyLeft(tx: DSLContext, gymId: UUID, userId: UUID, role: String, what: String) {
        val name = NotificationService.nameOf(tx, userId)
        val gym = tx.select(GYMS.NAME).from(GYMS).where(GYMS.ID.eq(gymId)).and(GYMS.CLOSED_AT.isNull).fetchOne(GYMS.NAME) ?: return
        val who = if (role == GymRole.TRAINER) "Hoca" else "Üye"
        tx.select(GYM_MEMBERS.USER_ID).from(GYM_MEMBERS)
            .where(GYM_MEMBERS.GYM_ID.eq(gymId)).and(GYM_MEMBERS.ROLE.eq(GymRole.MANAGER)).and(GYM_MEMBERS.USER_ID.ne(userId))
            .fetch(GYM_MEMBERS.USER_ID)
            .forEach { NotificationService.enqueue(tx, it!!, "$name $what", "$who · $gym", push = role == GymRole.TRAINER, forManager = true) }
    }

    /** Hesap silinirken: üyelikler biter, verdiği gelecek açık dersler iptal olur, katılacağı derslerden çıkar. */
    fun removeForDeletion(tx: DSLContext, userId: UUID) {
        rolesByGym(userId, tx).forEach { (gymId, roles) ->
            (roles - GymRole.MANAGER).forEach { notifyLeft(tx, gymId, userId, it, "hesabını sildi") }
        }
        GymLinks.clear(tx, RELATIONSHIPS.TRAINER_ID.eq(userId).or(RELATIONSHIPS.STUDENT_ID.eq(userId)))
        leaveClasses(tx, userId, gymId = null)
        val led = tx.select(SESSIONS.ID).from(SESSIONS)
            .where(SESSIONS.TRAINER_ID.eq(userId)).and(SESSIONS.CAPACITY.isNotNull)
            .and(SESSIONS.STATUS.eq(SessionStatus.SCHEDULED)).and(SESSIONS.STARTS_AT.gt(now()))
            .fetch(SESSIONS.ID)
        led.forEach { cancelClass(tx, it, userId, reason = null) }
        tx.deleteFrom(ORGANIZATION_ADMINS).where(ORGANIZATION_ADMINS.USER_ID.eq(userId)).execute()
        tx.deleteFrom(GYM_MEMBERS).where(GYM_MEMBERS.USER_ID.eq(userId)).execute()
        tx.deleteFrom(GYM_STUDENTS).where(GYM_STUDENTS.STUDENT_ID.eq(userId)).execute()
        tx.deleteFrom(GYM_INVITES).where(GYM_INVITES.CREATED_BY.eq(userId))
            .and(GYM_INVITES.ROLE.ne(GymRole.STUDENT)).and(GYM_INVITES.USED_AT.isNull).execute()
    }

    /** Dersi iptal eder, katılanlara (ve iptal eden başkasıysa hocaya) haber verir. Çağıran yetkiyi kontrol etmiş olmalı. */
    fun cancelClass(tx: DSLContext, id: UUID, byUserId: UUID, reason: String?) = cancelClasses(tx, listOf(id), byUserId, reason)

    /** Birden fazla ders (serinin kalanı) iptal edilince herkese tek bildirim gider; ilk ders `ids`in başında olmalı. */
    fun cancelClasses(tx: DSLContext, ids: List<UUID>, byUserId: UUID, reason: String?) {
        val why = (if (ids.size > 1) " · sonraki haftalar da" else "") + (reason?.let { " · $it" } ?: "")
        ids.flatMap { id -> cancelOne(tx, id, byUserId, reason).let { (session, people) -> people.map { it to session } } }
            .distinctBy { (userId, _) -> userId }
            .forEach { (userId, session) ->
                NotificationService.enqueue(
                    tx, userId, "Grup dersi iptal edildi",
                    "${session.title} · ${NotificationService.dayTime(session.startsAt)}$why", sessionId = session.id,
                )
            }
    }

    /** İptal edilen ders ve haber verilecekler. */
    private fun cancelOne(tx: DSLContext, id: UUID, byUserId: UUID, reason: String?): Pair<SessionsRecord, List<UUID>> {
        val session = tx.selectFrom(SESSIONS).where(SESSIONS.ID.eq(id)).forUpdate().fetchSingle()
        if (session.status != SessionStatus.SCHEDULED || !session.startsAt.toInstant().isAfter(clock.instant())) {
            throw conflict("not_cancellable", "Başlamış veya iptal edilmiş bir ders iptal edilemez")
        }
        tx.update(SESSIONS)
            .set(SESSIONS.STATUS, SessionStatus.CANCELLED)
            .set(SESSIONS.CANCELLED_BY, byUserId)
            .set(SESSIONS.CANCEL_REASON, reason)
            .set(SESSIONS.UPDATED_AT, now())
            .where(SESSIONS.ID.eq(id))
            .execute()
        val students = tx.update(SESSION_PARTICIPANTS)
            .set(SESSION_PARTICIPANTS.STATUS, "cancelled")
            .set(SESSION_PARTICIPANTS.CANCELLED_BY, byUserId)
            .where(SESSION_PARTICIPANTS.SESSION_ID.eq(id))
            .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
            .returning(SESSION_PARTICIPANTS.STUDENT_ID)
            .fetch(SESSION_PARTICIPANTS.STUDENT_ID)
        return session to (students + session.trainerId).filter { it != byUserId }.distinct()
    }

    fun requireMember(me: User, gymId: UUID): GymView =
        list(me).firstOrNull { it.id == gymId } ?: throw notFound("Salon bulunamadı")

    /** Yönetici ya da hoca; öğrenciye 403. */
    fun requireStaff(me: User, gymId: UUID): GymView {
        val gym = requireMember(me, gymId)
        if (GymRole.MANAGER !in gym.roles && GymRole.TRAINER !in gym.roles) throw forbidden()
        return gym
    }

    /** Kapalı şubeler yalnızca `includeClosed` ile gelir (raporlar, geri açma). */
    fun rolesByGym(userId: UUID, tx: DSLContext = dsl, includeClosed: Boolean = false): Map<UUID, List<String>> {
        val visible = if (includeClosed) DSL.noCondition() else GYMS.CLOSED_AT.isNull
        val staff = tx.select(GYM_MEMBERS.GYM_ID, GYM_MEMBERS.ROLE).from(GYM_MEMBERS)
            .join(GYMS).on(GYMS.ID.eq(GYM_MEMBERS.GYM_ID))
            .where(GYM_MEMBERS.USER_ID.eq(userId)).and(visible).orderBy(GYM_MEMBERS.ROLE).fetch { it.value1() to it.value2() }
        val student = tx.select(GYM_STUDENTS.GYM_ID).from(GYM_STUDENTS)
            .join(GYMS).on(GYMS.ID.eq(GYM_STUDENTS.GYM_ID))
            .where(GYM_STUDENTS.STUDENT_ID.eq(userId)).and(visible).fetch { it.value1() to GymRole.STUDENT }
        return (staff + student).groupBy({ it.first }, { it.second })
    }

    fun trainers(gymId: UUID): List<UserRef> = trainersOf(listOf(gymId))

    private fun trainersOf(gymIds: Collection<UUID>): List<UserRef> =
        dsl.selectDistinct(USERS.ID, USERS.DISPLAY_NAME).from(GYM_MEMBERS)
            .join(USERS).on(USERS.ID.eq(GYM_MEMBERS.USER_ID))
            .where(GYM_MEMBERS.GYM_ID.`in`(gymIds)).and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER))
            .orderBy(USERS.DISPLAY_NAME)
            .fetch { UserRef(it.value1(), it.value2()) }

    /** Aynı kurumda bu kişinin yönettiği açık şubeler, `gymId` dahil. */
    private fun managedBranches(me: User, gymId: UUID): List<GymRef> {
        val organizationId = dsl.select(GYMS.ORGANIZATION_ID).from(GYMS).where(GYMS.ID.eq(gymId)).fetchOne(GYMS.ORGANIZATION_ID)
        return dsl.select(GYMS.ID, GYMS.NAME).from(GYMS)
            .join(GYM_MEMBERS).on(GYM_MEMBERS.GYM_ID.eq(GYMS.ID))
            .where(GYM_MEMBERS.USER_ID.eq(me.id)).and(GYM_MEMBERS.ROLE.eq(GymRole.MANAGER)).and(GYMS.CLOSED_AT.isNull)
            .and(if (organizationId == null) GYMS.ID.eq(gymId) else GYMS.ORGANIZATION_ID.eq(organizationId))
            .orderBy(GYMS.NAME)
            .fetch { GymRef(it.value1(), it.value2()) }
    }

    private fun insertTrainer(tx: DSLContext, gymId: UUID, userId: UUID): Boolean =
        tx.insertInto(GYM_MEMBERS)
            .set(GYM_MEMBERS.GYM_ID, gymId)
            .set(GYM_MEMBERS.USER_ID, userId)
            .set(GYM_MEMBERS.ROLE, GymRole.TRAINER)
            .onConflictDoNothing().execute() == 1

    private fun requireManager(me: User, gymId: UUID) {
        if (GymRole.MANAGER !in requireMember(me, gymId).roles) throw forbidden("Bunu sadece salon yöneticisi yapabilir")
    }

    /** Şubenin kurumunun yöneticisi değilse 403; kurumun kimliğini döndürür. */
    fun requireAdmin(me: User, gymId: UUID, includeClosed: Boolean = false): UUID {
        if (gymId !in rolesByGym(me.id, includeClosed = includeClosed)) throw notFound("Salon bulunamadı")
        val organizationId = dsl.select(GYMS.ORGANIZATION_ID).from(GYMS).where(GYMS.ID.eq(gymId)).fetchSingle(GYMS.ORGANIZATION_ID)
        if (organizationId == null || !isAdmin(dsl, organizationId, me.id)) throw forbidden(GymManagerService.ADMIN_ONLY)
        return organizationId
    }

    private fun removeRole(gymId: UUID, userId: UUID, role: String, after: (DSLContext) -> Unit) = dsl.transaction { cfg ->
        GymLinks.lock(cfg.dsl())
        removeRole(cfg.dsl(), gymId, userId, role)
        after(cfg.dsl())
    }

    /** Çağıran önce [GymLinks.lock] almış olmalı. */
    private fun removeRole(tx: DSLContext, gymId: UUID, userId: UUID, role: String) {
        val removed = if (role == GymRole.STUDENT) {
            // Derse katılma ile sıraya girer: üyelik silindikten sonra yeni katılım olmaz.
            tx.select(USERS.ID).from(USERS).where(USERS.ID.eq(userId)).forUpdate().fetch()
            leaveClasses(tx, userId, gymId)
            tx.deleteFrom(GYM_STUDENTS).where(GYM_STUDENTS.GYM_ID.eq(gymId)).and(GYM_STUDENTS.STUDENT_ID.eq(userId)).execute()
        } else {
            tx.select(USERS.ID).from(USERS).where(USERS.ID.eq(userId)).forUpdate().fetch()
            val upcoming = tx.fetchExists(
                SESSIONS,
                SESSIONS.TRAINER_ID.eq(userId).and(SESSIONS.GYM_ID.eq(gymId)).and(SESSIONS.CAPACITY.isNotNull)
                    .and(SESSIONS.STATUS.eq(SessionStatus.SCHEDULED)).and(SESSIONS.ENDS_AT.gt(now())),
            )
            if (upcoming) throw conflict("has_classes", "Önce salondaki gelecek grup derslerini iptal edin")
            // Salonun parasını aldığı dersler salondan ayrılan hocada kalmasın.
            val today = now().atZoneSameInstant(app.pt.sessions.SessionRules.ZONE).toLocalDate()
            if (GymPackages.hasOpen(tx, gymId, RELATIONSHIPS.TRAINER_ID.eq(userId), today)) {
                throw conflict("has_gym_packages", "Bu hocada salonun sattığı, bitmemiş paketler var. Önce yönetici başka hocaya aktarmalı ya da kapatmalı")
            }
            tx.deleteFrom(GYM_MEMBERS).where(GYM_MEMBERS.GYM_ID.eq(gymId)).and(GYM_MEMBERS.USER_ID.eq(userId))
                .and(GYM_MEMBERS.ROLE.eq(GymRole.TRAINER)).execute()
        }
        if (removed == 0) throw notFound("Bu kişi salonda yok")
        GymLinks.unlink(tx, gymId, userId, role, now())
    }

    /** Kişinin gelecek açık derslerdeki yerini boşaltır; `gymId` null ise tüm salonlarda. */
    private fun leaveClasses(tx: DSLContext, userId: UUID, gymId: UUID?) {
        val classes = DSL.select(SESSIONS.ID).from(SESSIONS)
            .where(SESSIONS.CAPACITY.isNotNull)
            .and(SESSIONS.STATUS.eq(SessionStatus.SCHEDULED))
            .and(SESSIONS.STARTS_AT.gt(now()))
            .let { q -> if (gymId != null) q.and(SESSIONS.GYM_ID.eq(gymId)) else q }
        tx.update(SESSION_PARTICIPANTS)
            .set(SESSION_PARTICIPANTS.STATUS, "cancelled")
            .set(SESSION_PARTICIPANTS.CANCELLED_BY, userId)
            .where(SESSION_PARTICIPANTS.STUDENT_ID.eq(userId))
            .and(SESSION_PARTICIPANTS.STATUS.ne("cancelled"))
            .and(SESSION_PARTICIPANTS.SESSION_ID.`in`(classes))
            .execute()
    }

    private fun insertCode(tx: DSLContext, me: User, gymId: UUID, role: String, expiresAt: OffsetDateTime?): String {
        repeat(5) {
            val code = (1..CODE_LENGTH).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")
            // Kod çakışması işlemi bozmasın diye hata yerine satır sayısına bakılır.
            val inserted = tx.insertInto(GYM_INVITES)
                .set(GYM_INVITES.ID, UUID.randomUUID())
                .set(GYM_INVITES.GYM_ID, gymId)
                .set(GYM_INVITES.ROLE, role)
                .set(GYM_INVITES.CODE, code)
                .set(GYM_INVITES.CREATED_BY, me.id)
                .set(GYM_INVITES.EXPIRES_AT, expiresAt)
                .onConflict(GYM_INVITES.CODE).doNothing()
                .execute()
            if (inserted == 1) return code
        }
        error("Salon kodu üretilemedi")
    }

    private fun now(): OffsetDateTime = OffsetDateTime.now(clock)

    companion object {
        /** Hoca davet kodu 6 karakter; karışmasın diye salon kodu 8. */
        const val CODE_LENGTH = 8
        private const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
        private const val MAX_BRANCHES = 50
        private val TURKISH = Locale.of("tr")
        private val STAFF_INVITE_VALIDITY: Duration = Duration.ofDays(7)

        fun isAdmin(tx: DSLContext, organizationId: UUID, userId: UUID): Boolean = tx.fetchExists(
            ORGANIZATION_ADMINS,
            ORGANIZATION_ADMINS.ORGANIZATION_ID.eq(organizationId).and(ORGANIZATION_ADMINS.USER_ID.eq(userId)),
        )

        fun insertManager(tx: DSLContext, gymId: UUID, userId: UUID): Boolean =
            tx.insertInto(GYM_MEMBERS)
                .set(GYM_MEMBERS.GYM_ID, gymId)
                .set(GYM_MEMBERS.USER_ID, userId)
                .set(GYM_MEMBERS.ROLE, GymRole.MANAGER)
                .onConflictDoNothing().execute() == 1

        /** Kurumun kapalılar dahil bütün şubelerinin yöneticisi yapar, şubeleri döndürür. Yeni şube açmayla sıraya girer. */
        fun makeAdmin(tx: DSLContext, organizationId: UUID, userId: UUID): List<UUID> {
            tx.select(ORGANIZATIONS.ID).from(ORGANIZATIONS).where(ORGANIZATIONS.ID.eq(organizationId)).forUpdate().fetch()
            tx.insertInto(ORGANIZATION_ADMINS)
                .set(ORGANIZATION_ADMINS.ORGANIZATION_ID, organizationId)
                .set(ORGANIZATION_ADMINS.USER_ID, userId)
                .onConflictDoNothing().execute()
            val ids = tx.select(GYMS.ID).from(GYMS).where(GYMS.ORGANIZATION_ID.eq(organizationId)).fetch(GYMS.ID).filterNotNull()
            ids.forEach { insertManager(tx, it, userId) }
            return ids
        }

        fun requireRoomForBranch(tx: DSLContext, organizationId: UUID) {
            if (tx.fetchCount(GYMS, GYMS.ORGANIZATION_ID.eq(organizationId).and(GYMS.CLOSED_AT.isNull)) >= MAX_BRANCHES) {
                throw conflict("too_many_branches", "Bir kurumda en fazla $MAX_BRANCHES açık şube olabilir")
            }
        }

        /** Kişinin bu şubelerden birini içeren kullanılmamış hoca kodları. */
        fun deleteTrainerCodes(tx: DSLContext, gymIds: Collection<UUID>, createdBy: UUID) {
            tx.deleteFrom(GYM_INVITES).where(GYM_INVITES.CREATED_BY.eq(createdBy)).and(GYM_INVITES.USED_AT.isNull)
                .and(GYM_INVITES.ROLE.eq(GymRole.TRAINER))
                .and(
                    GYM_INVITES.GYM_ID.`in`(gymIds).or(
                        GYM_INVITES.ID.`in`(
                            DSL.select(GYM_INVITE_BRANCHES.INVITE_ID).from(GYM_INVITE_BRANCHES).where(GYM_INVITE_BRANCHES.GYM_ID.`in`(gymIds)),
                        ),
                    ),
                ).execute()
        }
    }
}
