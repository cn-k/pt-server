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
)

data class UserRef(val id: UUID, val displayName: String)

data class UpdateMeRequest(
    val displayName: String? = null,
    val isTrainer: Boolean? = null,
    val acceptsEmailRequests: Boolean? = null,
)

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

    fun findByEmail(email: String): User? =
        dsl.selectFrom(USERS)
            .where(DSL.lower(USERS.EMAIL).eq(email.trim().lowercase()))
            .fetchOne()
            ?.toUser()

    /** Sadece gönderilen alanlar değişir; en az biri gönderilmelidir. */
    fun updateMe(user: User, request: UpdateMeRequest): User {
        if (request.displayName == null && request.isTrainer == null && request.acceptsEmailRequests == null) {
            throw badRequest("empty_update", "Değiştirilecek bir alan gönderin")
        }
        val name = request.displayName?.trim()
        if (name != null && (name.isEmpty() || name.length > 200)) {
            throw badRequest("invalid_name", "İsim 1 ile 200 karakter arasında olmalı")
        }
        return dsl.update(USERS)
            .set(USERS.DISPLAY_NAME, name ?: user.displayName)
            .set(USERS.IS_TRAINER, request.isTrainer ?: user.isTrainer)
            .set(USERS.ACCEPTS_EMAIL_REQUESTS, request.acceptsEmailRequests ?: user.acceptsEmailRequests)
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
)
