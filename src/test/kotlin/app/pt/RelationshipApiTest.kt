package app.pt

import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.USERS
import app.pt.api.ApiException
import app.pt.relationships.EMAIL_REQUEST_MESSAGE
import app.pt.users.User
import app.pt.users.hasFullName
import app.pt.users.requireCanInvite
import java.util.UUID
import kotlin.test.assertFailsWith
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
        val invite = t.createInvite("hoca1@ornek.com")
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
    fun `davet kodunun hocasi oturumsuz gorunur, kod kullanilinca ad verilmez`() {
        val code = t.createInvite("onizleme-hoca@ornek.com").body["code"].asText()
        val preview = t.get("/public/invites/${code.lowercase()}", null)
        assertEquals(200, preview.status)
        assertEquals("Hoca onizleme-hoca", preview.body["trainerName"].asText())
        assertEquals(1, preview.body.size())

        assertEquals(404, t.get("/public/invites/ZZZZZZ", null).status)
        assertEquals(400, t.get("/public/invites/abc", null).status)

        t.post("/api/invites/accept", "onizleme-ogrenci@ornek.com", mapOf("code" to code))
        val used = t.get("/public/invites/$code", null)
        assertEquals(409, used.status)
        assertEquals("invite_used", used.body["error"]["code"].asText())
        assertTrue(used.body["trainerName"] == null)
    }

    @Test
    fun `hoca kendi davet kodunu kullanamaz`() {
        val code = t.createInvite("hoca2@ornek.com").body["code"].asText()
        assertEquals(400, t.post("/api/invites/accept", "hoca2@ornek.com", mapOf("code" to code)).status)
    }

    private fun emailRequest(from: String, to: String, counterpartRole: String = "student") =
        t.readyToInvite(from).let { _ -> t.post("/api/relationships", from, mapOf("email" to to, "counterpartRole" to counterpartRole)) }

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

        // Bağlantı aktifken iki taraf da birbirinin e-postasını görür.
        assertEquals("ogrenci3@ornek.com", t.get("/api/relationships", "hoca3@ornek.com").body[0]["student"]["email"].asText())
        assertEquals("hoca3@ornek.com", studentList[0]["trainer"]["email"].asText())

        // Aynı çift için ikinci istek yeni bağlantı açmaz, yanıt yine aynıdır.
        val dup = emailRequest("hoca3@ornek.com", "ogrenci3@ornek.com")
        assertEquals(202, dup.status)
        assertEquals(EMAIL_REQUEST_MESSAGE, dup.body["message"].asText())
        assertEquals(1, t.get("/api/relationships", "ogrenci3@ornek.com").body.size())

        // Bağlantı bitince e-posta gösterilmez.
        t.post("/api/relationships/$id/end", "hoca3@ornek.com")
        assertTrue(t.get("/api/relationships", "hoca3@ornek.com").body[0]["student"]["email"].isNull)
    }

    @Test
    fun `e-postasi dogrulanmamis kisiye e-postayla istek gitmez`() {
        t.patch("/api/me", "dogrulanmamis@ornek.com", mapOf("acceptsEmailRequests" to true))
        assertEquals(true, t.get("/api/me", "dogrulanmamis@ornek.com").body["emailVerified"].asBoolean())
        t.database.dsl.update(USERS).set(USERS.EMAIL_VERIFIED, false).where(USERS.EMAIL.eq("dogrulanmamis@ornek.com")).execute()

        // Yanıt aynıdır, ama istek oluşmaz: adresi sahiplenmemiş biri o adrese gelen davetleri alamaz.
        val req = emailRequest("hoca-dogrulama@ornek.com", "dogrulanmamis@ornek.com")
        assertEquals(202, req.status)
        assertEquals(EMAIL_REQUEST_MESSAGE, req.body["message"].asText())
        val count = t.database.dsl.fetchCount(
            RELATIONSHIPS.join(USERS).on(USERS.ID.eq(RELATIONSHIPS.STUDENT_ID)),
            USERS.EMAIL.eq("dogrulanmamis@ornek.com"),
        )
        assertEquals(0, count)
    }

    @Test
    fun `davet icin e-posta dogrulanmis ve ad soyad girilmis olmali`() {
        // Tek kelimelik ad (kayıtta varsayılan e-posta öneki) yetmez.
        val noName = t.post("/api/invites", "adsiz-hoca@ornek.com")
        assertEquals(403, noName.status)
        assertEquals("name_incomplete", noName.body["error"]["code"].asText())
        val noNameEmail = t.post("/api/relationships", "adsiz-hoca@ornek.com", mapOf("email" to "biri@ornek.com"))
        assertEquals("name_incomplete", noNameEmail.body["error"]["code"].asText())
        t.patch("/api/me", "adsiz-hoca@ornek.com", mapOf("displayName" to "Ayşe Yılmaz"))
        assertEquals(201, t.post("/api/invites", "adsiz-hoca@ornek.com").status)

        // Doğrulanmamış e-posta (dev modunda token hep doğrulanmış sayıldığı için kural doğrudan denenir).
        val unverified = User(UUID.randomUUID(), "x@ornek.com", "Ayşe Yılmaz", isTrainer = true, acceptsEmailRequests = false)
        assertEquals("email_not_verified", assertFailsWith<ApiException> { requireCanInvite(unverified) }.code)
        requireCanInvite(unverified.copy(emailVerified = true))
        assertTrue(hasFullName("Mert K.") && !hasFullName("  mert  "))
    }

    @Test
    fun `ogrenci hocaya e-postayla istek gonderemez`() {
        t.patch("/api/me", "hoca6@ornek.com", mapOf("acceptsEmailRequests" to true))
        val res = emailRequest("ogrenci6@ornek.com", "hoca6@ornek.com", "trainer")
        assertEquals(400, res.status)
        assertEquals("trainer_request_not_allowed", res.body["error"]["code"].asText())
        assertEquals(0, t.get("/api/relationships", "hoca6@ornek.com").body.size())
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

    @Test
    fun `kisisel bilgiler kaydedilir, temizlenir ve sadece aktif baglantida karsi tarafa gorunur`() {
        val saved = t.patch(
            "/api/me",
            "profil-ogrenci@ornek.com",
            mapOf("birthDate" to "1995-04-12", "gender" to "female", "phone" to "+90 532 000 00 00"),
        )
        assertEquals(200, saved.status, saved.body.toString())
        assertEquals("1995-04-12", saved.body["birthDate"].asText())
        assertEquals("female", saved.body["gender"].asText())

        assertEquals("invalid_birth_date", t.patch("/api/me", "profil-ogrenci@ornek.com", mapOf("birthDate" to "2999-01-01")).body["error"]["code"].asText())
        assertEquals("invalid_gender", t.patch("/api/me", "profil-ogrenci@ornek.com", mapOf("gender" to "x")).body["error"]["code"].asText())
        assertEquals("invalid_phone", t.patch("/api/me", "profil-ogrenci@ornek.com", mapOf("phone" to "abc")).body["error"]["code"].asText())

        val code = t.createInvite("profil-hoca@ornek.com").body["code"].asText()
        val relId = t.post("/api/invites/accept", "profil-ogrenci@ornek.com", mapOf("code" to code)).body["id"].asText()
        val profile = t.get("/api/relationships/$relId/profile", "profil-hoca@ornek.com").body
        assertEquals("profil-ogrenci@ornek.com", profile["email"].asText())
        assertEquals("+90 532 000 00 00", profile["phone"].asText())
        assertEquals(200, t.get("/api/relationships/$relId/profile", "profil-ogrenci@ornek.com").status)

        val cleared = t.patch("/api/me", "profil-ogrenci@ornek.com", mapOf("phone" to ""))
        assertTrue(cleared.body["phone"].isNull)
        assertEquals("female", cleared.body["gender"].asText())

        t.post("/api/relationships/$relId/end", "profil-hoca@ornek.com")
        assertEquals(409, t.get("/api/relationships/$relId/profile", "profil-hoca@ornek.com").status)
    }
}
