package app.pt.auth

import app.pt.api.unauthorized
import com.google.auth.oauth2.GoogleCredentials
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import java.io.ByteArrayInputStream
import java.io.File

/** Doğrulanmış token'dan gelen kimlik bilgisi. */
/** `emailVerified`: kimlik sağlayıcısı e-postanın bu kişiye ait olduğunu doğruladı mı. */
data class Principal(val uid: String, val email: String?, val name: String?, val emailVerified: Boolean = false)

/** Mobil uygulamadan gelen token'ı doğrular. İleride başka bir kimlik sağlayıcıya geçmek sadece bu arayüzü değiştirmeyi gerektirir. */
interface TokenVerifier {
    fun verify(token: String): Principal

    /** Hesap silinince kimlik sağlayıcıdaki hesabı da siler. */
    fun deleteAccount(uid: String) {}
}

class FirebaseTokenVerifier(credentials: String) : TokenVerifier {
    private val auth: FirebaseAuth

    init {
        // FIREBASE_CREDENTIALS ya servis hesabı JSON'unun kendisi ya da dosya yoludur.
        val json = if (credentials.trimStart().startsWith("{")) credentials else File(credentials).readText()
        val options = FirebaseOptions.builder()
            .setCredentials(GoogleCredentials.fromStream(ByteArrayInputStream(json.toByteArray())))
            .build()
        val app = FirebaseApp.getApps().firstOrNull() ?: FirebaseApp.initializeApp(options)
        auth = FirebaseAuth.getInstance(app)
    }

    override fun verify(token: String): Principal = try {
        val decoded = auth.verifyIdToken(token, true)
        Principal(uid = decoded.uid, email = decoded.email, name = decoded.name, emailVerified = decoded.isEmailVerified)
    } catch (e: FirebaseAuthException) {
        throw unauthorized("Oturum geçersiz veya süresi dolmuş")
    } catch (e: IllegalArgumentException) {
        throw unauthorized("Oturum geçersiz")
    }

    override fun deleteAccount(uid: String) {
        try {
            auth.deleteUser(uid)
        } catch (e: FirebaseAuthException) {
            // Firebase'de zaten yoksa sorun değil.
            if (e.authErrorCode?.name != "USER_NOT_FOUND") throw e
        }
    }
}

/**
 * Sadece yerel geliştirme ve testler için: token "dev:eposta@ornek.com" biçimindedir, Firebase'e gidilmez.
 * Canlı ortamda açılamaz (AppConfig bunu engeller).
 */
class DevTokenVerifier : TokenVerifier {
    override fun verify(token: String): Principal {
        if (!token.startsWith("dev:")) throw unauthorized("Geliştirme modunda token 'dev:eposta' biçiminde olmalı")
        val email = token.removePrefix("dev:").trim().lowercase()
        if (!email.contains("@")) throw unauthorized("Geliştirme token'ında geçerli bir e-posta olmalı")
        // Geliştirmede e-posta sahipliği denetlenmez.
        return Principal(uid = "dev-$email", email = email, name = null, emailVerified = true)
    }
}
