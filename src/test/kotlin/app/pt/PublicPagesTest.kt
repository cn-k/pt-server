package app.pt

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PublicPagesTest {
    private lateinit var t: TestApp

    @BeforeAll
    fun setUp() {
        t = TestApp()
    }

    @AfterAll
    fun tearDown() = t.close()

    private fun get(path: String): HttpResponse<String> = HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI("${t.baseUrl}$path")).GET().build(), HttpResponse.BodyHandlers.ofString(),
    )

    @Test
    fun `ana sayfa oturumsuz acilir ve gizlilik ile hesap silme baglantilarini verir`() {
        val home = get("/")
        assertEquals(200, home.statusCode())
        assertTrue(home.body().contains("Fitle"))
        assertTrue(home.body().contains("href=\"/privacy\""))
        assertTrue(home.body().contains("href=\"/delete-account\""))
    }

    @Test
    fun `herkese acik sayfalar oturumsuz acilir`() {
        val privacy = get("/privacy")
        assertEquals(200, privacy.statusCode())
        assertTrue(privacy.body().contains("Hangi verileri işliyoruz?"))
        assertTrue(privacy.body().contains("beslenme bilgileri"))
        assertTrue(get("/delete-account").body().contains("Hesabımı sil"))
        val invite = get("/invite/abc234")
        assertEquals(200, invite.statusCode())
        assertTrue(invite.body().contains("fitle://invite/ABC234"))
        assertTrue(get("/invite/%3Cscript%3E").body().contains("Davet bulunamadı"))
    }
}
