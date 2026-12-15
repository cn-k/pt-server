package app.pt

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

    @Test
    fun `e-posta ile istek gonderilir, karsi taraf kabul eder`() {
        t.get("/api/me", "ogrenci3@ornek.com") // öğrenci kayıtlı olmalı
        val req = t.post(
            "/api/relationships",
            "hoca3@ornek.com",
            mapOf("email" to "OGRENCI3@ornek.com", "counterpartRole" to "student"),
        )
        assertEquals(201, req.status)
        assertEquals("pending", req.body["status"].asText())
        assertEquals(false, req.body["canRespond"].asBoolean())
        val id = req.body["id"].asText()

        // İsteği gönderen yanıtlayamaz.
        assertEquals(403, t.post("/api/relationships/$id/respond", "hoca3@ornek.com", mapOf("accept" to true)).status)

        val studentList = t.get("/api/relationships", "ogrenci3@ornek.com").body
        assertEquals(true, studentList[0]["canRespond"].asBoolean())

        val accepted = t.post("/api/relationships/$id/respond", "ogrenci3@ornek.com", mapOf("accept" to true))
        assertEquals("active", accepted.body["status"].asText())

        // Aynı çift için ikinci istek açılamaz.
        val dup = t.post(
            "/api/relationships",
            "ogrenci3@ornek.com",
            mapOf("email" to "hoca3@ornek.com", "counterpartRole" to "trainer"),
        )
        assertEquals(409, dup.status)
    }

    @Test
    fun `kayitli olmayan e-posta 404 doner`() {
        val res = t.post(
            "/api/relationships",
            "hoca4@ornek.com",
            mapOf("email" to "yok@ornek.com", "counterpartRole" to "student"),
        )
        assertEquals(404, res.status)
    }
}
