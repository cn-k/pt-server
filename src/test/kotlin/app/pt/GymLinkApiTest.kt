package app.pt

import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.NOTIFICATION_OUTBOX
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
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.UUID

/** Aynı salondaki hoca ve öğrencinin çalışması yöneticiye görünür; "Özel öğrencim" görünmez. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GymLinkApiTest {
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

    private data class Gym(val id: String, val name: String, val manager: String, val trainerCode: String, val studentCode: String)

    private fun userId(email: String) = t.get("/api/me", email).body["id"].asText()

    /** Yöneticisi olan, henüz hocası ve üyesi olmayan şube. */
    private fun gym(manager: String = "bag-yonetici${++counter}@ornek.com"): Gym {
        val n = ++counter
        t.readyToInvite(manager)
        val orgId = UUID.randomUUID()
        val id = UUID.randomUUID()
        val name = "Salon %04d".format(n)
        t.database.dsl.insertInto(ORGANIZATIONS).set(ORGANIZATIONS.ID, orgId).set(ORGANIZATIONS.NAME, "Kurum $n").execute()
        t.database.dsl.insertInto(GYMS).set(GYMS.ID, id).set(GYMS.ORGANIZATION_ID, orgId).set(GYMS.NAME, name).execute()
        t.database.dsl.insertInto(GYM_MEMBERS).set(GYM_MEMBERS.GYM_ID, id)
            .set(GYM_MEMBERS.USER_ID, UUID.fromString(userId(manager))).set(GYM_MEMBERS.ROLE, "manager").execute()
        val trainerCode = t.post("/api/gyms/$id/trainer-invites", manager).body["code"].asText()
        val studentCode = t.post("/api/gyms/$id/student-code", manager).body["code"].asText()
        return Gym("$id", name, manager, trainerCode, studentCode)
    }

    private fun trainer() = "bag-hoca${++counter}@ornek.com"
    private fun student() = "bag-ogrenci${++counter}@ornek.com"

    private fun joinGym(who: String, code: String) {
        val r = t.post("/api/gyms/join", who, mapOf("code" to code, "phone" to "+90 532 000 00 00"))
        assertEquals(200, r.status, r.body.toString())
    }

    private fun connect(trainer: String, student: String): String {
        val code = t.createInvite(trainer).body["code"].asText()
        val r = t.post("/api/invites/accept", student, mapOf("code" to code))
        assertEquals(200, r.status, r.body.toString())
        return r.body["id"].asText()
    }

    private fun rel(id: String, who: String): JsonNode =
        t.get("/api/relationships", who).body.first { it["id"].asText() == id }

    private fun gymOf(id: String, who: String): String? = rel(id, who)["gym"]?.takeIf { !it.isNull }?.get("id")?.asText()

    private fun monday(hour: Int): ZonedDateTime {
        val day = LocalDate.now(SessionRules.ZONE).plusDays(2).with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        return ZonedDateTime.of(day, LocalTime.of(hour, 0), SessionRules.ZONE)
    }

    private fun lesson(relId: String, trainer: String, student: String, at: ZonedDateTime): String {
        val r = t.post("/api/sessions", trainer, mapOf("relationshipId" to relId, "startsAt" to at.toOffsetDateTime().toString()))
        assertEquals(201, r.status, r.body.toString())
        val id = (if (r.body.isArray) r.body[0] else r.body["sessions"]?.get(0) ?: r.body)["id"].asText()
        val accepted = t.post("/api/sessions/$id/respond", student, mapOf("accept" to true))
        assertEquals(200, accepted.status, accepted.body.toString())
        return id
    }

    private fun schedule(who: String): JsonNode {
        fun enc(z: ZonedDateTime) = URLEncoder.encode(z.toOffsetDateTime().toString(), Charsets.UTF_8)
        val r = t.get("/api/gym-schedule?from=${enc(monday(0))}&to=${enc(monday(0).plusDays(1))}", who)
        assertEquals(200, r.status, r.body.toString())
        return r.body
    }

    private fun titles(who: String): List<String> = t.database.dsl.select(NOTIFICATION_OUTBOX.TITLE).from(NOTIFICATION_OUTBOX)
        .where(NOTIFICATION_OUTBOX.USER_ID.eq(UUID.fromString(userId(who)))).fetch(NOTIFICATION_OUTBOX.TITLE)

    private fun students(g: Gym): JsonNode = t.get("/api/gyms/${g.id}/students", g.manager).body

    private fun studentPage(g: Gym, who: String): JsonNode {
        val r = t.get("/api/gyms/${g.id}/students/${userId(who)}", g.manager)
        assertEquals(200, r.status, r.body.toString())
        return r.body
    }

    private fun setGym(id: String, who: String, private: Boolean, gymId: String? = null) =
        t.put("/api/relationships/$id/gym", who, mapOf("private" to private, "gymId" to gymId))

    @Test
    fun `bag hangi sirayla katilirlarsa katilsin kurulur ve ikisine de haber gider`() {
        // Öğrenci son katılır.
        val a = gym()
        val (t1, s1) = trainer() to student()
        val r1 = connect(t1, s1)
        joinGym(t1, a.trainerCode)
        assertEquals(null, gymOf(r1, t1))
        joinGym(s1, a.studentCode)
        assertEquals(a.id, gymOf(r1, t1))
        assertEquals(a.id, gymOf(r1, s1))
        assertEquals(1, titles(s1).count { it == "Derslerin ${a.name} salonuna görünür" })
        assertEquals(1, titles(t1).count { it.endsWith("${a.name} salonuna görünür") })

        // Hoca son katılır; iki öğrencisi için tek bildirim alır.
        val b = gym()
        val t2 = trainer()
        val students = listOf(student(), student())
        val rels = students.map { connect(t2, it) }
        students.forEach { joinGym(it, b.studentCode) }
        joinGym(t2, b.trainerCode)
        rels.forEach { assertEquals(b.id, gymOf(it, t2)) }
        assertEquals(listOf("2 öğrencin ${b.name} salonuna görünür"), titles(t2).filter { "görünür" in it })

        // Çalışma, ikisi de salondayken başlar.
        val s3 = student()
        joinGym(s3, b.studentCode)
        assertEquals(b.id, gymOf(connect(t2, s3), t2))
    }

    @Test
    fun `yonetici yalnizca bag kurulduktan sonraki dersleri gorur, digerleri dolu gorunur`() {
        val g = gym()
        val (tr, st) = trainer() to student()
        val r = connect(tr, st)
        joinGym(tr, g.trainerCode)
        val id = lesson(r, tr, st, monday(10))
        var s = schedule(g.manager)
        assertEquals(0, s["lessons"].size())
        assertEquals(1, s["busy"].size())
        assertEquals(userId(tr), s["busy"][0]["trainer"]["id"].asText())
        assertEquals(g.id, s["busy"][0]["gymIds"][0].asText())
        assertFalse(s.toString().contains(userId(st)))

        joinGym(st, g.studentCode)
        s = schedule(g.manager)
        assertEquals(listOf(id), s["lessons"].map { it["id"].asText() })
        assertEquals(0, s["busy"].size())
        assertEquals(userId(st), s["lessons"][0]["students"][0]["id"].asText())
        assertEquals("scheduled", s["lessons"][0]["status"].asText())

        // Hocaya, öğrenciye ve başka salonun yöneticisine bu uç boş döner.
        listOf(tr, st, gym().manager).forEach { who ->
            assertEquals(0, schedule(who)["lessons"].size() + schedule(who)["busy"].size())
        }
        // Yönetici dersi açamaz ve değiştiremez.
        assertEquals(404, t.get("/api/sessions/$id", g.manager).status)
        assertEquals(404, t.post("/api/sessions/$id/cancel", g.manager).status)

        // Bağdan önce başlamış ders açılmaz.
        t.database.dsl.execute("UPDATE relationships SET gym_shared_from = '${monday(12).toOffsetDateTime()}' WHERE id = '$r'")
        s = schedule(g.manager)
        assertEquals(0, s["lessons"].size())
        assertEquals(1, s["busy"].size())

        t.database.dsl.execute("UPDATE relationships SET gym_shared_from = now() WHERE id = '$r'")
        assertEquals(200, t.post("/api/sessions/$id/cancel", tr).status)
        s = schedule(g.manager)
        assertEquals("cancelled", s["lessons"][0]["status"].asText())
        assertEquals(0, s["busy"].size())
    }

    @Test
    fun `ozel ogrencinin adi ve paketi gorunmez, sadece dolu saati gorunur`() {
        val g = gym()
        val (tr, st) = trainer() to student()
        val r = connect(tr, st)
        joinGym(tr, g.trainerCode)
        joinGym(st, g.studentCode)
        val lessonId = lesson(r, tr, st, monday(10))
        assertEquals(listOf(lessonId), studentPage(g, st)["lessons"].map { it["id"].asText() })

        assertEquals(403, setGym(r, st, private = true).status)
        assertEquals(400, setGym(r, tr, private = false, gymId = gym().id).status)
        val res = setGym(r, tr, private = true)
        assertEquals(200, res.status, res.body.toString())
        assertTrue(res.body["gymPrivate"].asBoolean())
        assertFalse(rel(r, st)["gymPrivate"].asBoolean())
        val s = schedule(g.manager)
        assertEquals(0, s["lessons"].size())
        assertEquals(1, s["busy"].size())
        assertFalse(s.toString().contains(userId(st)))
        // Üye olarak adı durur; hocası, dersleri ve paketi görünmez.
        assertEquals(0, students(g).single()["work"].size())
        assertEquals(0, studentPage(g, st)["lessons"].size())
        assertFalse(studentPage(g, st).toString().contains(userId(tr)))

        // Çalışma bitip yeniden başlasa da özel kalır.
        assertEquals(200, t.post("/api/relationships/$r/end", tr).status)
        assertEquals(r, connect(tr, st))
        assertEquals(null, gymOf(r, tr))

        val before = titles(st).count { "görünür" in it }
        assertEquals(g.id, setGym(r, tr, private = false).body["gym"]["id"].asText())
        assertEquals(before + 1, titles(st).count { "görünür" in it })
        // Aynı seçim tekrar bildirim göndermez.
        setGym(r, tr, private = false, gymId = g.id)
        assertEquals(before + 1, titles(st).count { "görünür" in it })
    }

    @Test
    fun `yonetici paket, kalan hak ve ucreti gorur, baskasi goremez`() {
        val g = gym()
        val (tr, st) = trainer() to student()
        val r = connect(tr, st)
        val pkg = mapOf("credits" to 5, "price" to 3000, "note" to "aramızda", "paid" to true)
        val old = t.post("/api/relationships/$r/packages", tr, pkg)
        assertEquals(201, old.status, old.body.toString())
        assertEquals(200, t.post("/api/packages/${old.body["packages"][0]["id"].asText()}/close", tr).status)
        assertEquals(201, t.post("/api/relationships/$r/packages", tr, pkg + mapOf("credits" to 10, "price" to 5000)).status)
        t.clock.now = t.clock.now.plus(Duration.ofMinutes(5))
        joinGym(tr, g.trainerCode)
        joinGym(st, g.studentCode)
        lesson(r, tr, st, monday(10))

        val res = t.get("/api/gyms/${g.id}/students", g.manager)
        assertEquals(200, res.status, res.body.toString())
        val one = res.body.single()["work"].single()
        assertEquals(9, one["remaining"].asInt())
        // Bağdan önce kapatılmış paket görünmez, süren paket görünür.
        assertEquals(1, one["packages"].size())
        assertEquals(5000, one["packages"][0]["price"].asInt())
        assertTrue(one["packages"][0]["paid"].asBoolean())
        assertFalse(res.body.toString().contains("aramızda"))

        assertEquals(403, t.get("/api/gyms/${g.id}/students", tr).status)
        assertEquals(403, t.get("/api/gyms/${g.id}/students", st).status)
        assertEquals(404, t.get("/api/gyms/${g.id}/students", gym().manager).status)
        assertEquals(404, t.get("/api/relationships/$r/credits", g.manager).status)
        assertEquals(404, t.get("/api/relationships/$r/measurements", g.manager).status)
    }

    @Test
    fun `salondan ayrilinca bag kalkar, baska ortak salona gecer`() {
        val a = gym()
        val b = gym()
        val (tr, st) = trainer() to student()
        val r = connect(tr, st)
        listOf(a, b).forEach { joinGym(tr, it.trainerCode); joinGym(st, it.studentCode) }
        assertEquals(a.id, gymOf(r, tr))
        assertEquals(listOf(a.id, b.id), rel(r, tr)["sharedGyms"].map { it["id"].asText() })
        assertEquals(0, rel(r, st)["sharedGyms"].size())

        assertEquals(b.id, setGym(r, tr, private = false, gymId = b.id).body["gym"]["id"].asText())
        assertEquals(204, t.post("/api/gyms/${b.id}/leave", st, mapOf("role" to "student")).status)
        assertEquals(a.id, gymOf(r, tr))
        assertEquals(204, t.delete("/api/gyms/${a.id}/members/${userId(tr)}?role=trainer", a.manager).status)
        assertEquals(null, gymOf(r, tr))
        assertEquals(0, students(a).single()["work"].size())
    }

    @Test
    fun `ortak derste yalnizca salona gorunen ogrenciler yazar`() {
        val g = gym()
        val tr = trainer()
        val (s1, s2) = student() to student()
        val r1 = connect(tr, s1)
        val r2 = connect(tr, s2)
        joinGym(tr, g.trainerCode)
        joinGym(s1, g.studentCode)
        val created = t.post(
            "/api/sessions", tr,
            mapOf("relationshipIds" to listOf(r1, r2), "startsAt" to monday(14).toOffsetDateTime().toString()),
        )
        assertEquals(201, created.status, created.body.toString())
        val id = (if (created.body.isArray) created.body[0] else created.body["sessions"]?.get(0) ?: created.body)["id"].asText()
        assertEquals(200, t.post("/api/sessions/$id/respond", s2, mapOf("accept" to true)).status)
        // Salonun öğrencisi henüz onaylamadı: hoca sadece dolu görünür.
        assertEquals(0, schedule(g.manager)["lessons"].size())
        assertEquals(1, schedule(g.manager)["busy"].size())
        assertEquals(200, t.post("/api/sessions/$id/respond", s1, mapOf("accept" to true)).status)
        val s = schedule(g.manager)
        assertEquals(listOf(userId(s1)), s["lessons"][0]["students"].map { it["id"].asText() })
        assertFalse(s.toString().contains(userId(s2)))
        assertEquals(0, s["busy"].size())
    }

    @Test
    fun `hesabini silen ogrencinin bagi kalkar`() {
        val g = gym()
        val (tr, st) = trainer() to student()
        val r = connect(tr, st)
        joinGym(tr, g.trainerCode)
        joinGym(st, g.studentCode)
        lesson(r, tr, st, monday(10))
        assertEquals(204, t.delete("/api/me", st).status)
        assertEquals(0, schedule(g.manager)["lessons"].size())
        assertEquals(0, students(g).size())
    }

    @Test
    fun `yonetici ogrenci olamaz`() {
        val g = gym()
        val tr = trainer()
        val code = t.createInvite(tr).body["code"].asText()
        val r = t.post("/api/invites/accept", g.manager, mapOf("code" to code))
        assertEquals(409, r.status)
        assertEquals("manager_cannot_be_student", r.body["error"]?.get("code")?.asText() ?: r.body["code"].asText())
        assertEquals(409, t.post("/api/gyms/join", g.manager, mapOf("code" to g.studentCode)).status)
        assertEquals(409, t.post("/api/gyms/join", g.manager, mapOf("code" to gym().studentCode)).status)
        // Kod harcanmaz.
        assertEquals(200, t.post("/api/invites/accept", student(), mapOf("code" to code)).status)
        // E-postayla istek sessizce düşer; yanıt başkalarınınkiyle aynıdır.
        assertEquals(200, t.patch("/api/me", g.manager, mapOf("acceptsEmailRequests" to true)).status)
        val asked = t.post("/api/relationships", tr, mapOf("email" to g.manager))
        assertTrue(asked.status in 200..299)
        assertEquals(0, t.get("/api/relationships", g.manager).body.size())
    }

    @Test
    fun `yonetici ders de veriyorum secince kodsuz hoca olur, ogrencisi ya da dersi varken kapatamaz`() {
        val manager = "bag-yonetici${++counter}@ornek.com"
        val a = gym(manager)
        val b = gym(manager)
        fun teach(on: Boolean, ids: List<String>? = null) = t.put("/api/gyms/teaching", manager, mapOf("teaching" to on, "gymIds" to ids))
        fun teaching() = t.get("/api/gyms", manager).body
            .filter { g -> g["roles"].any { it.asText() == "trainer" } }.map { it["id"].asText() }.toSet()

        assertEquals(403, t.put("/api/gyms/teaching", trainer(), mapOf("teaching" to true)).status)
        assertEquals(400, teach(true, listOf(gym().id)).status)
        assertEquals(400, teach(true, emptyList()).status)
        assertEquals(200, teach(true).status)
        assertEquals(setOf(a.id, b.id), teaching())
        assertTrue(t.get("/api/me", manager).body["isTrainer"].asBoolean())
        assertEquals(200, teach(true, listOf(a.id)).status)
        assertEquals(setOf(a.id), teaching())

        // Kendi öğrencisi salonun üyesiyse çalışma da salona görünür.
        val st = student()
        joinGym(st, a.studentCode)
        val r = connect(manager, st)
        assertEquals(a.id, gymOf(r, manager))
        assertEquals(409, teach(false).status)
        assertEquals(setOf(a.id), teaching())
        assertEquals(200, t.post("/api/relationships/$r/end", manager).status)

        val lesson = t.post(
            "/api/gyms/${a.id}/classes", manager,
            mapOf("title" to "Yoga", "startsAt" to monday(9).toOffsetDateTime().toString(), "capacity" to 5),
        )
        assertEquals(201, lesson.status, lesson.body.toString())
        assertEquals(409, teach(false).status)
        assertEquals(409, teach(true, listOf(b.id)).status)
        assertEquals(setOf(a.id), teaching())
        assertEquals(200, t.post("/api/classes/${lesson.body["id"].asText()}/cancel", manager).status)
        assertEquals(200, teach(false).status)
        assertEquals(emptySet<String>(), teaching())
        assertFalse(t.get("/api/me", manager).body["isTrainer"].asBoolean())
        assertEquals(2, t.get("/api/gyms", manager).body.size())
    }

    @Test
    fun `yonetici ogrenci sayfasinda gelme durumunu ve telefonu gorur, saglik verisini gormez`() {
        val g = gym()
        val (tr, st) = trainer() to student()
        val r = connect(tr, st)
        joinGym(tr, g.trainerCode)
        joinGym(st, g.studentCode)
        assertEquals(200, t.patch("/api/me", st, mapOf("phone" to "0532 123 45 67")).status)
        fun openClass(hour: Int): String {
            val c = t.post(
                "/api/gyms/${g.id}/classes", tr,
                mapOf("title" to "Yoga", "startsAt" to monday(hour).toOffsetDateTime().toString(), "capacity" to 5),
            )
            assertEquals(201, c.status, c.body.toString())
            val id = c.body["id"].asText()
            assertEquals(200, t.post("/api/classes/$id/join", st).status)
            return id
        }
        assertTrue(students(g).single()["lastVisitAt"].isNull)
        lesson(r, tr, st, monday(10))
        val yoga = openClass(12)
        val missed = openClass(14)
        assertEquals("scheduled", studentPage(g, st)["lessons"].single()["status"].asText())

        t.clock.now = monday(16).toInstant()
        t.sessions.completePastSessions()
        assertEquals(200, t.post("/api/classes/$missed/attendance", tr, mapOf("studentId" to userId(st), "attended" to false)).status)

        val page = studentPage(g, st)
        assertEquals("0532 123 45 67", page["phone"].asText())
        assertEquals(2, page["attended"].asInt())
        assertEquals(2, page["attendedThisMonth"].asInt())
        assertEquals(1, page["noShow"].asInt())
        assertEquals("attended", page["lessons"].single()["status"].asText())
        assertEquals(
            mapOf(missed to "no_show", yoga to "attended"),
            page["classes"].associate { it["id"].asText() to it["status"].asText() },
        )
        // Son gelinen ders 12:00 dersi; gelinmeyen 14:00 sayılmaz.
        val last = java.time.OffsetDateTime.parse(students(g).single()["lastVisitAt"].asText()).toInstant()
        assertEquals(monday(12).toInstant(), last)
        listOf("weight", "measure", "parq", "workout").forEach { assertFalse(page.toString().contains(it, ignoreCase = true), it) }

        val path = "/api/gyms/${g.id}/students/${userId(st)}"
        assertEquals(403, t.get(path, tr).status)
        assertEquals(403, t.get(path, st).status)
        assertEquals(404, t.get(path, gym().manager).status)
        assertEquals(404, t.get("/api/gyms/${g.id}/students/${userId(student())}", g.manager).status)
    }

    @Test
    fun `aylik ozet yalnizca salona gorunen dersleri sayar`() {
        val g = gym()
        val (tr, other) = trainer() to trainer()
        val (a, own) = student() to student()
        joinGym(tr, g.trainerCode)
        joinGym(other, t.post("/api/gyms/${g.id}/trainer-invites", g.manager).body["code"].asText())
        joinGym(a, g.studentCode)
        joinGym(own, g.studentCode)
        val rel = connect(tr, a)
        val privateRel = connect(tr, own)
        assertEquals(200, setGym(privateRel, tr, private = true).status)

        lesson(rel, tr, a, monday(9))
        val cancelled = lesson(rel, tr, a, monday(11))
        val missed = lesson(rel, tr, a, monday(13))
        lesson(privateRel, tr, own, monday(15))
        assertEquals(200, t.post("/api/sessions/$cancelled/cancel", tr).status)
        fun gymClass(hour: Int, trainer: String) = t.post(
            "/api/gyms/${g.id}/classes", g.manager,
            mapOf("title" to "Yoga", "startsAt" to monday(hour).toOffsetDateTime().toString(), "capacity" to 4, "trainerId" to userId(trainer)),
        ).body["id"].asText()
        val yoga = gymClass(17, tr)
        assertEquals(200, t.post("/api/classes/$yoga/join", a).status)
        gymClass(17, other)

        val month = java.time.YearMonth.from(monday(9)).toString()
        fun stats(who: String = g.manager, m: String = month) = t.get("/api/gyms/${g.id}/stats?month=$m", who)
        // Henüz yapılmayan ders sayılmaz.
        assertEquals(0, stats().body["total"]["lessons"].asInt())
        assertEquals(1, stats().body["total"]["cancelled"].asInt())

        t.clock.now = monday(22).toInstant()
        t.sessions.completePastSessions()
        val noShow = t.post("/api/sessions/$missed/attendance", tr, mapOf("attended" to false))
        assertEquals(200, noShow.status, noShow.body.toString())
        val body = stats().body
        val mine = body["trainers"].first { it["trainer"]["id"].asText() == userId(tr) }["counts"]
        assertEquals(listOf(1, 1, 1, 1, 1, 4), listOf("lessons", "classes", "cancelled", "noShow", "classSeats", "classCapacity").map { mine[it].asInt() })
        assertEquals(2, body["total"]["classes"].asInt())
        assertEquals(8, body["total"]["classCapacity"].asInt())
        assertEquals(2, body["trainers"].size())
        assertEquals(month, body["month"].asText())

        val joined = java.time.YearMonth.now(SessionRules.ZONE).toString()
        assertEquals(2, stats(m = joined).body["newMembers"].asInt())
        val earlier = stats(m = java.time.YearMonth.from(monday(9)).minusMonths(3).toString()).body
        assertEquals(0, earlier["total"]["lessons"].asInt() + earlier["total"]["classes"].asInt() + earlier["newMembers"].asInt())

        assertEquals(400, stats(m = "2026-13").status)
        assertEquals(403, stats(tr).status)
        assertEquals(403, stats(a).status)
    }
}
