package app.pt

import app.pt.api.ApiException
import app.pt.auth.Principal
import app.pt.users.UserService
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserLinkTest {
    private lateinit var t: TestApp

    @BeforeAll
    fun setUp() {
        t = TestApp()
    }

    @AfterAll
    fun tearDown() = t.close()

    @Test
    fun `gelistirmede dev hesabi ayni e-postali Firebase hesabina baglanir, canlida baglanmaz`() {
        val dev = UserService(t.database.dsl).ensure(Principal("dev-bagla@ornek.com", "bagla@ornek.com", null))

        // Canlı ortam: bağlama kapalı, e-posta çakışması hata verir.
        assertFailsWith<ApiException> {
            UserService(t.database.dsl).ensure(Principal("firebase-uid-1", "bagla@ornek.com", null))
        }

        // Geliştirme: aynı kayıt yeni Firebase kimliğine geçer, verisi korunur.
        val linking = UserService(t.database.dsl, linkDevAccounts = true)
        val linked = linking.ensure(Principal("firebase-uid-1", "Bagla@ornek.com", null))
        assertEquals(dev.id, linked.id)
        assertEquals(dev.id, linking.ensure(Principal("firebase-uid-1", "bagla@ornek.com", null)).id)

        // Zaten Firebase hesabı olan e-posta başka bir Firebase hesabına bağlanmaz.
        assertFailsWith<ApiException> { linking.ensure(Principal("firebase-uid-2", "bagla@ornek.com", null)) }
    }
}
