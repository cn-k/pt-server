package app.pt.api

import org.jooq.exception.DataAccessException
import java.sql.SQLException

/** API'nin döndürdüğü hatalar. Mesajlar kullanıcıya gösterilebilecek Türkçe metinlerdir. */
open class ApiException(val status: Int, val code: String, message: String) : RuntimeException(message)

fun badRequest(code: String, message: String) = ApiException(400, code, message)
fun unauthorized(message: String = "Oturum açmanız gerekiyor") = ApiException(401, "unauthorized", message)
fun forbidden(message: String = "Bu işlem için yetkiniz yok") = ApiException(403, "forbidden", message)
fun notFound(message: String) = ApiException(404, "not_found", message)
fun conflict(code: String, message: String) = ApiException(409, code, message)
fun tooManyRequests(code: String, message: String) = ApiException(429, code, message)

data class ErrorBody(val error: ErrorDetail)
data class ErrorDetail(val code: String, val message: String)

object SqlState {
    const val UNIQUE_VIOLATION = "23505"
    const val EXCLUSION_VIOLATION = "23P01"
}

fun DataAccessException.sqlStateOrNull(): String? {
    var cause: Throwable? = this
    while (cause != null) {
        if (cause is SQLException && cause.sqlState != null) return cause.sqlState
        cause = cause.cause
    }
    return null
}
