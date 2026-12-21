package app.pt

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AppVersionGateTest {
    private lateinit var gated: TestApp
    private lateinit var open: TestApp

    @BeforeAll
    fun setUp() {
        gated = TestApp(minAppVersion = "1.2.0")
        open = TestApp()
    }

    @AfterAll
    fun tearDown() {
        gated.close()
        open.close()
    }

    @Test
    fun `en dusuk surumden eski uygulama 426 alir`() {
        val old = gated.getWithVersion("/api/me", "surum1@ornek.com", "1.1.9")
        assertEquals(426, old.status)
        assertEquals("upgrade_required", old.body["error"]["code"].asText())
        assertEquals(426, gated.getWithVersion("/api/me", "surum1@ornek.com", "0.9").status)
    }

    @Test
    fun `esit, yeni ya da surumsuz istemci gecer`() {
        assertEquals(200, gated.getWithVersion("/api/me", "surum2@ornek.com", "1.2.0").status)
        assertEquals(200, gated.getWithVersion("/api/me", "surum2@ornek.com", "1.10.0").status)
        assertEquals(200, gated.getWithVersion("/api/me", "surum2@ornek.com", "2.0").status)
        // Sürüm başlığı göndermeyen ya da anlaşılmayan istemci engellenmez.
        assertEquals(200, gated.getWithVersion("/api/me", "surum2@ornek.com", null).status)
        assertEquals(200, gated.getWithVersion("/api/me", "surum2@ornek.com", "abc").status)
    }

    @Test
    fun `kapi kapaliyken her surum gecer`() {
        assertEquals(200, open.getWithVersion("/api/me", "surum3@ornek.com", "0.0.1").status)
    }
}
