package app.pt.users

import app.pt.api.ApiException
import app.pt.api.SqlState
import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.sqlStateOrNull
import app.pt.api.tooManyRequests
import app.pt.auth.Principal
import app.pt.db.generated.Tables.BODY_MEASUREMENTS
import app.pt.db.generated.Tables.PARQ_RESPONSES
import app.pt.db.generated.Tables.FEEDBACK
import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.GYM_STUDENTS
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.UsersRecord
import app.pt.nutrition.NutritionService
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * `isTrainer`: kullanıcının hoca ekranlarını görme tercihi. Yetki değildir; yetki ilişkiden belirlenir.
 * `acceptsEmailRequests`: başkaları bu kişiye e-posta adresiyle bağlantı isteği gönderebilir mi (varsayılan kapalı).
 */
data class User(
    val id: UUID,
    val email: String?,
    val displayName: String,
    val isTrainer: Boolean,
    val acceptsEmailRequests: Boolean,
    val birthDate: LocalDate? = null,
    /** "female", "male", "other" veya null. */
    val gender: String? = null,
    val phone: String? = null,
    /** Boyun tek yeri; sağlık verisi rızasına bağlıdır. */
    val heightCm: BigDecimal? = null,
    /** Onaylanan gizlilik politikası sürümü; mobil güncel sürümle karşılaştırıp gerekirse yeniden onay ister. */
    val privacyAcceptedVersion: String? = null,
    /** Vücut ölçümleri (sağlık verisi) için açık rıza verildi mi? */
    val healthDataConsent: Boolean = false,
    /** E-posta adresinin bu kişiye ait olduğu doğrulandı mı (Firebase). */
    val emailVerified: Boolean = false,
    /** Hoca: atanmış programı olan öğrencilerin derslerine sıradaki antrenman dersten ~24 saat önce otomatik eklensin mi (varsayılan kapalı). */
    val autoWorkout: Boolean = false,
    /** Üye olduğu salonların yeni ders duyuruları telefona gelsin mi; kapalıyken de bildirim listesinde görünür. */
    val gymAnnouncements: Boolean = true,
)

/** Karşı tarafın profili; sadece aktif bağlantıda gösterilir. */
data class ContactProfile(
    val id: UUID,
    val displayName: String,
    val email: String?,
    val birthDate: LocalDate?,
    val gender: String?,
    val phone: String?,
    /** Yalnızca hocaya, öğrencisinin boyu; öğrenci hocasınınkini görmez. */
    val heightCm: BigDecimal? = null,
)

/** `email` yalnızca bağlantı listesinde ve bağlantı aktifken ya da bekliyorken doldurulur; diğer yerlerde null. */
data class UserRef(val id: UUID, val displayName: String, val email: String? = null)

/** Gönderilmeyen alan değişmez. Doğum tarihi ("YYYY-MM-DD"), cinsiyet, telefon ve boy için boş metin alanı temizler. */
data class UpdateMeRequest(
    val displayName: String? = null,
    val isTrainer: Boolean? = null,
    val acceptsEmailRequests: Boolean? = null,
    val birthDate: String? = null,
    val gender: String? = null,
    val phone: String? = null,
    /** cm; sağlık verisi rızası gerekir. */
    val heightCm: String? = null,
    /** true: ölçümler için açık rıza; false: rızayı geri alır ve kişinin ölçümleri ve boyu silinir. */
    val healthDataConsent: Boolean? = null,
    val autoWorkout: Boolean? = null,
    val gymAnnouncements: Boolean? = null,
)

data class PrivacyConsentRequest(val version: String?)

data class FeedbackRequest(val message: String?, val appVersion: String? = null, val platform: String? = null)

val GENDERS = setOf("female", "male", "other")
private val PHONE_PATTERN = Regex("^\\+?[0-9 ()-]{7,20}$")

val MIN_HEIGHT_CM = BigDecimal("50")
val MAX_HEIGHT_CM = BigDecimal("250")

