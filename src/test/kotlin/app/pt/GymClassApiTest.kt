package app.pt

import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.ORGANIZATIONS
import app.pt.sessions.SessionRules
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.net.URLEncoder
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GymClassApiTest {
    private lateinit var t: TestApp
    private var counter = 0

    @BeforeAll
    fun setUp() {
        t = TestApp()
    }

    @AfterAll
    fun tearDown() = t.close()

    @BeforeEach
    fun resetClock() {
        t.clock.now = Instant.now()
    }

    private data class Gym(val id: String, val manager: String, val trainer: String, val studentCode: String)

    private fun userId(email: String): String = t.get("/api/me", email).body["id"].asText()

    private fun gym(): Gym {
        val n = ++counter
        val manager = "salon-yonetici$n@ornek.com"
        val trainer = "salon-hoca$n@ornek.com"
        t.readyToInvite(manager)
        val orgId = UUID.randomUUID()
        val gymId = UUID.randomUUID()
        t.database.dsl.insertInto(ORGANIZATIONS).set(ORGANIZATIONS.ID, orgId).set(ORGANIZATIONS.NAME, "Kurum $n").execute()
        t.database.dsl.insertInto(GYMS).set(GYMS.ID, gymId).set(GYMS.ORGANIZATION_ID, orgId).set(GYMS.NAME, "Şube $n").execute()
        t.database.dsl.insertInto(GYM_MEMBERS).set(GYM_MEMBERS.GYM_ID, gymId)
            .set(GYM_MEMBERS.USER_ID, UUID.fromString(userId(manager))).set(GYM_MEMBERS.ROLE, "manager").execute()
        val invite = t.post("/api/gyms/$gymId/trainer-invites", manager)
        assertEquals(201, invite.status, invite.body.toString())
        assertEquals(200, joinGym(trainer, invite.body["code"].asText()).status)
        val code = t.post("/api/gyms/$gymId/student-code", manager).body["code"].asText()
        return Gym("$gymId", manager, trainer, code)
    }

    /** Aynı kurumda, aynı yöneticinin ikinci şubesi. */
    private fun branch(g: Gym, manager: String = g.manager): String {
        val id = UUID.randomUUID()
        val orgId = t.database.dsl.select(GYMS.ORGANIZATION_ID).from(GYMS).where(GYMS.ID.eq(UUID.fromString(g.id)))
            .fetchOne(GYMS.ORGANIZATION_ID)
        t.database.dsl.insertInto(GYMS).set(GYMS.ID, id).set(GYMS.ORGANIZATION_ID, orgId).set(GYMS.NAME, "Ek şube ${++counter}").execute()
        t.database.dsl.insertInto(GYM_MEMBERS).set(GYM_MEMBERS.GYM_ID, id)
            .set(GYM_MEMBERS.USER_ID, UUID.fromString(userId(manager))).set(GYM_MEMBERS.ROLE, "manager").execute()
        return "$id"
    }

    private fun joinGym(email: String, code: String) = t.post("/api/gyms/join", email, mapOf("code" to code))

    private fun student(g: Gym, name: String): String {
        val email = "uye-$name-${g.id}@ornek.com"
        assertEquals(200, joinGym(email, g.studentCode).status)
        return email
    }

    private fun monday(hour: Int): ZonedDateTime {
        val day = LocalDate.now(SessionRules.ZONE).plusDays(2).with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        return ZonedDateTime.of(day, LocalTime.of(hour, 0), SessionRules.ZONE)
    }

    private fun create(g: Gym, who: String, at: ZonedDateTime, capacity: Int = 10, trainerId: String? = null) = t.post(
        "/api/gyms/${g.id}/classes", who,
        mapOf("title" to "Pilates", "startsAt" to at.toOffsetDateTime().toString(), "capacity" to capacity, "trainerId" to trainerId),
    )

    private fun lesson(g: Gym, at: ZonedDateTime = monday(10), capacity: Int = 10): String {
        val res = create(g, g.trainer, at, capacity)
        assertEquals(201, res.status, res.body.toString())
        return res.body["id"].asText()
    }

    private fun join(id: String, who: String) = t.post("/api/classes/$id/join", who)
    private fun view(id: String, who: String) = t.get("/api/classes/$id", who).body
    private fun range(at: ZonedDateTime): String {
        fun enc(z: ZonedDateTime) = URLEncoder.encode(z.toOffsetDateTime().toString(), Charsets.UTF_8)
        return "from=${enc(at.minusHours(3))}&to=${enc(at.plusHours(3))}"
    }

    @Test
    fun `hoca kodu tek kullanimlik, ogrenci kodu cok kullanimlik ve yenilenince eskisi calismaz`() {
        val g = gym()
        val code = t.post("/api/gyms/${g.id}/trainer-invites", g.manager).body["code"].asText()
        assertEquals(200, joinGym("ikinci-hoca-${g.id}@ornek.com", code).status)
        assertEquals("invite_used", joinGym("ucuncu-hoca-${g.id}@ornek.com", code).body["error"]["code"].asText())

        student(g, "a")
        val b = student(g, "b")
        assertEquals("already_member", joinGym(b, g.studentCode).body["error"]["code"].asText())
        t.post("/api/gyms/${g.id}/student-code", g.manager)
        assertEquals(404, joinGym("gec-${g.id}@ornek.com", g.studentCode).status)
        assertEquals(1, t.get("/api/gyms", b).body.size())

        t.clock.now = Instant.now()
        val late = t.post("/api/gyms/${g.id}/trainer-invites", g.manager).body["code"].asText()
        t.clock.now = Instant.now().plusSeconds(8 * 24 * 3600L)
        assertEquals("invite_expired", joinGym("gec-hoca-${g.id}@ornek.com", late).body["error"]["code"].asText())
    }

    @Test
    fun `hoca tek kodla secilen subelerin hepsine baglanir`() {
        val g = gym()
        val second = branch(g)
        val third = branch(g)
        fun invite(vararg others: String) =
            t.post("/api/gyms/${g.id}/trainer-invites", g.manager, mapOf("otherGymIds" to others.toList()))

        val trainer = "cok-subeli-${g.id}@ornek.com"
        val joined = joinGym(trainer, invite(second, g.id).body["code"].asText()).body
        assertEquals(setOf(g.id, second), joined.map { it["id"].asText() }.toSet())
        assertEquals(2, t.get("/api/gyms", trainer).body.size())

        // Zaten bağlı olduğu şube sorun olmaz, sadece yenisi eklenir; hepsine bağlıysa kod harcanmaz.
        val again = invite(second).body["code"].asText()
        assertEquals("already_member", joinGym(trainer, again).body["error"]["code"].asText())
        assertEquals(200, joinGym("baska-${g.id}@ornek.com", again).status)
        assertEquals(listOf(third), joinGym(trainer, invite(third).body["code"].asText()).body.map { it["id"].asText() })

        // Yönetmediği şube ve kendi yönettiği başka kurumun şubesi seçilemez.
        val other = gym()
        assertEquals("invalid_branch", invite(other.id).body["error"]["code"].asText())
        t.database.dsl.insertInto(GYM_MEMBERS).set(GYM_MEMBERS.GYM_ID, UUID.fromString(other.id))
            .set(GYM_MEMBERS.USER_ID, UUID.fromString(userId(g.manager))).set(GYM_MEMBERS.ROLE, "manager").execute()
        assertEquals("invalid_branch", invite(other.id).body["error"]["code"].asText())
        assertEquals("invalid_branch", invite(branch(g, other.manager)).body["error"]["code"].asText())
    }

    @Test
    fun `yonetici diger subesindeki hocayi kodsuz ekler`() {
        val g = gym()
        val second = branch(g)
        val trainerId = userId(g.trainer)
        fun add(gymId: String, who: String, id: String) = t.post("/api/gyms/$gymId/trainers", who, mapOf("userId" to id))

        val before = t.get("/api/gyms/$second", g.manager).body
        assertEquals(listOf(trainerId), before["otherTrainers"].map { it["id"].asText() })
        assertEquals(2, before["branches"].size())
        val forTrainer = t.get("/api/gyms/${g.id}", g.trainer).body
        assertEquals(0, forTrainer["branches"].size() + forTrainer["otherTrainers"].size())

        assertEquals(404, add(second, g.trainer, trainerId).status)
        assertEquals(403, add(g.id, g.trainer, trainerId).status)
        assertEquals(404, add(second, g.manager, userId(gym().trainer)).status)
        t.put("/api/me/push-token", g.trainer, mapOf("token" to "ExponentPushToken[sube$counter]"))
        while (t.notifications.sendPending() > 0) Unit
        t.push.sent.clear()
        assertEquals(204, add(second, g.manager, trainerId).status)
        while (t.notifications.sendPending() > 0) Unit
        assertEquals("Yeni şubeye eklendin", t.push.sent.single().title)
        assertEquals("already_member", add(second, g.manager, trainerId).body["error"]["code"].asText())
        assertEquals(0, t.get("/api/gyms/$second", g.manager).body["otherTrainers"].size())
        assertEquals(2, t.get("/api/gyms", g.trainer).body.size())
    }

    @Test
    fun `salon ayrintisi yetkiye gore gorunur`() {
        val g = gym()
        val s = student(g, "a")
        assertEquals(1, t.get("/api/gyms/${g.id}", g.manager).body["students"].size())
        val forTrainer = t.get("/api/gyms/${g.id}", g.trainer).body
        assertEquals(0, forTrainer["students"].size())
        assertEquals(1, forTrainer["studentCount"].asInt())
        assertEquals(403, t.get("/api/gyms/${g.id}", s).status)
        assertEquals(404, t.get("/api/gyms/${g.id}", "yabanci@ornek.com").status)
        assertEquals(403, t.post("/api/gyms/${g.id}/trainer-invites", g.trainer).status)
        assertEquals(403, t.post("/api/gyms/${g.id}/student-code", s).status)
    }

    @Test
    fun `dersi hoca kendi adina, yonetici salondaki hoca adina acar`() {
        val g = gym()
        val s = student(g, "a")
        val trainerId = userId(g.trainer)
        assertEquals(201, create(g, g.trainer, monday(10)).status)
        assertEquals(201, create(g, g.manager, monday(12), trainerId = trainerId).status)
        // Yönetici kendisi hoca değil; öğrenci ve başka hoca adına hoca açamaz.
        assertEquals("invalid_trainer", create(g, g.manager, monday(14)).body["error"]["code"].asText())
        assertEquals("invalid_trainer", create(g, g.manager, monday(14), trainerId = userId(s)).body["error"]["code"].asText())
        assertEquals(403, create(g, g.trainer, monday(14), trainerId = userId(s)).status)
        assertEquals(403, create(g, s, monday(14)).status)
        assertEquals(404, create(g, "yabanci@ornek.com", monday(14)).status)
        assertEquals("trainer_busy", create(g, g.trainer, monday(12)).body["error"]["code"].asText())
        assertEquals("invalid_capacity", create(g, g.trainer, monday(14), capacity = 0).body["error"]["code"].asText())
    }

    @Test
    fun `dersin aciklamasini katilmayan uye de gorur, bos birakilabilir`() {
        val g = gym()
        val s = student(g, "a")
        fun createWith(hour: Int, description: String?) = t.post(
            "/api/gyms/${g.id}/classes", g.trainer,
            mapOf("title" to "Yoga", "startsAt" to monday(hour).toOffsetDateTime().toString(), "capacity" to 5, "description" to description),
        )
        val id = createWith(10, "  Mat getirin.\nBaşlangıç seviyesi  ").body["id"].asText()
        assertEquals("Mat getirin.\nBaşlangıç seviyesi", view(id, s)["description"].asText())
        assertTrue(createWith(12, "  ").body["description"].isNull)
        assertEquals("invalid_description", createWith(14, "a".repeat(1001)).body["error"]["code"].asText())
    }

    @Test
    fun `uye katilir ayrilir yeniden katilir, digerlerini gormez`() {
        val g = gym()
        val a = student(g, "a")
        val b = student(g, "b")
        val id = lesson(g)

        assertEquals(200, join(id, a).status)
        assertEquals("already_joined", join(id, a).body["error"]["code"].asText())
        assertEquals(200, join(id, b).status)
        val mine = view(id, a)
        assertEquals("confirmed", mine["myStatus"].asText())
        assertEquals(2, mine["enrolled"].asInt())
        assertEquals(0, mine["participants"].size())
        assertEquals(2, view(id, g.trainer)["participants"].size())
        assertEquals(2, view(id, g.manager)["participants"].size())

        assertEquals(200, t.post("/api/classes/$id/leave", a).status)
        assertTrue(view(id, a)["myStatus"].isNull)
        assertEquals(1, view(id, g.trainer)["enrolled"].asInt())
        assertEquals(200, join(id, a).status)
        assertEquals(2, view(id, g.trainer)["enrolled"].asInt())

        assertEquals(404, join(id, "yabanci@ornek.com").status)
        assertEquals(403, join(id, g.manager).status)
        assertEquals(403, t.post("/api/classes/$id/cancel", a).status)
    }

    @Test
    fun `son yere ayni anda basanlardan sadece biri girer`() {
        val g = gym()
        val students = (1..6).map { student(g, "s$it") }
        val id = lesson(g, capacity = 2)
        val pool = Executors.newFixedThreadPool(6)
        val statuses = try {
            pool.invokeAll(students.map { Callable { join(id, it).status } }).map { it.get() }
        } finally {
            pool.shutdown()
        }
        assertEquals(2, statuses.count { it == 200 }, statuses.toString())
        assertEquals(4, statuses.count { it == 409 }, statuses.toString())
        val outside = students[statuses.indexOf(409)]
        assertFalse(view(id, outside)["canJoin"].asBoolean())
        assertEquals("class_full", join(id, outside).body["error"]["code"].asText())
    }

    @Test
    fun `acik ders birebir derslerle cakismaz ve paketten hak dusmez`() {
        val g = gym()
        val s = student(g, "a")
        val invite = t.createInvite(g.trainer).body["code"].asText()
        val rel = t.post("/api/invites/accept", s, mapOf("code" to invite)).body["id"].asText()
        assertEquals(201, t.post("/api/relationships/$rel/packages", g.trainer, mapOf("credits" to 5)).status)
        fun request(at: ZonedDateTime) =
            t.post("/api/sessions", g.trainer, mapOf("relationshipId" to rel, "startsAt" to at.toOffsetDateTime().toString()))

        val id = lesson(g)
        assertEquals(200, join(id, s).status)
        assertEquals("trainer_busy", request(monday(10)).body["error"]["code"].asText())
        assertEquals(201, request(monday(13)).status)
        assertEquals("trainer_busy", create(g, g.trainer, monday(13)).body["error"]["code"].asText())

        // Birebir ders uçlarında görünmez.
        assertEquals(404, t.get("/api/sessions/$id", g.trainer).status)
        assertEquals(404, t.get("/api/sessions/$id/workout", s).status)
        assertEquals(404, t.post("/api/sessions/$id/cancel", s).status)
        val listed = t.get("/api/sessions?${range(monday(10))}", s).body
        assertTrue(listed.none { it["id"].asText() == id })

        t.clock.now = monday(12).toInstant()
        t.sessions.completePastSessions()
        assertEquals("completed", view(id, s)["status"].asText())
        assertEquals("attended", view(id, s)["myStatus"].asText())
        val credits = t.get("/api/relationships/$rel/credits", g.trainer).body
        assertEquals(5, credits["remaining"].asInt())
        assertEquals(0, t.get("/api/relationships/$rel/metrics", g.trainer).body["completedTotal"].asInt())
    }

    @Test
    fun `ogrencinin baska dersi olan saatte katilamaz`() {
        val g = gym()
        val s = student(g, "a")
        val other = gym()
        assertEquals(200, joinGym(s, other.studentCode).status)
        assertEquals(200, join(lesson(g), s).status)
        assertEquals("student_busy", join(lesson(other), s).body["error"]["code"].asText())
    }

    @Test
    fun `yoklama ders baslayinca alinir, isaretlenmeyen gelmis sayilir`() {
        val g = gym()
        val a = student(g, "a")
        val b = student(g, "b")
        val id = lesson(g)
        join(id, a)
        join(id, b)
        fun mark(who: String) =
            t.post("/api/classes/$id/attendance", who, mapOf("studentId" to userId(a), "attended" to false))

        assertEquals("not_started", mark(g.trainer).body["error"]["code"].asText())
        t.clock.now = monday(10).plusMinutes(5).toInstant()
        assertEquals("not_leavable", t.post("/api/classes/$id/leave", b).body["error"]["code"].asText())
        assertEquals(403, mark(b).status)
        assertEquals(200, mark(g.trainer).status)
        t.clock.now = monday(12).toInstant()
        t.sessions.completePastSessions()
        assertEquals("no_show", view(id, a)["myStatus"].asText())
        assertEquals("attended", view(id, b)["myStatus"].asText())
    }

    @Test
    fun `iptal katilanlara bildirilir ve bildirim ders ekranini acar`() {
        val g = gym()
        val a = student(g, "a")
        val id = lesson(g)
        join(id, a)
        t.put("/api/me/push-token", a, mapOf("token" to "ExponentPushToken[salon${counter}]"))
        t.push.sent.clear()
        assertEquals(200, t.post("/api/classes/$id/cancel", g.manager, mapOf("reason" to "Bakım")).status)
        while (t.notifications.sendPending() > 0) Unit
        val message = t.push.sent.single()
        assertEquals("Grup dersi iptal edildi", message.title)
        assertEquals(id, message.data["classId"])
        assertEquals("cancelled", view(id, a)["status"].asText())
        // İptal edilen ders katılmayan üyenin listesinde görünmez, saat yeniden boşalır.
        val b = student(g, "b")
        assertTrue(t.get("/api/classes?${range(monday(10))}", b).body.none { it["id"].asText() == id })
        assertEquals(201, create(g, g.trainer, monday(10)).status)
    }

    @Test
    fun `salondan ayrilan ogrencinin yeri bosalir, gelecek dersi olan hoca cikarilamaz`() {
        val g = gym()
        val a = student(g, "a")
        val id = lesson(g)
        join(id, a)
        assertEquals(204, t.post("/api/gyms/${g.id}/leave", a, mapOf("role" to "student")).status)
        assertEquals(0, view(id, g.trainer)["enrolled"].asInt())
        assertEquals(403, join(id, a).status)

        val remove = "/api/gyms/${g.id}/members/${userId(g.trainer)}?role=trainer"
        assertEquals("has_classes", t.delete(remove, g.manager).body["error"]["code"].asText())
        assertEquals(200, t.post("/api/classes/$id/cancel", g.trainer).status)
        assertEquals(204, t.delete(remove, g.manager).status)
        assertEquals(404, create(g, g.trainer, monday(15)).status)
        assertEquals(409, t.post("/api/gyms/${g.id}/leave", g.manager, mapOf("role" to "manager")).status)
    }

    @Test
    fun `hesabini silen hocanin dersi iptal olur, ogrencinin yeri bosalir`() {
        val g = gym()
        val a = student(g, "a")
        val b = student(g, "b")
        val id = lesson(g)
        join(id, a)
        join(id, b)
        assertEquals(204, t.delete("/api/me", a).status)
        assertEquals(1, view(id, g.trainer)["enrolled"].asInt())
        assertEquals(204, t.delete("/api/me", g.trainer).status)
        assertEquals("cancelled", view(id, b)["status"].asText())
        assertEquals(0, t.get("/api/gyms/${g.id}", g.manager).body["trainers"].size())
    }
}
