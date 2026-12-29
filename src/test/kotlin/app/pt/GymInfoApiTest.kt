package app.pt

import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.ORGANIZATIONS
import app.pt.db.generated.Tables.ORGANIZATION_ADMINS
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** Şube bilgileri, yeni şube açma ve salona bağlanırken zorunlu telefon. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GymInfoApiTest {
    private lateinit var t: TestApp
    private var counter = 0

    @BeforeAll
    fun setUp() {
        t = TestApp()
    }

    @AfterAll
    fun tearDown() = t.close()

    private val phone = "+90 216 000 00 00"
    private fun email(role: String) = "bilgi-$role${++counter}@ornek.com"
    private fun userId(email: String) = t.get("/api/me", email).body["id"].asText()

    private fun gym(manager: String): String {
        t.readyToInvite(manager)
        val orgId = UUID.randomUUID()
        val id = UUID.randomUUID()
        t.database.dsl.insertInto(ORGANIZATIONS).set(ORGANIZATIONS.ID, orgId).set(ORGANIZATIONS.NAME, "Kurum ${++counter}").execute()
        t.database.dsl.insertInto(GYMS).set(GYMS.ID, id).set(GYMS.ORGANIZATION_ID, orgId).set(GYMS.NAME, "Merkez").execute()
        t.database.dsl.insertInto(GYM_MEMBERS).set(GYM_MEMBERS.GYM_ID, id)
            .set(GYM_MEMBERS.USER_ID, UUID.fromString(userId(manager))).set(GYM_MEMBERS.ROLE, "manager").execute()
        t.database.dsl.insertInto(ORGANIZATION_ADMINS).set(ORGANIZATION_ADMINS.ORGANIZATION_ID, orgId)
            .set(ORGANIZATION_ADMINS.USER_ID, UUID.fromString(userId(manager))).execute()
        return "$id"
    }

    private fun trainerCode(gymId: String, manager: String) = t.post("/api/gyms/$gymId/trainer-invites", manager).body["code"].asText()
    private fun memberCode(gymId: String, manager: String) = t.post("/api/gyms/$gymId/student-code", manager).body["code"].asText()
    private fun join(who: String, code: String, phone: String? = null) = t.post("/api/gyms/join", who, mapOf("code" to code, "phone" to phone))

    @Test
    fun `yonetici sube bilgilerini duzenler, uye ve hoca gorur ama degistiremez`() {
        val manager = email("yonetici")
        val (trainer, member) = email("hoca") to email("uye")
        val id = gym(manager)
        assertEquals(200, join(trainer, trainerCode(id, manager), phone).status)
        assertEquals(200, join(member, memberCode(id, manager), phone).status)
        val body = mapOf("name" to " Moda ", "address" to "Moda Cad. 1", "phone" to phone)

        assertEquals(200, t.put("/api/gyms/$id", manager, body).status)
        listOf(manager, trainer, member).forEach { who ->
            val g = t.get("/api/gyms", who).body.single()
            assertEquals(listOf("Moda", "Moda Cad. 1", phone), listOf("name", "address", "phone").map { g[it].asText() })
        }
        assertEquals(403, t.put("/api/gyms/$id", trainer, body).status)
        assertEquals(403, t.put("/api/gyms/$id", member, body).status)
        assertEquals(404, t.put("/api/gyms/$id", email("yabanci"), body).status)
        assertEquals("phone_required", t.put("/api/gyms/$id", manager, body + ("phone" to " ")).body["error"]["code"].asText())
        assertEquals("invalid_phone", t.put("/api/gyms/$id", manager, body + ("phone" to "()()()()")).body["error"]["code"].asText())
        assertEquals("invalid_name", t.put("/api/gyms/$id", manager, body + ("name" to " ")).body["error"]["code"].asText())
    }

    @Test
    fun `yonetici ayni kuruma sube acar, baskasi acamaz`() {
        val manager = email("yonetici")
        val trainer = email("hoca")
        val id = gym(manager)
        assertEquals(200, join(trainer, trainerCode(id, manager), phone).status)
        t.put("/api/gyms/$id/packages-by", manager, mapOf("by" to "gym"))
        val body = mapOf("fromGymId" to id, "name" to "Işıklar", "phone" to phone)

        val created = t.post("/api/gyms", manager, body)
        assertEquals(201, created.status, created.body.toString())
        assertEquals(listOf("manager"), created.body["roles"].map { it.asText() })
        val detail = t.get("/api/gyms/${created.body["id"].asText()}", manager).body
        assertEquals("gym", detail["packagesBy"].asText())
        assertEquals(2, detail["branches"].size())
        // Ana şubenin hocası kodsuz eklenebilir.
        assertEquals(listOf(userId(trainer)), detail["otherTrainers"].map { it["id"].asText() })

        assertEquals("name_taken", t.post("/api/gyms", manager, body + ("name" to "ışıklar")).body["error"]["code"].asText())
        assertEquals("name_taken", t.put("/api/gyms/$id", manager, mapOf("name" to "IŞIKLAR", "phone" to phone)).body["error"]["code"].asText())
        // Kendi adını koruyarak kaydedebilir.
        assertEquals(200, t.put("/api/gyms/$id", manager, mapOf("name" to "Merkez", "phone" to phone)).status)
        assertEquals("phone_required", t.post("/api/gyms", manager, body - "phone" + ("name" to "Yeni")).body["error"]["code"].asText())
        assertEquals(403, t.post("/api/gyms", trainer, body + ("name" to "Yeni")).status)
        assertEquals(404, t.post("/api/gyms", email("yabanci"), body + ("name" to "Yeni")).status)
        assertEquals(400, t.post("/api/gyms", manager, body - "fromGymId").status)
    }

    @Test
    fun `salona baglanmak icin telefon gerekir ve kod bosa gitmez`() {
        val manager = email("yonetici")
        val (trainer, member) = email("hoca") to email("uye")
        val id = gym(manager)
        val code = trainerCode(id, manager)
        val missing = join(trainer, code)
        assertEquals(400, missing.status)
        assertEquals("phone_required", missing.body["error"]["code"].asText())
        assertEquals("invalid_phone", join(trainer, code, "abc").body["error"]["code"].asText())
        assertEquals(0, t.get("/api/gyms", trainer).body.size())
        assertEquals(200, join(trainer, code, "+90 532 111 11 11").status)
        assertEquals("+90 532 111 11 11", t.get("/api/me", trainer).body["phone"].asText())

        // Profilinde telefonu olan yeniden girmez.
        t.patch("/api/me", member, mapOf("phone" to "+90 532 222 22 22"))
        assertEquals(200, join(member, memberCode(id, manager)).status)

        // Hocanın telefonunu yönetici görür, hocalar göremez.
        assertEquals("+90 532 111 11 11", t.get("/api/gyms/$id", manager).body["trainerContacts"][userId(trainer)]["phone"].asText())
        assertEquals(trainer, t.get("/api/gyms/$id", manager).body["trainerContacts"][userId(trainer)]["email"].asText())
        assertTrue(t.get("/api/gyms/$id", trainer).body["trainerContacts"].isEmpty)
        val card = t.get("/api/gyms/$id/students/${userId(member)}", manager).body
        assertEquals(listOf("+90 532 222 22 22", member), listOf("phone", "email").map { card[it].asText() })
    }

    @Test
    fun `salona bagliyken telefon degisir ama silinemez`() {
        val manager = email("yonetici")
        val member = email("uye")
        val id = gym(manager)
        assertEquals(200, join(member, memberCode(id, manager), phone).status)
        val removed = t.patch("/api/me", member, mapOf("phone" to ""))
        assertEquals(409, removed.status)
        assertEquals("phone_required", removed.body["error"]["code"].asText())
        assertEquals(200, t.patch("/api/me", member, mapOf("phone" to "+90 532 333 33 33")).status)
        assertEquals(204, t.post("/api/gyms/$id/leave", member, mapOf("role" to "student")).status)
        assertEquals(200, t.patch("/api/me", member, mapOf("phone" to "")).status)
    }
}