/** "178" ya da "178,5" */
private fun parseHeight(text: String): BigDecimal =
    text.replace(',', '.').toBigDecimalOrNull()?.takeIf { it in MIN_HEIGHT_CM..MAX_HEIGHT_CM && it.stripTrailingZeros().scale() <= 1 }
        ?: throw badRequest("invalid_height", "Boy 50 ile 250 cm arasında olmalı")

/** Boşsa null, biçimi yanlışsa 400. */
fun parsePhone(text: String?): String? {
    val phone = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (phone.length > 20 || phone.count { it.isDigit() } < 7 || !PHONE_PATTERN.matches(phone)) {
        throw badRequest("invalid_phone", "Geçerli bir telefon numarası girin")
    }
    return phone
}

/**
 * `linkDevAccounts`: geliştirme ortamında Firebase'e geçerken, aynı e-postalı "dev-" hesabı yeni Firebase hesabına bağlanır
 * (deneme verisi kaybolmasın diye). Canlı ortamda kapalıdır: orada dev hesabı yoktur, olsa da e-postası doğrulanmamıştır.
 */
class UserService(private val dsl: DSLContext, private val linkDevAccounts: Boolean = false) {

    /** Token'daki kişiyi kullanıcı tablosunda bulur, yoksa oluşturur. Her API isteğinde çağrılır. */
    fun ensure(principal: Principal): User {
        val email = principal.email?.lowercase()
        val defaultName = principal.name?.takeIf { it.isNotBlank() }
            ?: email?.substringBefore('@')
            ?: "Kullanıcı"
        return try {
            dsl.insertInto(USERS)
                .set(USERS.ID, UUID.randomUUID())
                .set(USERS.FIREBASE_UID, principal.uid)
                .set(USERS.EMAIL, email)
                .set(USERS.DISPLAY_NAME, defaultName)
                .set(USERS.EMAIL_VERIFIED, principal.emailVerified)
                .onConflict(USERS.FIREBASE_UID)
                .doUpdate()
                .set(USERS.EMAIL, DSL.coalesce(DSL.`val`(email), USERS.EMAIL))
                .set(USERS.EMAIL_VERIFIED, principal.emailVerified)
                .returning()
                .fetchSingle()
                .toUser()
        } catch (e: DataAccessException) {
            if (e.sqlStateOrNull() == SqlState.UNIQUE_VIOLATION) {
                linkDevAccount(principal, email)?.let { return it }
                throw conflict("email_in_use", "Bu e-posta başka bir hesapta kullanılıyor")
            }
            throw e
        }
    }

    private fun linkDevAccount(principal: Principal, email: String?): User? {
        if (!linkDevAccounts || email == null || principal.uid.startsWith(DEV_UID_PREFIX)) return null
        return dsl.update(USERS)
            .set(USERS.FIREBASE_UID, principal.uid)
            .set(USERS.EMAIL_VERIFIED, principal.emailVerified)
            .where(DSL.lower(USERS.EMAIL).eq(email))
            .and(USERS.FIREBASE_UID.startsWith(DEV_UID_PREFIX))
            .returning()
            .fetchOne()
            ?.toUser()
    }

    companion object {
        private const val DEV_UID_PREFIX = "dev-"
    }

    fun get(id: UUID): UsersRecord? = dsl.selectFrom(USERS).where(USERS.ID.eq(id)).fetchOne()

    fun findByEmail(email: String): User? =
        dsl.selectFrom(USERS)
            .where(DSL.lower(USERS.EMAIL).eq(email.trim().lowercase()))
            .fetchOne()
            ?.toUser()

