package app.pt

import app.pt.sessions.SessionRules
import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GroupSessionApiTest {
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

    private data class Student(val email: String, val relId: String, val userId: String)
    private data class Group(val trainer: String, val a: Student, val b: Student)

    private fun group(): Group {
        counter++
        val trainer = "grup-hoca$counter@ornek.com"
        fun student(name: String): Student {
            val email = "grup-$name$counter@ornek.com"
            val code = t.createInvite(trainer).body["code"].asText()
            val rel = t.post("/api/invites/accept", email, mapOf("code" to code))
            assertEquals(200, rel.status)
            val relId = rel.body["id"].asText()
            assertEquals(201, t.post("/api/relationships/$relId/packages", trainer, mapOf("credits" to 5)).status)
            return Student(email, relId, t.get("/api/me", email).body["id"].asText())
        }
        return Group(trainer, student("a"), student("b"))
    }

    private fun monday(hour: Int): ZonedDateTime {
        val day = LocalDate.now(SessionRules.ZONE).plusDays(2).with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        return ZonedDateTime.of(day, LocalTime.of(hour, 0), SessionRules.ZONE)
    }

    private fun create(g: Group, at: ZonedDateTime, who: String = g.trainer) = t.post(
        "/api/sessions", who,
        mapOf("relationshipIds" to listOf(g.a.relId, g.b.relId), "startsAt" to at.toOffsetDateTime().toString()),
    )

    private fun answer(id: String, s: Student, accept: Boolean) =
        t.post("/api/sessions/$id/respond", s.email, mapOf("accept" to accept))

    /** Ders oluşturulur ve varsayılan olarak iki öğrenci de kabul eder. */
    private fun lesson(g: Group, at: ZonedDateTime, accept: Boolean = true): String {
        val res = create(g, at)
        assertEquals(201, res.status, res.body.toString())
        val id = res.body[0]["id"].asText()
        if (accept) listOf(g.a, g.b).forEach { assertEquals(200, answer(id, it, true).status) }
        return id
    }

    private fun session(id: String, who: String) = t.get("/api/sessions/$id", who).body
    private fun remaining(g: Group, s: Student) = t.get("/api/relationships/${s.relId}/credits", g.trainer).body["remaining"].asInt()
    private fun participant(view: JsonNode, s: Student) = view["participants"].single { it["userId"].asText() == s.userId }

    @Test
    fun `kabul eden herkesten bir hak duser, ogrenci digerini gormez`() {
        val g = group()
        val id = lesson(g, monday(10))

        val view = session(id, g.trainer)
        assertEquals("scheduled", view["status"].asText())
        assertTrue(view["isGroup"].asBoolean())
        assertEquals(2, view["participants"].size())
        assertEquals(4, remaining(g, g.a))
        assertEquals(4, remaining(g, g.b))
        val mine = session(id, g.a.email)
        assertEquals(1, mine["participants"].size())
        assertEquals(1, mine["students"].size())
        assertEquals(false, mine["canReschedule"].asBoolean())
        assertEquals(404, create(g, monday(12), who = g.a.email).status)
        // Aynı saat iki öğrenci için de dolu.
        assertEquals(409, create(g, monday(10)).status)
    }

    @Test
    fun `ayrilan ogrenciye iptal kurali uygulanir, ders devam eder`() {
        val g = group()
        val id = lesson(g, monday(10))
        t.clock.now = monday(10).minusHours(1).toInstant()

        assertEquals(200, t.post("/api/sessions/$id/cancel", g.a.email, emptyMap<String, Any>()).status)
        assertEquals("cancelled", session(id, g.a.email)["status"].asText())
        assertEquals("scheduled", session(id, g.b.email)["status"].asText())
        assertEquals("burned", participant(session(id, g.trainer), g.a)["creditState"].asText())
        assertEquals(4, remaining(g, g.a))

        // Ders bitince yanan hak "kullanıldı"ya çevrilmez.
        t.clock.now = monday(12).toInstant()
        t.sessions.completePastSessions()
        val view = session(id, g.trainer)
        assertEquals("burned", participant(view, g.a)["creditState"].asText())
        assertEquals("consumed", participant(view, g.b)["creditState"].asText())
    }

    @Test
    fun `hoca dersi iptal edince ayrilanin yanan hakki donmez, digerine iade edilir`() {
        val g = group()
        val id = lesson(g, monday(10))
        t.clock.now = monday(10).minusHours(1).toInstant()
        assertEquals(200, t.post("/api/sessions/$id/cancel", g.a.email, emptyMap<String, Any>()).status)
        assertEquals(200, t.post("/api/sessions/$id/cancel", g.trainer, emptyMap<String, Any>()).status)
        assertEquals(4, remaining(g, g.a))
        assertEquals(5, remaining(g, g.b))
    }

    @Test
    fun `davet ogrenci bazinda yanitlanir, hak sadece kabul edenden ayrilir`() {
        val g = group()
        val id = lesson(g, monday(10), accept = false)
        assertEquals("invited", participant(session(id, g.trainer), g.a)["status"].asText())
        assertTrue(session(id, g.a.email)["canRespond"].asBoolean())
        assertEquals(false, session(id, g.trainer)["canRespond"].asBoolean())
        assertEquals(5, remaining(g, g.a))

        assertEquals(200, answer(id, g.a, true).status)
        assertEquals(409, answer(id, g.a, true).status)
        assertEquals(4, remaining(g, g.a))
        assertEquals(5, remaining(g, g.b))

        // Yanıtlamayanın hakkı ders bitince de düşmez; hoca "Geldi" derse düşer.
        t.clock.now = monday(12).toInstant()
        t.sessions.completePastSessions()
        assertEquals(5, remaining(g, g.b))
        assertEquals("cancelled", session(id, g.b.email)["status"].asText())
        val mark = mapOf("attended" to true, "studentId" to g.b.userId)
        assertEquals(409, t.post("/api/sessions/$id/attendance", g.trainer, mark + ("attended" to false)).status)
        assertEquals(200, t.post("/api/sessions/$id/attendance", g.trainer, mark).status)
        assertEquals(4, remaining(g, g.b))
    }

    @Test
    fun `reddeden kendisi ayrilmis gorunur, hoca tum dersi iptal edince etiket cikmaz`() {
        val g = group()
        val id = lesson(g, monday(10), accept = false)
        assertEquals(200, answer(id, g.a, false).status)
        assertEquals("self", session(id, g.a.email)["leftBy"].asText())
        assertEquals("self", participant(session(id, g.trainer), g.a)["leftBy"].asText())
        assertTrue(session(id, g.b.email)["leftBy"].isNull)

        assertEquals(200, t.post("/api/sessions/$id/cancel", g.trainer).status)
        assertEquals("cancelled", session(id, g.b.email)["status"].asText())
        assertTrue(session(id, g.b.email)["leftBy"].isNull)
        assertTrue(session(id, g.a.email)["leftBy"].isNull)
    }

    @Test
    fun `herkes reddederse ders iptal olur`() {
        val g = group()
        val id = lesson(g, monday(10), accept = false)
        assertEquals(200, answer(id, g.a, false).status)
        assertEquals("scheduled", session(id, g.trainer)["status"].asText())
        assertEquals(200, answer(id, g.b, false).status)
        assertEquals("cancelled", session(id, g.trainer)["status"].asText())
        assertEquals(5, remaining(g, g.a))
    }

    @Test
    fun `yoklama ogrenci bazlidir`() {
        val g = group()
        val id = lesson(g, monday(10))
        t.clock.now = monday(10).plusMinutes(5).toInstant()
        val body = mapOf("attended" to false, "studentId" to g.a.userId)
        assertEquals(400, t.post("/api/sessions/$id/attendance", g.trainer, mapOf("attended" to false)).status)
        assertEquals(200, t.post("/api/sessions/$id/attendance", g.trainer, body).status)
        var view = session(id, g.trainer)
        assertEquals("completed", view["status"].asText())
        assertEquals("no_show", participant(view, g.a)["status"].asText())
        assertEquals("burned", participant(view, g.a)["creditState"].asText())
        assertEquals("consumed", participant(view, g.b)["creditState"].asText())
        assertEquals("no_show", session(id, g.a.email)["status"].asText())

        // Yanlış işaret düzeltilir.
        assertEquals(200, t.post("/api/sessions/$id/attendance", g.trainer, mapOf("attended" to true, "studentId" to g.a.userId)).status)
        view = session(id, g.trainer)
        assertEquals("consumed", participant(view, g.a)["creditState"].asText())
    }

    @Test
    fun `saat degisince herkesten yeniden onay istenir, hak iade edilir`() {
        val g = group()
        val id = lesson(g, monday(10))
        val move = mapOf("startsAt" to monday(14).toOffsetDateTime().toString())
        assertEquals(403, t.post("/api/sessions/$id/reschedule", g.a.email, move).status)
        assertEquals(200, t.post("/api/sessions/$id/reschedule", g.trainer, move).status)
        val view = session(id, g.a.email)
        assertTrue(view["startsAt"].asText().contains("T14:00"))
        assertTrue(view["proposedStartsAt"].isNull)
        assertTrue(view["canRespond"].asBoolean())
        assertEquals(5, remaining(g, g.a))
        assertEquals(5, remaining(g, g.b))
    }

    @Test
    fun `her ogrencinin antrenmani ve setleri ayridir`() {
        val g = group()
        val id = lesson(g, monday(10))
        val path = "/api/sessions/$id/workout"
        val attached = t.put(path, g.trainer, mapOf("empty" to true, "allStudents" to true))
        assertEquals(200, attached.status, attached.body.toString())
        val exerciseId = t.get("/api/exercises", g.trainer).body.first { it["measureType"].asText() == "weight_reps" }["id"].asText()
        val add = mapOf("exerciseId" to exerciseId, "sets" to 3)
        for (s in listOf(g.a, g.b)) assertEquals(200, t.post("$path/exercises?studentId=${s.userId}", g.trainer, add).status)

        fun workout(who: String, query: String = "") = t.get(path + query, who).body["workout"]
        val a = workout(g.a.email)
        val b = workout(g.b.email)
        assertEquals(g.a.userId, a["studentId"].asText())
        assertEquals(g.b.userId, b["studentId"].asText())
        val set = mapOf("weightKg" to 40, "reps" to 8)
        val own = a["exercises"][0]["id"].asText()
        // Set girişi ders başlayınca açılır.
        t.clock.now = monday(10).plusMinutes(1).toInstant()
        assertEquals(200, t.put("$path/exercises/$own/sets/1", g.a.email, set).status)
        // Başka öğrencinin egzersizine set girilemez; studentId öğrencide dikkate alınmaz.
        val other = b["exercises"][0]["id"].asText()
        assertEquals(404, t.put("$path/exercises/$other/sets/1?studentId=${g.b.userId}", g.a.email, set).status)
        assertEquals(1, workout(g.trainer, "?studentId=${g.a.userId}")["exercises"][0]["loggedSets"].size())
        assertEquals(0, workout(g.trainer, "?studentId=${g.b.userId}")["exercises"][0]["loggedSets"].size())

        t.clock.now = monday(12).toInstant()
        t.sessions.completePastSessions()
        fun exercises(s: Student) = t.get("/api/relationships/${s.relId}/progress", g.trainer).body["exercises"].size()
        assertEquals(1, exercises(g.a))
        assertEquals(0, exercises(g.b))
    }

    @Test
    fun `hareket degisikligi herkese veya tek ogrenciye uygulanir`() {
        val g = group()
        val id = lesson(g, monday(10))
        val path = "/api/sessions/$id/workout"
        assertEquals(200, t.put(path, g.trainer, mapOf("empty" to true, "allStudents" to true)).status)
        val exercises = t.get("/api/exercises", g.trainer).body.filter { it["measureType"].asText() == "weight_reps" }
        val (first, second) = exercises.map { it["id"].asText() }
        val forA = "studentId=${g.a.userId}"
        val everyone = "$forA&allStudents=true"
        fun of(s: Student) = t.get("$path?studentId=${s.userId}", g.trainer).body["workout"]["exercises"]
        fun names(s: Student) = of(s).map { it["exercise"]["id"].asText() }

        for (e in listOf(first, second)) {
            assertEquals(200, t.post("$path/exercises?$everyone", g.trainer, mapOf("exerciseId" to e, "sets" to 3)).status)
        }
        assertEquals(listOf(first, second), names(g.b))

        val row = of(g.a)[0]["id"].asText()
        assertEquals(200, t.put("$path/exercises/$row?$everyone", g.trainer, mapOf("sets" to 5)).status)
        assertEquals(5, of(g.b)[0]["sets"].asInt())
        assertEquals(200, t.put("$path/exercises/$row?$forA", g.trainer, mapOf("sets" to 2)).status)
        assertEquals(5, of(g.b)[0]["sets"].asInt())

        assertEquals(200, t.post("$path/exercises/$row/move?$everyone", g.trainer, mapOf("direction" to "down")).status)
        assertEquals(listOf(second, first), names(g.b))

        // Başka öğrencide seti girilmiş hareket onda kalır.
        val bRow = of(g.b)[1]["id"].asText()
        t.clock.now = monday(10).plusMinutes(1).toInstant()
        assertEquals(200, t.put("$path/exercises/$bRow/sets/1", g.b.email, mapOf("weightKg" to 20, "reps" to 5)).status)
        assertEquals(200, t.delete("$path/exercises/$row?$everyone", g.trainer).status)
        assertEquals(listOf(second), names(g.a))
        assertEquals(listOf(second, first), names(g.b))
    }

    @Test
    fun `hakki kalmayan ogrenci ders isteyemez ama hocanin davetini kabul edebilir`() {
        val g = group()
        val packageId = t.get("/api/relationships/${g.a.relId}/credits", g.trainer).body["packages"][0]["id"].asText()
        fun request(at: ZonedDateTime, who: String = g.a.email) =
            t.post("/api/sessions", who, mapOf("relationshipId" to g.a.relId, "startsAt" to at.toOffsetDateTime().toString()))
        fun adjust(amount: Int) = assertEquals(200, t.post("/api/packages/$packageId/adjust", g.trainer, mapOf("amount" to amount)).status)

        adjust(-4)
        // 1 hak: bir bekleyen istek olur, ikincisi olmaz.
        assertEquals(201, request(monday(10)).status)
        assertEquals("pending_requests", request(monday(12)).body["error"]["code"].asText())

        adjust(-1)
        assertEquals("no_credit", request(monday(14)).body["error"]["code"].asText())
        val invite = lesson(g, monday(16), accept = false)
        assertEquals(200, answer(invite, g.a, true).status)
        assertEquals("none", participant(session(invite, g.trainer), g.a)["creditState"].asText())
        // Hoca paket kullanıyorsa hiç paketi olmayan öğrenci de isteyemez.
        val freshEmail = "paketsiz$counter@ornek.com"
        val code = t.createInvite(g.trainer).body["code"].asText()
        val freshRel = t.post("/api/invites/accept", freshEmail, mapOf("code" to code)).body["id"].asText()
        val body = mapOf("relationshipId" to freshRel, "startsAt" to monday(20).toOffsetDateTime().toString())
        assertEquals("no_credit", t.post("/api/sessions", freshEmail, body).body["error"]["code"].asText())
        // Hoca kısıtlanmaz.
        assertEquals(201, request(monday(18), who = g.trainer).status)
    }

    @Test
    fun `hoca ogrenci cikarir ve yeniden davet eder`() {
        val g = group()
        val id = lesson(g, monday(10))
        val path = "/api/sessions/$id/participants"
        assertEquals(403, t.delete("$path/${g.b.userId}", g.a.email).status)
        assertEquals(200, t.delete("$path/${g.b.userId}", g.trainer).status)
        assertEquals("cancelled", participant(session(id, g.trainer), g.b)["status"].asText())
        assertEquals(5, remaining(g, g.b))
        assertEquals("trainer", session(id, g.b.email)["leftBy"].asText())
        assertEquals("trainer", participant(session(id, g.trainer), g.b)["leftBy"].asText())

        val again = mapOf("relationshipId" to g.b.relId)
        assertEquals(200, t.post(path, g.trainer, again).status)
        assertEquals(409, t.post(path, g.trainer, again).status)
        assertTrue(session(id, g.b.email)["canRespond"].asBoolean())
        assertEquals(200, answer(id, g.b, true).status)
        assertEquals(4, remaining(g, g.b))

        assertEquals(200, t.delete("$path/${g.a.userId}", g.trainer).status)
        assertEquals(200, t.delete("$path/${g.b.userId}", g.trainer).status)
        assertEquals("cancelled", session(id, g.trainer)["status"].asText())
    }

    @Test
    fun `baglantisi biten ogrenci dersten cikar, ders iptal olmaz`() {
        val g = group()
        val id = lesson(g, monday(10))
        assertEquals(200, t.post("/api/relationships/${g.a.relId}/end", g.trainer).status)
        val view = session(id, g.trainer)
        assertEquals("scheduled", view["status"].asText())
        assertEquals("cancelled", participant(view, g.a)["status"].asText())
        assertEquals("scheduled", session(id, g.b.email)["status"].asText())
    }
}
