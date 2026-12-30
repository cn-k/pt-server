package app.pt.config

import io.github.cdimascio.dotenv.dotenv
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

enum class AuthMode { FIREBASE, DEV }

data class DbConfig(
    val jdbcUrl: String,
    val username: String?,
    val password: String?,
)

data class AppConfig(
    val port: Int,
    val environment: String,
    val db: DbConfig,
    val authMode: AuthMode,
    val firebaseCredentials: String?,
    val inviteLinkBase: String,
    /** Expo hesabında push güvenliği açıksa gerekir; boşsa bildirimler anahtarsız gönderilir. */
    val expoAccessToken: String? = null,
    /** Bundan eski uygulama sürümleri API'ye girmez (426); boşsa kontrol kapalı. Ortam değişkeni `MIN_APP_VERSION`. */
    val minAppVersion: String? = null,
    /**
     * Hoca beslenme hedefi koyup onaylayabilir mi; kapalıysa yalnızca görür. Hukukçu onayı beklendiği için canlıda
     * `NUTRITION_TRAINER_TARGETS=true` verilmedikçe kapalıdır, diğer ortamlarda açıktır.
     */
    val nutritionTrainerTargets: Boolean = true,
    /** Herkese açık sayfalarda görünen bilgiler (gizlilik, hesap silme, davet). */
    val publicInfo: app.pt.web.PublicInfo = app.pt.web.PublicInfo(),
) {
    val isProduction: Boolean get() = environment == "production"

    companion object {
        /** Ortam değişkenlerini okur; proje kökünde bir .env dosyası varsa onu da yükler (gerçek ortam değişkenleri önceliklidir). */
        fun loadEnv(): Map<String, String> {
            val fromFile = dotenv {
                ignoreIfMissing = true
                ignoreIfMalformed = true
            }.entries().associate { it.key to it.value }
            return fromFile + System.getenv()
        }

        fun fromEnv(env: Map<String, String> = loadEnv()): AppConfig {
            val environment = env["APP_ENV"] ?: "development"
            val authMode = when ((env["AUTH_MODE"] ?: "firebase").lowercase()) {
                "dev" -> AuthMode.DEV
                "firebase" -> AuthMode.FIREBASE
                else -> error("AUTH_MODE 'firebase' veya 'dev' olmalı")
            }
            require(!(authMode == AuthMode.DEV && environment == "production")) {
                "AUTH_MODE=dev canlı ortamda (APP_ENV=production) kullanılamaz"
            }
            val databaseUrl = env["DATABASE_URL"] ?: error("DATABASE_URL tanımlı değil")
            return AppConfig(
                port = env["PORT"]?.toInt() ?: 7070,
                environment = environment,
                db = DatabaseUrl.parse(databaseUrl, env["DATABASE_USERNAME"], env["DATABASE_PASSWORD"]),
                authMode = authMode,
                firebaseCredentials = env["FIREBASE_CREDENTIALS"],
                inviteLinkBase = env["INVITE_LINK_BASE"] ?: "fitle://invite",
                expoAccessToken = env["EXPO_ACCESS_TOKEN"]?.takeIf { it.isNotBlank() },
                minAppVersion = env["MIN_APP_VERSION"]?.takeIf { it.isNotBlank() },
                nutritionTrainerTargets = env["NUTRITION_TRAINER_TARGETS"]?.takeIf { it.isNotBlank() }?.equals("true", ignoreCase = true)
                    ?: (environment != "production"),
                publicInfo = app.pt.web.PublicInfo(
                    controllerName = env["CONTROLLER_NAME"]?.takeIf { it.isNotBlank() },
                    controllerAddress = env["CONTROLLER_ADDRESS"]?.takeIf { it.isNotBlank() },
                    contactEmail = env["CONTACT_EMAIL"]?.takeIf { it.isNotBlank() },
                    hostingProvider = env["HOSTING_PROVIDER"]?.takeIf { it.isNotBlank() },
                    playStoreUrl = env["PLAY_STORE_URL"]?.takeIf { it.isNotBlank() },
                    appStoreUrl = env["APP_STORE_URL"]?.takeIf { it.isNotBlank() },
                ),
            )
        }
    }
}

object DatabaseUrl {
    /**
     * Railway'in verdiği "postgresql://kullanici:sifre@sunucu:port/veritabani" biçimini JDBC'ye çevirir.
     * "jdbc:postgresql://..." biçimi de kabul edilir; o durumda kullanıcı adı ve şifre ayrı değişkenlerden gelir.
     */
    fun parse(url: String, username: String? = null, password: String? = null): DbConfig {
        if (url.startsWith("jdbc:")) return DbConfig(url, username, password)

        val uri = URI(url)
        require(uri.scheme == "postgres" || uri.scheme == "postgresql") {
            "DATABASE_URL 'postgresql://' ile başlamalı"
        }
        val userInfo = uri.rawUserInfo?.split(":", limit = 2)
        fun decode(s: String) = URLDecoder.decode(s, StandardCharsets.UTF_8)
        val port = if (uri.port == -1) 5432 else uri.port
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        return DbConfig(
            jdbcUrl = "jdbc:postgresql://${uri.host}:$port${uri.rawPath}$query",
            username = userInfo?.getOrNull(0)?.let(::decode) ?: username,
            password = userInfo?.getOrNull(1)?.let(::decode) ?: password,
        )
    }
}