    /** Sadece gönderilen alanlar değişir; en az biri gönderilmelidir. */
    fun updateMe(user: User, request: UpdateMeRequest): User {
        val r = request
        if (listOf(r.displayName, r.isTrainer, r.acceptsEmailRequests, r.birthDate, r.gender, r.phone, r.heightCm, r.healthDataConsent, r.autoWorkout, r.gymAnnouncements).all { it == null }) {
            throw badRequest("empty_update", "Değiştirilecek bir alan gönderin")
        }
        val name = r.displayName?.trim()
        if (name != null && (name.isEmpty() || name.length > 200)) {
            throw badRequest("invalid_name", "İsim 1 ile 200 karakter arasında olmalı")
        }
        val birthDate = when (val v = r.birthDate?.trim()) {
            null -> user.birthDate
            "" -> null
            else -> {
                val date = runCatching { LocalDate.parse(v) }.getOrNull()
                if (date == null || date.isBefore(LocalDate.of(1900, 1, 1)) || date.isAfter(LocalDate.now())) {
                    throw badRequest("invalid_birth_date", "Geçerli bir doğum tarihi girin")
                }
                date
            }
        }
        val gender = when (val v = r.gender?.trim()) {
            null -> user.gender
            "" -> null
            in GENDERS -> v
            else -> throw badRequest("invalid_gender", "Cinsiyet 'female', 'male' veya 'other' olmalı")
        }
        val phone = if (r.phone == null) user.phone else parsePhone(r.phone)
        // Telefonu hiç olmayan eski üyeler profilini kaydedebilsin diye yalnızca silme engellenir.
        if (phone == null && user.phone != null && belongsToGym(user.id)) {
            throw conflict("phone_required", "Bir salona bağlıyken telefon silinemez, değiştirebilirsiniz")
        }
        val hasConsent = r.healthDataConsent ?: user.healthDataConsent
        val height = r.heightCm?.trim()?.takeIf { it.isNotEmpty() }?.let(::parseHeight)
        if (height != null && !hasConsent) {
            throw conflict("health_consent_required", "Boyunu kaydetmek için sağlık verilerin için açık rıza vermelisin.")
        }
        val healthConsentAt = when (r.healthDataConsent) {
            null -> null
            true -> dsl.select(USERS.HEALTH_CONSENT_AT).from(USERS).where(USERS.ID.eq(user.id)).fetchOne(USERS.HEALTH_CONSENT_AT)
                ?: OffsetDateTime.now()
            false -> null
        }
        return dsl.transactionResult { cfg ->
            val tx = cfg.dsl()
            if (r.healthDataConsent == false) {
                // Açık rıza geri alınınca ölçümler ve boy işlenmez: hepsi silinir.
                tx.deleteFrom(BODY_MEASUREMENTS).where(BODY_MEASUREMENTS.USER_ID.eq(user.id)).execute()
                tx.deleteFrom(PARQ_RESPONSES).where(PARQ_RESPONSES.USER_ID.eq(user.id)).execute()
                NutritionService.deleteFor(tx, user.id)
            }
            val update = tx.update(USERS)
                .set(USERS.DISPLAY_NAME, name ?: user.displayName)
            .set(USERS.IS_TRAINER, r.isTrainer ?: user.isTrainer)
            .set(USERS.ACCEPTS_EMAIL_REQUESTS, r.acceptsEmailRequests ?: user.acceptsEmailRequests)
            .set(USERS.AUTO_WORKOUT, r.autoWorkout ?: user.autoWorkout)
            .set(USERS.GYM_ANNOUNCEMENTS, r.gymAnnouncements ?: user.gymAnnouncements)
            .set(USERS.BIRTH_DATE, birthDate)
            .set(USERS.GENDER, gender)
                .set(USERS.PHONE, phone)
            // Yalnızca istenince yazılır: hocanın ya da sihirbazın bu arada kaydettiği boy ezilmesin.
            val withHeight = when {
                !hasConsent -> update.set(USERS.HEIGHT_CM, null as BigDecimal?)
                r.heightCm != null -> update.set(USERS.HEIGHT_CM, height)
                else -> update
            }
            val withConsent = if (r.healthDataConsent != null) withHeight.set(USERS.HEALTH_CONSENT_AT, healthConsentAt) else withHeight
            withConsent.where(USERS.ID.eq(user.id)).returning().fetchSingle().toUser()
        }
    }

