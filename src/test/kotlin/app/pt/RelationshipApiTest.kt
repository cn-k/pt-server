package app.pt

import app.pt.relationships.EMAIL_REQUEST_MESSAGE
import app.pt.relationships.MAX_EMAIL_REQUESTS_PER_DAY

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RelationshipApiTest {
    private lateinit var t: TestApp

    @BeforeAll
    fun setUp() {
        t = TestApp()
    }

    @AfterAll
    fun tearDown() = t.close()

    @Test
    fun `token olmadan 401 doner`() {
        assertEquals(401, t.get("/api/me", null).status)
    }

    @Test
    fun `ilk istekte kullanici olusur ve isim guncellenir`() {
        val me = t.get("/api/me", "yeni@ornek.com")
        assertEquals(200, me.status)
        assertEquals("yeni", me.body["displayName"].asText())

        val updated = t.patch("/api/me", "yeni@ornek.com", mapOf("displayName" to "Ayşe Yılmaz"))
        assertEquals("Ayşe Yılmaz", updated.body["displayName"].asText())
        assertEquals("Ayşe Yılmaz", t.get("/api/me", "yeni@ornek.com").body["displayName"].asText())
    }

    @Test
    fun `hoca ozelligi varsayilan kapali, acilip kapatilabilir ve isim degisince korunur`() {
        val email = "hocaozellik@ornek.com"
        assertEquals(false, t.get("/api/me", email).body["isTrainer"].asBoolean())

        val on = t.patch("/api/me", email, mapOf("displayName" to "Mert Kaya", "isTrainer" to true))
        assertEquals(200, on.status)
        assertEquals(true, on.body["isTrainer"].asBoolean())

        val renamed = t.patch("/api/me", email, mapOf("displayName" to "Mert K."))
        assertEquals("Mert K.", renamed.body["displayName"].asText())
        assertEquals(true, renamed.body["isTrainer"].asBoolean())

        val off = t.patch("/api/me", email, mapOf("isTrainer" to false))
        assertEquals("Mert K.", off.body["displayName"].asText())
        assertEquals(false, t.get("/api/me", email).body["isTrainer"].asBoolean())

        assertEquals(400, t.patch("/api/me", email, emptyMap<String, Any>()).status)
        assertEquals(400, t.patch("/api/me", email, mapOf("displayName" to " ")).status)
    }

    @Test
    fun `davet koduyla ogrenci eklenir ve kod tekrar kullanilamaz`() {
        val invite = t.post("/api/invites", "hoca1@ornek.com")
        assertEquals(201, invite.status)
        val code = invite.body["code"].asText()
        assertEquals(6, code.length)
        assertTrue(invite.body["link"].asText().endsWith(code))

        val accepted = t.post("/api/invites/accept", "ogrenci1@ornek.com", mapOf("code" to code.lowercase()))
        assertEquals(200, accepted.status)
        assertEquals("active", accepted.body["status"].asText())
        assertEquals("student", accepted.body["myRole"].asText())

        val trainerView = t.get("/api/relationships", "hoca1@ornek.com").body
        assertEquals(1, trainerView.size())
        assertEquals("trainer", trainerView[0]["myRole"].asText())
        assertEquals("ogrenci1", trainerView[0]["student"]["displayName"].asText())

        val reuse = t.post("/api/invites/accept", "ogrenci2@ornek.com", mapOf("code" to code))
        assertEquals(409, reuse.status)
        assertEquals("invite_used", reuse.body["error"]["code"].asText())
    }

    @Test
    fun `hoca kendi davet kodunu kullanamaz`() {
        val code = t.post("/api/invites", "hoca2@ornek.com").body["code"].asText()
        assertEquals(400, t.post("/api/invites/accept", "hoca2@ornek.com", mapOf("code" to code)).status)
    }

    private fun emailRequest(from: String, to: String, counterpartRole: String = "student") =
        t.post("/api/relationships", from, mapOf("email" to to, "counterpartRole" to counterpartRole))

    @Test
    fun `e-posta ile istek, ayari acik kisiye iletilir ve kabul edilir`() {
        t.patch("/api/me", "ogrenci3@ornek.com", mapOf("acceptsEmailRequests" to true))
        val req = emailRequest("hoca3@ornek.com", "OGRENCI3@ornek.com")
        assertEquals(202, req.status)
        assertEquals(EMAIL_REQUEST_MESSAGE, req.body["message"].asText())

        // Gönderen bekleyen isteğini görmez; alan görür ve yanıtlar.
        assertEquals(0, t.get("/api/relationships", "hoca3@ornek.com").body.size())
        val studentList = t.get("/api/relationships", "ogrenci3@ornek.com").body
        assertEquals(1, studentList.size())
        assertEquals(true, studentList[0]["canRespond"].asBoolean())
        val id = studentList[0]["id"].asText()

        // İsteği gönderen yanıtlayamaz.
        assertEquals(403, t.post("/api/relationships/$id/respond", "hoca3@ornek.com", mapOf("accept" to true)).status)

        val accepted = t.post("/api/relationships/$id/respond", "ogrenci3@ornek.com", mapOf("accept" to true))
        assertEquals("active", accepted.body["status"].asText())
        assertEquals("active", t.get("/api/relationships", "hoca3@ornek.com").body[0]["status"].asText())

        // Aynı çift için ikinci istek yeni bağlantı açmaz, yanıt yine aynıdır.
        t.patch("/api/me", "hoca3@ornek.com", mapOf("acceptsEmailRequests" to true))
        val dup = emailRequest("ogrenci3@ornek.com", "hoca3@ornek.com", "trainer")
        assertEquals(202, dup.status)
        assertEquals(EMAIL_REQUEST_MESSAGE, dup.body["message"].asText())
        assertEquals(1, t.get("/api/relationships", "ogrenci3@ornek.com").body.size())
    }

    @Test
    fun `ayari kapali veya kayitsiz adrese istek ayni yaniti verir ve baglanti olusturmaz`() {
        t.get("/api/me", "kapali@ornek.com")
        assertEquals(false, t.get("/api/me", "kapali@ornek.com").body["acceptsEmailRequests"].asBoolean())

        val toClosed = emailRequest("hoca4@ornek.com", "kapali@ornek.com")
        val toMissing = emailRequest("hoca4@ornek.com", "yok@ornek.com")
        assertEquals(202, toClosed.status)
        assertEquals(202, toMissing.status)
        assertEquals(toClosed.body, toMissing.body)
        assertEquals(0, t.get("/api/relationships", "kapali@ornek.com").body.size())
        assertEquals(0, t.get("/api/relationships", "hoca4@ornek.com").body.size())
    }

    @Test
    fun `kendine istek ve gecersiz alanlar 400 doner`() {
        assertEquals(400, emailRequest("hoca5@ornek.com", "HOCA5@ornek.com").status)
        assertEquals(400, emailRequest("hoca5@ornek.com", "gecersiz").status)
        assertEquals(400, emailRequest("hoca5@ornek.com", "biri@ornek.com", "kurum").status)
    }

    @Test
    fun `gunluk e-postayla istek siniri asilinca 429 doner`() {
        repeat(MAX_EMAIL_REQUESTS_PER_DAY) { i ->
            assertEquals(202, emailRequest("cok@ornek.com", "hedef$i@ornek.com").status)
        }
        val over = emailRequest("cok@ornek.com", "hedef-son@ornek.com")
        assertEquals(429, over.status)
        assertEquals("too_many_requests", over.body["error"]["code"].asText())
    }

    @Test
    fun `e-postayla istek ayari acilip kapatilir`() {
        val on = t.patch("/api/me", "ayar@ornek.com", mapOf("acceptsEmailRequests" to true))
        assertEquals(true, on.body["acceptsEmailRequests"].asBoolean())
        assertEquals(false, on.body["isTrainer"].asBoolean())
        val off = t.patch("/api/me", "ayar@ornek.com", mapOf("acceptsEmailRequests" to false))
        assertEquals(false, off.body["acceptsEmailRequests"].asBoolean())
    }
}
