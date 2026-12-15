package app.pt.users

import app.pt.api.SqlState
import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.sqlStateOrNull
import app.pt.auth.Principal
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.UsersRecord
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import java.time.LocalDate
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
)

/** Karşı tarafın profili; sadece aktif bağlantıda gösterilir. */
data class ContactProfile(
    val id: UUID,
    val displayName: String,
    val email: String?,
    val birthDate: LocalDate?,
    val gender: String?,
    val phone: String?,
)

/** `email` yalnızca bağlantı listesinde ve bağlantı aktifken ya da bekliyorken doldurulur; diğer yerlerde null. */
data class UserRef(val id: UUID, val displayName: String, val email: String? = null)

/** Gönderilmeyen alan değişmez. Doğum tarihi ("YYYY-MM-DD"), cinsiyet ve telefon için boş metin alanı temizler. */
data class UpdateMeRequest(
    val displayName: String? = null,
    val isTrainer: Boolean? = null,
    val acceptsEmailRequests: Boolean? = null,
    val birthDate: String? = null,
    val gender: String? = null,
    val phone: String? = null,
)

val GENDERS = setOf("female", "male", "other")
private val PHONE_PATTERN = Regex("^\\+?[0-9 ()-]{7,20}$")

class UserService(private val dsl: DSLContext) {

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
                .onConflict(USERS.FIREBASE_UID)
                .doUpdate()
                .set(USERS.EMAIL, DSL.coalesce(DSL.`val`(email), USERS.EMAIL))
                .returning()
                .fetchSingle()
                .toUser()
        } catch (e: DataAccessException) {
            if (e.sqlStateOrNull() == SqlState.UNIQUE_VIOLATION) {
                throw conflict("email_in_use", "Bu e-posta başka bir hesapta kullanılıyor")
            }
            throw e
        }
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
        if (listOf(r.displayName, r.isTrainer, r.acceptsEmailRequests, r.birthDate, r.gender, r.phone).all { it == null }) {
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
        val phone = when (val v = r.phone?.trim()) {
            null -> user.phone
            "" -> null
            else -> if (PHONE_PATTERN.matches(v)) v else throw badRequest("invalid_phone", "Geçerli bir telefon numarası girin")
        }
        return dsl.update(USERS)
            .set(USERS.DISPLAY_NAME, name ?: user.displayName)
            .set(USERS.IS_TRAINER, r.isTrainer ?: user.isTrainer)
            .set(USERS.ACCEPTS_EMAIL_REQUESTS, r.acceptsEmailRequests ?: user.acceptsEmailRequests)
            .set(USERS.BIRTH_DATE, birthDate)
            .set(USERS.GENDER, gender)
            .set(USERS.PHONE, phone)
            .where(USERS.ID.eq(user.id))
            .returning()
            .fetchSingle()
            .toUser()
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
)

fun UsersRecord.toContactProfile() = ContactProfile(id, displayName, email, birthDate, gender, phone)