    /** Bir salonun üyesi ya da hocası mı; bunların telefonunu salon yönetimi görür. */
    private fun belongsToGym(userId: UUID): Boolean =
        dsl.fetchExists(GYM_STUDENTS, GYM_STUDENTS.STUDENT_ID.eq(userId).and(GYM_STUDENTS.GYM_ID.`in`(openGyms()))) ||
            dsl.fetchExists(GYM_MEMBERS, GYM_MEMBERS.USER_ID.eq(userId).and(GYM_MEMBERS.ROLE.eq("trainer")).and(GYM_MEMBERS.GYM_ID.`in`(openGyms())))

    private fun openGyms() = dsl.select(GYMS.ID).from(GYMS).where(GYMS.CLOSED_AT.isNull)

    /** Gizlilik politikası ve aydınlatma metninin bu sürümünü onaylar. */
    fun acceptPrivacy(user: User, body: PrivacyConsentRequest): User {
        val version = body.version?.trim()?.takeIf { it.isNotEmpty() && it.length <= 40 }
            ?: throw badRequest("invalid_version", "Metin sürümü gerekli")
        return dsl.update(USERS)
            .set(USERS.PRIVACY_ACCEPTED_VERSION, version)
            .set(USERS.PRIVACY_ACCEPTED_AT, OffsetDateTime.now())
            .where(USERS.ID.eq(user.id))
            .returning()
            .fetchSingle()
            .toUser()
    }

    /** Uygulama içi geri bildirim; kişi başına günde en fazla 20. */
    fun submitFeedback(user: User, body: FeedbackRequest) {
        val message = body.message?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw badRequest("empty_feedback", "Geri bildirim boş olamaz")
        if (message.length > 2000) throw badRequest("feedback_too_long", "Geri bildirim en fazla 2000 karakter olabilir")
        val today = dsl.fetchCount(
            FEEDBACK,
            FEEDBACK.USER_ID.eq(user.id).and(FEEDBACK.CREATED_AT.gt(OffsetDateTime.now().minusHours(24))),
        )
        if (today >= 20) throw tooManyRequests("too_many_feedback", "Bugün çok fazla geri bildirim gönderdiniz. Yarın tekrar deneyin.")
        dsl.insertInto(FEEDBACK)
            .set(FEEDBACK.ID, UUID.randomUUID())
            .set(FEEDBACK.USER_ID, user.id)
            .set(FEEDBACK.MESSAGE, message)
            .set(FEEDBACK.APP_VERSION, body.appVersion?.take(40))
            .set(FEEDBACK.PLATFORM, body.platform?.take(20))
            .execute()
    }
}

fun UsersRecord.toUser() = User(
    id = id,
    email = email,
    displayName = displayName,
    isTrainer = isTrainer,
    acceptsEmailRequests = acceptsEmailRequests,
    birthDate = birthDate,
    gender = gender,
    phone = phone,
    heightCm = heightCm,
    privacyAcceptedVersion = privacyAcceptedVersion,
    healthDataConsent = healthConsentAt != null,
    emailVerified = emailVerified,
    autoWorkout = autoWorkout,
    gymAnnouncements = gymAnnouncements,
)

fun UsersRecord.toContactProfile() = ContactProfile(id, displayName, email, birthDate, gender, phone)

/** Ad ve soyad girilmiş mi (en az iki kelime). */
fun hasFullName(name: String): Boolean = name.trim().split(Regex("\\s+")).count { it.isNotBlank() } >= 2

/**
 * Başkalarına ulaşan işlemler (davet kodu, e-postayla davet) için: e-posta doğrulanmış ve ad soyad girilmiş olmalı.
 * Başkası adına hesap açıp öğrencileri kandırmayı zorlaştırır.
 */
fun requireCanInvite(me: User) {
    if (!me.emailVerified) {
        throw ApiException(403, "email_not_verified", "Davet göndermek için önce e-posta adresinizi doğrulayın")
    }
    if (!hasFullName(me.displayName)) {
        throw ApiException(403, "name_incomplete", "Davet göndermek için Profil'den adınızı ve soyadınızı girin")
    }
}
