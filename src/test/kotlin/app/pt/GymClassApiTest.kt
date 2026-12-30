package app.pt

import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.ORGANIZATIONS
import app.pt.sessions.SessionRules
import com.fasterxml.jackson.databind.JsonNode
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

    private fun joinGym(email: String, code: String) = t.post("/api/gyms/join", email, mapOf("code" to code, "phone" to "+90 532 000 00 00"))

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

    // --- Haftalık tekrar, düzenleme, üyeyi elle ekleme ---

    private fun iso(at: ZonedDateTime) = at.toOffsetDateTime().toString()

    private fun weekly(g: Gym, at: ZonedDateTime, repeat: Map<String, Any?>, who: String = g.trainer, trainerId: String? = null) = t.post(
        "/api/gyms/${g.id}/classes", who,
        mapOf("title" to "Yoga", "startsAt" to iso(at), "capacity" to 10, "trainerId" to trainerId, "repeat" to repeat),
    )

    /** Salonun gelecek dersleri, eskiden yeniye (liste aralığı sınırlı olduğu için parça parça). */
    private fun upcoming(g: Gym, who: String = g.manager, weeks: Int = 16): List<JsonNode> {
        fun enc(z: ZonedDateTime) = URLEncoder.encode(iso(z), Charsets.UTF_8)
        val from = t.clock.now.atZone(SessionRules.ZONE)
        return (0 until weeks step 4).flatMap { w ->
            t.get("/api/classes?from=${enc(from.plusWeeks(w.toLong()))}&to=${enc(from.plusWeeks(w + 4L))}", who).body.toList()
        }.distinctBy { it["id"].asText() }.filter { it["gym"]["id"].asText() == g.id && it["status"].asText() == "scheduled" }
    }

    private fun start(c: JsonNode): ZonedDateTime = java.time.OffsetDateTime.parse(c["startsAt"].asText()).atZoneSameInstant(SessionRules.ZONE)

    private fun edit(c: JsonNode, who: String, vararg changes: Pair<String, Any?>) = t.put(
        "/api/classes/${c["id"].asText()}", who,
        mapOf(
            "title" to c["title"].asText(), "description" to c["description"]?.takeIf { !it.isNull }?.asText(),
            "startsAt" to c["startsAt"].asText(), "durationMinutes" to 60, "capacity" to c["capacity"].asInt(),
            "trainerId" to c["trainer"]["id"].asText(),
        ) + changes,
    )

    private fun secondTrainer(g: Gym): String {
        val email = "yedek-hoca-${g.id}@ornek.com"
        val code = t.post("/api/gyms/${g.id}/trainer-invites", g.manager).body["code"].asText()
        assertEquals(200, joinGym(email, code).status)
        return email
    }

    private fun notifications(email: String): List<String> = t.database.dsl
        .select(app.pt.db.generated.Tables.NOTIFICATION_OUTBOX.TITLE).from(app.pt.db.generated.Tables.NOTIFICATION_OUTBOX)
        .where(app.pt.db.generated.Tables.NOTIFICATION_OUTBOX.USER_ID.eq(UUID.fromString(userId(email))))
        .fetch(app.pt.db.generated.Tables.NOTIFICATION_OUTBOX.TITLE).filterNotNull()

    private fun code(r: Response) = r.body["error"]["code"].asText()

    @Test
    fun `haftanin iki gunu tekrarlayan ders bitis tarihine kadar eklenir`() {
        val g = gym()
        val at = monday(19)
        val res = weekly(g, at, mapOf("weekdays" to listOf(4), "until" to at.toLocalDate().plusWeeks(3).toString()))
        assertEquals(201, res.status, res.body.toString())
        assertTrue(res.body["repeats"].asBoolean())
        assertEquals(iso(at), iso(start(res.body)))
        // Pazartesi 4 kez; perşembe son pazartesiden sonraki haftaya taşmadığı için 3 kez.
        val list = upcoming(g)
        assertEquals(mapOf(DayOfWeek.MONDAY to 4, DayOfWeek.THURSDAY to 3), list.groupingBy { start(it).dayOfWeek }.eachCount())
        assertTrue(list.all { start(it).hour == 19 })
        assertEquals("invalid_repeat_until", code(weekly(g, at, mapOf("until" to at.toLocalDate().minusDays(1).toString()))))
        assertEquals("invalid_weekdays", code(weekly(g, at, mapOf("weekdays" to listOf(8)))))
    }

    @Test
    fun `hocanin dolu oldugu hafta atlanir ve bildirilir, ilk hafta doluysa ders acilmaz`() {
        val g = gym()
        val at = monday(9)
        lesson(g, at.plusWeeks(1))
        val res = weekly(g, at, mapOf("until" to at.toLocalDate().plusWeeks(2).toString()))
        assertEquals(201, res.status, res.body.toString())
        assertEquals(listOf(at.plusWeeks(1).toInstant()), res.body["skipped"].map { java.time.OffsetDateTime.parse(it.asText()).toInstant() })
        assertEquals(2, upcoming(g).count { it["title"].asText() == "Yoga" })
        assertEquals("trainer_busy", code(weekly(g, at, mapOf("until" to null))))
        assertEquals(2, upcoming(g).count { it["title"].asText() == "Yoga" })
    }

    @Test
    fun `suresiz seri ileriye uretilir, hoca salondan ayrilinca biter`() {
        val g = gym()
        val at = monday(20)
        assertEquals(201, weekly(g, at, emptyMap()).status)
        val before = upcoming(g, weeks = 20).size
        t.clock.now = t.clock.now.plusSeconds(14 * 24 * 3600L)
        t.classes.extendSeries()
        t.classes.extendSeries()
        val all = upcoming(g, weeks = 20)
        assertEquals(before, all.size + 0, "iki hafta geçti, iki hafta eklendi")
        assertEquals(all.size, all.map { it["startsAt"].asText() }.distinct().size)

        // Kalan dersler tek tek iptal edilirse hoca ayrılabilir; seri de ona yeni ders üretmez.
        all.forEach { assertEquals(200, t.post("/api/classes/${it["id"].asText()}/cancel", g.trainer).status) }
        assertEquals(204, t.post("/api/gyms/${g.id}/leave", g.trainer, mapOf("role" to "trainer")).status)
        t.clock.now = t.clock.now.plusSeconds(28 * 24 * 3600L)
        t.classes.extendSeries()
        assertEquals(0, upcoming(g).size)
    }

    @Test
    fun `tek ders duzenlenince seri degismez, sonrakilerle duzenlenince katilanlar kalir`() {
        val g = gym()
        val a = student(g, "a")
        val at = monday(18)
        weekly(g, at, mapOf("until" to at.toLocalDate().plusWeeks(3).toString()))
        val (w0, w1, w2, w3) = upcoming(g)
        listOf(w1, w2, w3).forEach { assertEquals(200, join(it["id"].asText(), a).status) }

        // Yalnızca ikinci hafta 20:00'ye alınır.
        val one = edit(w1, g.trainer, "startsAt" to iso(at.plusWeeks(1).withHour(20)))
        assertEquals(200, one.status, one.body.toString())
        assertEquals(listOf(18, 20, 18, 18), upcoming(g).map { start(it).hour })
        assertEquals(1, notifications(a).count { it == "Grup dersinin saati değişti" })

        // İlk haftadan itibaren salı 17:00: tek başına taşınan ders yerinde kalır, adı değişir.
        val rest = edit(w0, g.trainer, "startsAt" to iso(at.plusDays(1).withHour(17)), "title" to "Akşam yogası", "scope" to "following")
        assertEquals(200, rest.status, rest.body.toString())
        val now = upcoming(g).associateBy { it["id"].asText() }
        assertEquals(
            listOf(at.plusDays(1).withHour(17), at.plusWeeks(1).withHour(20), at.plusWeeks(2).plusDays(1).withHour(17), at.plusWeeks(3).plusDays(1).withHour(17)),
            listOf(w0, w1, w2, w3).map { start(now.getValue(it["id"].asText())) },
        )
        assertTrue(now.values.all { it["title"].asText() == "Akşam yogası" })
        assertEquals(listOf(0, 1, 1, 1), listOf(w0, w1, w2, w3).map { now.getValue(it["id"].asText())["enrolled"].asInt() })
        assertEquals(2, notifications(a).count { it == "Grup dersinin saati değişti" }, "seri değişikliğinde tek bildirim")
    }

    @Test
    fun `seri bir hafta ileri alininca dersler birbiriyle cakismaz ve uretim yeni duzenden surer`() {
        val g = gym()
        val at = monday(11)
        weekly(g, at, emptyMap())
        val list = upcoming(g, weeks = 20)
        val res = edit(list[0], g.trainer, "startsAt" to iso(at.plusWeeks(1).withHour(12)), "capacity" to 7, "scope" to "following")
        assertEquals(200, res.status, res.body.toString())
        t.clock.now = t.clock.now.plusSeconds(21 * 24 * 3600L)
        t.classes.extendSeries()
        val all = upcoming(g, weeks = 20)
        assertTrue(all.all { start(it).hour == 12 && it["capacity"].asInt() == 7 && start(it).dayOfWeek == DayOfWeek.MONDAY })
        assertEquals(all.size, all.map { it["startsAt"].asText() }.distinct().size)
    }

    @Test
    fun `yerine giren hoca, yetki, kontenjan ve cakisma`() {
        val g = gym()
        val other = secondTrainer(g)
        val a = student(g, "a")
        val b = student(g, "b")
        val at = monday(15)
        weekly(g, at, mapOf("until" to at.toLocalDate().plusWeeks(1).toString()))
        val (w0, w1) = upcoming(g)
        val id = w0["id"].asText()
        join(id, a)
        join(id, b)

        assertEquals(403, edit(w0, g.trainer, "trainerId" to userId(other)).status)
        assertEquals(403, edit(w0, a).status)
        assertEquals("invalid_trainer", code(edit(w0, g.manager, "trainerId" to userId(a))))
        assertEquals("capacity_below_enrolled", code(edit(w0, g.manager, "capacity" to 1)))
        assertEquals("invalid_scope", code(edit(w0, g.manager, "scope" to "hepsi")))

        val sub = edit(w0, g.manager, "trainerId" to userId(other))
        assertEquals(200, sub.status, sub.body.toString())
        assertEquals(userId(other), sub.body["trainer"]["id"].asText())
        assertEquals(userId(g.trainer), view(w1["id"].asText(), g.manager)["trainer"]["id"].asText())
        assertEquals(2, sub.body["enrolled"].asInt())
        assertTrue("Grup dersinin hocası değişti" in notifications(a))
        assertTrue("Sana grup dersi eklendi" in notifications(other))
        assertTrue("Grup dersin başka hocaya verildi" in notifications(g.trainer))

        // Yedek hoca ikinci hafta doluysa seri değişmez, hiçbir ders yarım kalmaz.
        assertEquals(201, create(g, other, at.plusWeeks(1)).status)
        val busy = edit(view(id, g.manager), g.manager, "title" to "Yeni ad", "startsAt" to iso(at.withMinute(30)), "scope" to "following")
        assertEquals(200, busy.status, busy.body.toString())
        val clash = edit(view(w1["id"].asText(), g.manager), g.manager, "trainerId" to userId(other), "title" to "Olmaz")
        assertEquals("trainer_busy", code(clash))
        assertEquals("Yeni ad", view(w1["id"].asText(), g.manager)["title"].asText())

        t.clock.now = at.plusMinutes(40).toInstant()
        assertEquals("start_in_past", code(edit(view(id, g.manager), g.manager)))
        assertEquals("not_editable", code(edit(view(id, g.manager), g.manager, "startsAt" to iso(at.plusDays(2)))))
    }

    @Test
    fun `serinin kalani iptal edilince onceki hafta durur ve yeni ders uretilmez`() {
        val g = gym()
        val a = student(g, "a")
        val at = monday(13)
        weekly(g, at, emptyMap())
        val list = upcoming(g, weeks = 20)
        list.take(3).forEach { join(it["id"].asText(), a) }
        assertEquals(200, t.post("/api/classes/${list[1]["id"].asText()}/cancel", g.manager, mapOf("scope" to "following")).status)
        assertEquals(listOf(list[0]["id"].asText()), upcoming(g, weeks = 20).map { it["id"].asText() })
        assertEquals(1, notifications(a).count { it == "Grup dersi iptal edildi" })
        t.clock.now = t.clock.now.plusSeconds(28 * 24 * 3600L)
        t.classes.extendSeries()
        assertEquals(0, upcoming(g, weeks = 20).size)
    }

    @Test
    fun `uye elle eklenir ve cikarilir, hoca salonun butun uyelerini goremez`() {
        val g = gym()
        val a = student(g, "a")
        val b = student(g, "b")
        val c = student(g, "c")
        val id = lesson(g, monday(10), capacity = 2)
        fun add(who: String, student: String) = t.post("/api/classes/$id/participants", who, mapOf("studentId" to userId(student)))
        fun candidates(who: String) = t.get("/api/classes/$id/candidates", who).body.map { it["id"].asText() }.toSet()

        assertEquals(setOf(a, b, c).map(::userId).toSet(), candidates(g.manager))
        assertEquals(emptySet<String>(), candidates(g.trainer))
        assertEquals(404, add(g.trainer, a).status)
        assertEquals(403, add(a, b).status)
        assertEquals(403, t.get("/api/classes/$id/candidates", a).status)

        assertEquals(1, add(g.manager, a).body["enrolled"].asInt())
        assertTrue("Grup dersine eklendin" in notifications(a))
        assertEquals("already_joined", code(add(g.manager, a)))
        add(g.manager, b)
        assertEquals("class_full", code(add(g.manager, c)))
        assertEquals(404, add(g.manager, "yabanci-${g.id}@ornek.com").status)

        val removed = t.delete("/api/classes/$id/participants/${userId(b)}", g.trainer)
        assertEquals(1, removed.body["enrolled"].asInt(), removed.body.toString())
        assertTrue("Grup dersinden çıkarıldın" in notifications(b))
        // Daha önce dersine gelen üyeyi hoca da ekleyebilir.
        assertEquals(setOf(userId(b)), candidates(g.trainer))

        // Kapıda gelen, ders sürerken eklenir; bitince eklenemez.
        t.clock.now = monday(10).plusMinutes(10).toInstant()
        assertEquals(200, add(g.trainer, b).status)
        t.clock.now = monday(12).toInstant()
        assertEquals("class_over", code(t.delete("/api/classes/$id/participants/${userId(b)}", g.manager)))
    }

    // --- Duyuru ve bildirim listesi ---

    private fun inbox(who: String, profile: String? = null) =
        t.get("/api/me/notifications" + profile?.let { "?profile=$it" }.orEmpty(), who).body.toList()

    private fun unread(who: String, profile: String? = null) =
        t.get("/api/me/notifications/unread" + profile?.let { "?profile=$it" }.orEmpty(), who).body["count"].asInt()

    private fun announced(g: Gym, who: String, at: ZonedDateTime, repeat: Map<String, Any?>? = null) = t.post(
        "/api/gyms/${g.id}/classes", who,
        mapOf("title" to "Yoga", "startsAt" to iso(at), "capacity" to 10, "trainerId" to userId(g.trainer), "repeat" to repeat, "announce" to true),
    )

    @Test
    fun `yeni ders duyurusu uyelere bir kez gider, kapatan yalnizca listede gorur`() {
        val g = gym()
        val other = gym()
        val a = student(g, "a")
        val b = student(g, "b")
        val outsider = student(other, "c")
        fun news(who: String) = inbox(who).filter { it["title"].asText().startsWith("Yeni grup dersi") }
        listOf(a, b).forEach { t.put("/api/me/push-token", it, mapOf("token" to "ExponentPushToken[${it.substringBefore('@')}]")) }
        assertFalse(t.patch("/api/me", b, mapOf("gymAnnouncements" to false)).body["gymAnnouncements"].asBoolean())

        // İstenmezse duyuru yok.
        lesson(g, monday(8))
        assertEquals(0, news(a).size)

        val at = monday(19)
        val made = announced(g, g.manager, at, mapOf("weekdays" to listOf(4), "until" to at.toLocalDate().plusWeeks(3).toString()))
        assertEquals(201, made.status, made.body.toString())
        val item = news(a).single()
        assertEquals("Yeni grup dersi: Yoga", item["title"].asText())
        assertTrue(item["body"].asText().contains("her pazartesi ve perşembe 19:00"), item["body"].asText())
        assertEquals(made.body["id"].asText(), item["classId"].asText())
        assertTrue(item["sessionId"].isNull)
        assertEquals(1, news(b).size)
        assertEquals(listOf(0, 0, 0), listOf(outsider, g.trainer, g.manager).map { news(it).size })

        while (t.notifications.sendPending() > 0) Unit
        fun pushed(who: String) = t.push.sent.count { it.token == "ExponentPushToken[${who.substringBefore('@')}]" && it.title.startsWith("Yeni grup dersi") }
        assertEquals(1, pushed(a))
        assertEquals(0, pushed(b))

        // Tek ders: tarih yazar; perşembe bitişten sonraya kalıyorsa duyuruda geçmez.
        announced(g, g.trainer, monday(21))
        assertTrue(news(a).first()["body"].asText().contains("Pazartesi, 21:00"), news(a).first()["body"].asText())
        announced(g, g.trainer, monday(6), mapOf("weekdays" to listOf(4), "until" to monday(6).toLocalDate().toString()))
        assertTrue(news(a).first()["body"].asText().contains("her pazartesi 06:00"), news(a).first()["body"].asText())
    }

    @Test
    fun `bildirimler gorulene kadar okunmamis kalir ve baskasininkine dokunulmaz`() {
        val g = gym()
        val a = student(g, "a")
        val b = student(g, "b")
        announced(g, g.trainer, monday(9))
        val seen = inbox(a).first()
        assertFalse(seen["read"].asBoolean())
        announced(g, g.trainer, monday(11))
        val total = unread(a)
        assertEquals(204, t.post("/api/me/notifications/read", a, mapOf("until" to seen["createdAt"].asText())).status)
        assertEquals(1, unread(a))
        assertEquals(total, unread(b))
        assertFalse(inbox(a).first()["read"].asBoolean())
        t.post("/api/me/notifications/read", a, mapOf("until" to inbox(a).first()["createdAt"].asText()))
        assertEquals(0, unread(a))
        assertEquals(400, t.post("/api/me/notifications/read", a, emptyMap<String, Any>()).status)
        assertEquals(400, t.get("/api/me/notifications?profile=baska", a).status)
        t.clock.now = t.clock.now.plusSeconds(31 * 24 * 3600L)
        assertEquals(0, inbox(a).size)
    }

    @Test
    fun `yonetici ve hoca profilinin bildirimleri ayridir`() {
        val g = gym()
        assertEquals(201, weekly(g, monday(17), emptyMap(), who = g.manager, trainerId = userId(g.trainer)).status)
        // Serinin üretileceği ilk hafta hocanın başka dersi var.
        val last = upcoming(g, weeks = 20).maxOf { start(it) }
        lesson(g, last.plusWeeks(1))
        t.clock.now = t.clock.now.plusSeconds(14 * 24 * 3600L)
        t.classes.extendSeries()
        assertTrue(inbox(g.manager, "manager").any { it["title"].asText() == "Grup dersi eklenemedi" })
        assertFalse(inbox(g.manager, "trainer").any { it["title"].asText() == "Grup dersi eklenemedi" })
        assertTrue(unread(g.manager, "manager") >= 1)
        assertTrue(inbox(g.trainer, "trainer").any { it["title"].asText() == "Sana grup dersi eklendi" })
        assertFalse(inbox(g.trainer, "manager").any { it["title"].asText() == "Sana grup dersi eklendi" })
    }

    @Test
    fun `hoca hatirlatmayi kapatsa da katilan uyeye gider`() {
        val g = gym()
        val a = student(g, "hatirlat")
        val at = monday(10)
        val id = lesson(g, at)
        assertEquals(200, join(id, a).status)
        assertEquals(200, t.put("/api/me/notification-settings", g.trainer, mapOf("reminderMode" to "off")).status)
        fun reminded(who: String) = inbox(who).count { it["title"].asText() == "Yarın dersin var" }

        t.clock.now = at.toLocalDate().minusDays(1).atTime(21, 0).atZone(SessionRules.ZONE).toInstant()
        t.notifications.enqueueReminders()
        assertEquals(0, reminded(a))
        t.clock.now = at.toLocalDate().minusDays(1).atTime(22, 1).atZone(SessionRules.ZONE).toInstant()
        t.notifications.enqueueReminders()
        t.notifications.enqueueReminders()
        assertEquals(1, reminded(a))
        assertEquals(0, reminded(g.trainer))
    }

    @Test
    fun `iptal nedeni katilana bildirimde ve derste gorunur`() {
        val g = gym()
        val a = student(g, "neden")
        val id = lesson(g)
        join(id, a)
        assertEquals(200, t.post("/api/classes/$id/cancel", g.trainer, mapOf("reason" to " Hoca hasta ")).status)
        assertTrue(inbox(a).single { it["title"].asText() == "Grup dersi iptal edildi" }["body"].asText().endsWith("Hoca hasta"))
        assertEquals("Hoca hasta", view(id, a)["cancelReason"].asText())
    }

    @Test
    fun `saat degisince o saatte baska dersi olan uye uyarilir ve derste kalir`() {
        val g = gym()
        val other = "diger-hoca-${g.id}@ornek.com"
        joinGym(other, t.post("/api/gyms/${g.id}/trainer-invites", g.manager).body["code"].asText())
        val a = student(g, "cakisan")
        val b = student(g, "bos")
        val at = monday(10)
        weekly(g, at, emptyMap())
        val (w0, w1) = upcoming(g).take(2)
        listOf(w0, w1).forEach { w -> listOf(a, b).forEach { assertEquals(200, join(w["id"].asText(), it).status) } }
        // a: ilk hafta 15:00'te, ikinci hafta 18:00'de başka derste.
        val first = create(g, other, at.withHour(15)).body["id"].asText()
        val second = create(g, other, at.plusWeeks(1).withHour(18)).body["id"].asText()
        listOf(first, second).forEach { assertEquals(200, join(it, a).status) }
        fun last(who: String) = inbox(who).first { it["title"].asText() == "Grup dersinin saati değişti" }

        assertEquals(200, edit(w0, g.trainer, "startsAt" to iso(at.withHour(15))).status)
        assertTrue(last(a)["body"].asText().endsWith(". Bu saatte başka bir dersin var"), last(a).toString())
        assertFalse("başka bir dersin" in last(b)["body"].asText())
        assertEquals("confirmed", view(w0["id"].asText(), a)["myStatus"].asText())

        // Seri 18:00'e alınınca yalnızca ikinci hafta çakışır; tarih yazılır.
        t.clock.now = t.clock.now.plusSeconds(60)
        val moved = edit(view(w0["id"].asText(), g.trainer), g.trainer, "startsAt" to iso(at.withHour(18)), "scope" to "following")
        assertEquals(200, moved.status, moved.body.toString())
        assertTrue(last(a)["body"].asText().endsWith("18:00 saatinde başka bir dersin var"), last(a).toString())
        assertFalse("başka bir dersin" in last(b)["body"].asText())
    }
}
