package app.pt

import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.ORGANIZATIONS
import app.pt.db.generated.Tables.ORGANIZATION_ADMINS
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Kurum ve şube yöneticisi, şube kapatma ve geri açma. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GymManagerApiTest {
    private lateinit var t: TestApp
    private var counter = 0

    @BeforeAll
    fun setUp() {
        t = TestApp()
    }

    @AfterAll
    fun tearDown() = t.close()

    private val phone = "+90 532 000 00 00"
    private fun email(role: String) = "yonetim-$role${++counter}@ornek.com"
    private fun userId(email: String) = t.get("/api/me", email).body["id"].asText()
    private fun code(r: Response) = r.body["error"]["code"].asText()
    private fun gymNames(who: String) = t.get("/api/gyms", who).body.map { it["name"].asText() }

    /** Kurum yöneticisi ve iki şube: Bir, İki. */
    private fun organization(admin: String): Pair<String, String> {
        t.readyToInvite(admin)
        val orgId = UUID.randomUUID()
        val dsl = t.database.dsl
        val user = UUID.fromString(userId(admin))
        dsl.insertInto(ORGANIZATIONS).set(ORGANIZATIONS.ID, orgId).set(ORGANIZATIONS.NAME, "Kurum ${++counter}").execute()
        dsl.insertInto(ORGANIZATION_ADMINS).set(ORGANIZATION_ADMINS.ORGANIZATION_ID, orgId).set(ORGANIZATION_ADMINS.USER_ID, user).execute()
        val ids = listOf("Bir", "İki").map { name ->
            val id = UUID.randomUUID()
            dsl.insertInto(GYMS).set(GYMS.ID, id).set(GYMS.ORGANIZATION_ID, orgId).set(GYMS.NAME, name).execute()
            dsl.insertInto(GYM_MEMBERS).set(GYM_MEMBERS.GYM_ID, id).set(GYM_MEMBERS.USER_ID, user).set(GYM_MEMBERS.ROLE, "manager").execute()
            "$id"
        }
        return ids[0] to ids[1]
    }

    private fun join(who: String, code: String) = t.post("/api/gyms/join", who, mapOf("code" to code, "phone" to phone))
    private fun invite(admin: String, gymId: String, body: Map<String, Any>): String {
        val r = t.post("/api/gyms/$gymId/manager-invites", admin, body)
        assertEquals(201, r.status, r.body.toString())
        return r.body["code"].asText()
    }

    private fun manager(admin: String, vararg gymIds: String): String {
        val who = email("sube")
        t.readyToInvite(who)
        assertEquals(200, join(who, invite(admin, gymIds[0], mapOf("admin" to false, "gymIds" to gymIds.toList()))).status)
        return who
    }

    private fun trainer(admin: String, vararg gymIds: String): String {
        val who = email("hoca")
        val r = t.post("/api/gyms/${gymIds[0]}/trainer-invites", admin, mapOf("otherGymIds" to gymIds.drop(1)))
        assertEquals(200, join(who, r.body["code"].asText()).status)
        return who
    }

    private fun member(admin: String, gymId: String): String {
        val who = email("uye")
        assertEquals(200, join(who, t.post("/api/gyms/$gymId/student-code", admin).body["code"].asText()).status)
        return who
    }

    private fun startsAt() = OffsetDateTime.ofInstant(Instant.now().plus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS), ZoneOffset.UTC).toString()
    private fun classBody(repeat: Boolean = false) =
        mapOf("title" to "Pilates", "capacity" to 5, "startsAt" to startsAt()) + if (repeat) mapOf("repeat" to mapOf("weekdays" to emptyList<Int>())) else emptyMap()

    @Test
    fun `sube yoneticisi yalnizca kendi subesini yonetir`() {
        val admin = email("kurum")
        val (one, two) = organization(admin)
        val code = invite(admin, two, mapOf("admin" to false, "gymIds" to listOf(one)))
        val branch = email("sube")
        t.readyToInvite(branch)
        assertEquals(200, join(branch, code).status)
        assertEquals("invite_used", code(join(email("baska"), code)))

        val gym = t.get("/api/gyms", branch).body.single()
        assertEquals("Bir", gym["name"].asText())
        assertEquals(listOf("manager"), gym["roles"].map { it.asText() })
        assertFalse(gym["admin"].asBoolean())
        assertTrue(t.get("/api/gyms", admin).body.all { it["admin"].asBoolean() })

        val info = mapOf("name" to "Bir", "phone" to phone)
        assertEquals(200, t.put("/api/gyms/$one", branch, info).status)
        assertEquals(200, t.get("/api/gyms/$one/students", branch).status)
        assertEquals(404, t.get("/api/gyms/$two/students", branch).status)
        assertEquals(404, t.get("/api/gym-reports/months?gymId=$two", branch).status)
        assertEquals(201, t.post("/api/gyms/$one/trainer-invites", branch).status)

        // Şube açma, kapatma ve yönetici işlemleri yalnızca kurum yöneticisinde.
        val access = mapOf("admin" to true)
        assertEquals(403, t.post("/api/gyms", branch, info + mapOf("fromGymId" to one, "name" to "Üç")).status)
        assertEquals(403, t.post("/api/gyms/$one/close", branch).status)
        assertEquals(403, t.get("/api/gyms/$one/managers", branch).status)
        assertEquals(403, t.post("/api/gyms/$one/manager-invites", branch, access).status)
        assertEquals(403, t.put("/api/gyms/$one/managers/${userId(branch)}", branch, access).status)
        assertEquals(403, t.delete("/api/gyms/$one/managers/${userId(admin)}", branch).status)
        val outsider = email("yabanci")
        assertEquals(404, t.get("/api/gyms/$one/managers", outsider).status)
        assertEquals(403, t.get("/api/gyms/$one/managers", trainer(admin, one)).status)

        // Başka kurumun şubesi seçilemez.
        val (foreign, _) = organization(email("kurum"))
        assertEquals("invalid_branch", code(t.post("/api/gyms/$one/manager-invites", admin, mapOf("admin" to false, "gymIds" to listOf(foreign)))))
        assertEquals("invalid_branch", code(t.post("/api/gyms/$one/manager-invites", admin, mapOf("admin" to false))))
    }

    @Test
    fun `kurum yoneticisi butun subeleri ve sonradan acilani yonetir`() {
        val admin = email("kurum")
        val (one, two) = organization(admin)
        val second = email("kurum")
        assertEquals(2, join(second, invite(admin, one, mapOf("admin" to true))).body.size())
        t.readyToInvite(second)
        val body = mapOf("fromGymId" to two, "name" to "Üç", "phone" to phone)
        assertEquals(201, t.post("/api/gyms", second, body).status)
        assertEquals(3, gymNames(admin).size)
        val branch = manager(admin, two)
        val list = t.get("/api/gyms/$one/managers", second).body
        assertEquals(3, list["branches"].size())
        assertEquals(listOf(true, true, false), list["managers"].map { it["admin"].asBoolean() })
        val last = list["managers"].last()
        assertEquals(listOf(phone, branch), listOf("phone", "email").map { last[it].asText() })
        assertEquals(listOf("İki"), last["gyms"].map { it["name"].asText() })
        assertEquals("already_member", code(join(second, invite(admin, one, mapOf("admin" to true)))))
    }

    @Test
    fun `yetki degisir ve kaldirilir, son kurum yoneticisi kalir`() {
        val admin = email("kurum")
        val (one, two) = organization(admin)
        val other = manager(admin, one)
        val path = "/api/gyms/$one/managers/${userId(other)}"
        assertEquals(204, t.put(path, admin, mapOf("admin" to false, "gymIds" to listOf(two))).status)
        assertEquals(listOf("İki"), gymNames(other))

        val self = "/api/gyms/$one/managers/${userId(admin)}"
        assertEquals("last_admin", code(t.delete(self, admin)))
        assertEquals("last_admin", code(t.put(self, admin, mapOf("admin" to false, "gymIds" to listOf(one)))))
        assertEquals(2, gymNames(admin).size)
        assertTrue(t.get("/api/gyms", admin).body.all { it["admin"].asBoolean() })

        assertEquals(204, t.put(path, admin, mapOf("admin" to true)).status)
        assertEquals(2, gymNames(other).size)
        // Yetkisi kalkanın verdiği kodlar çalışmaz.
        val managerCode = invite(other, one, mapOf("admin" to true))
        val trainerCode = t.post("/api/gyms/$one/trainer-invites", other, mapOf("otherGymIds" to listOf(two))).body["code"].asText()
        assertEquals(204, t.put(path, admin, mapOf("admin" to false, "gymIds" to listOf(one))).status)
        assertEquals(listOf("Bir"), gymNames(other))
        listOf(managerCode, trainerCode).forEach { assertEquals(404, join(email("gec"), it).status) }

        assertEquals(204, t.delete(path, admin).status)
        assertEquals(emptyList<String>(), gymNames(other))
        assertEquals(404, t.delete(path, admin).status)
    }

    @Test
    fun `ogrenci hesabi yonetici olamaz, kod bosa gitmez`() {
        val admin = email("kurum")
        val (one, _) = organization(admin)
        val code = invite(admin, one, mapOf("admin" to false, "gymIds" to listOf(one)))
        assertEquals("student_cannot_be_manager", code(join(member(admin, one), code)))
        // Hoca aynı zamanda yönetici olabilir; yöneticilik kalkınca hocalık sürer.
        val trainer = trainer(admin, one)
        assertEquals(200, join(trainer, code).status)
        assertEquals(listOf("manager", "trainer"), t.get("/api/gyms", trainer).body.single()["roles"].map { it.asText() })
        assertEquals(204, t.delete("/api/gyms/$one/managers/${userId(trainer)}", admin).status)
        assertEquals(listOf("trainer"), t.get("/api/gyms", trainer).body.single()["roles"].map { it.asText() })
    }

    @Test
    fun `gelecek dersi ya da bitmemis paketi olan ve son acik sube kapanmaz`() {
        val admin = email("kurum")
        val (one, two) = organization(admin)
        val trainer = trainer(admin, one)
        val lesson = t.post("/api/gyms/$one/classes", trainer, classBody(repeat = true))
        assertEquals(201, lesson.status, lesson.body.toString())
        assertEquals("has_classes", code(t.post("/api/gyms/$one/close", admin)))
        assertEquals(200, t.post("/api/classes/${lesson.body["id"].asText()}/cancel", trainer, mapOf("scope" to "following")).status)

        val student = member(admin, one)
        val rel = connect(trainer, student)
        assertEquals(204, t.put("/api/gyms/$one/packages-by", admin, mapOf("by" to "gym")).status)
        assertEquals(204, t.post("/api/gyms/$one/relationships/$rel/packages", admin, mapOf("credits" to 8, "price" to 100)).status)
        assertEquals("has_gym_packages", code(t.post("/api/gyms/$one/close", admin)))

        assertEquals(204, t.post("/api/gyms/$two/close", admin).status)
        assertEquals("last_branch", code(t.post("/api/gyms/$one/close", admin)))
        assertEquals(404, t.post("/api/gyms/$two/close", admin).status)
    }

    private fun connect(trainer: String, student: String): String {
        val code = t.createInvite(trainer).body["code"].asText()
        val r = t.post("/api/invites/accept", student, mapOf("code" to code))
        assertTrue(r.status in 200..201, r.body.toString())
        return r.body["id"].asText()
    }

    @Test
    fun `kapali sube her yerden kalkar, raporda kalir ve geri acilir`() {
        val admin = email("kurum")
        val (one, two) = organization(admin)
        val trainer = trainer(admin, one)
        val student = member(admin, one)
        val rel = connect(trainer, student)
        val memberCode = t.post("/api/gyms/$one/student-code", admin).body["code"].asText()
        val both = t.post("/api/gyms/$one/trainer-invites", admin, mapOf("otherGymIds" to listOf(two))).body["code"].asText()
        val lesson = t.post("/api/gyms/$one/classes", trainer, classBody()).body["id"].asText()
        assertEquals(200, t.post("/api/classes/$lesson/join", student).status)
        t.clock.now = Instant.now().plus(Duration.ofDays(4))
        try {
            t.sessions.completePastSessions()
            val month = OffsetDateTime.ofInstant(Instant.now().plus(3, ChronoUnit.DAYS), java.time.ZoneId.of("Europe/Istanbul")).toString().take(7)
            fun classesInReport(gym: String) = t.get("/api/gym-reports?month=$month$gym", admin).body["lessons"]["classes"].asInt()
            assertEquals(1, classesInReport(""))

            assertEquals(204, t.post("/api/gyms/$one/close", admin).status)
            assertEquals(listOf("İki"), gymNames(admin))
            assertEquals(emptyList<String>(), gymNames(trainer))
            assertEquals(emptyList<String>(), gymNames(student))
            assertEquals(1, classesInReport(""))
            assertEquals(1, classesInReport("&gymId=$one"))
            assertEquals(404, t.get("/api/gyms/$one", admin).status)
            assertEquals(404, t.post("/api/gyms/$one/classes", trainer, classBody()).status)
            assertEquals("gym_closed", code(join(email("uye"), memberCode)))
            // Hoca paketini kendisi ekleyebilir, öğrenci telefonunu silebilir: salonla bağ çözüldü.
            assertEquals(201, t.post("/api/relationships/$rel/packages", trainer, mapOf("credits" to 5)).status)
            assertEquals(200, t.patch("/api/me", student, mapOf("phone" to "")).status)
            // Çok şubeli kod açık şubeye bağlar.
            val late = email("hoca")
            assertEquals(200, join(late, both).status)
            assertEquals(listOf("İki"), gymNames(late))

            assertEquals(listOf(one), t.get("/api/gyms/closed", admin).body.map { it["id"].asText() })
            assertEquals(0, t.get("/api/gyms/closed", trainer).body.size())
            val twin = t.post("/api/gyms", admin, mapOf("fromGymId" to two, "name" to "Bir", "phone" to phone))
            assertEquals("name_taken", code(twin))

            assertEquals(403, t.post("/api/gyms/$one/reopen", trainer).status)
            assertEquals(200, t.post("/api/gyms/$one/reopen", admin).status)
            assertEquals("not_closed", code(t.post("/api/gyms/$one/reopen", admin)))
            assertEquals(listOf("Bir"), gymNames(student))
            val view = t.get("/api/gyms/$one/students", admin).body.single()
            assertEquals(1, view["work"].size(), view.toString())
        } finally {
            t.clock.now = Instant.now()
        }
    }
}
