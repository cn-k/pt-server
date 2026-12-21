package app.pt

import app.pt.sessions.SessionRules
import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RescheduleApiTest {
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

    private data class Pair3(val trainer: String, val student: String, val relId: String)

    private fun pair(): Pair3 {
        counter++
        val trainer = "saat-hoca$counter@ornek.com"
        val student = "saat-ogrenci$counter@ornek.com"
        val code = t.createInvite(trainer).body["code"].asText()
        val rel = t.post("/api/invites/accept", student, mapOf("code" to code))
        assertEquals(200, rel.status)
        return Pair3(trainer, student, rel.body["id"].asText())
    }

    private fun monday(hour: Int): ZonedDateTime {
        val day = LocalDate.now(SessionRules.ZONE).plusDays(2).with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        return ZonedDateTime.of(day, LocalTime.of(hour, 0), SessionRules.ZONE)
    }

    private fun iso(at: ZonedDateTime) = at.toOffsetDateTime().toString()

    private fun same(expected: ZonedDateTime, actual: JsonNode) =
        assertEquals(expected.toInstant(), OffsetDateTime.parse(actual.asText()).toInstant())

    private fun request(p: Pair3, start: ZonedDateTime, weeks: Int = 1): List<String> {
        val body = mutableMapOf<String, Any?>("relationshipId" to p.relId, "startsAt" to iso(start))
        if (weeks > 1) {
            body["repeatWeekly"] = true
            body["repeatUntil"] = start.toLocalDate().plusWeeks(weeks - 1L).toString()
        }
        val created = t.post("/api/sessions", p.student, body)
        assertEquals(201, created.status, created.body.toString())
        return created.body.map { it["id"].asText() }
    }

    private fun scheduled(p: Pair3, start: ZonedDateTime, weeks: Int = 1): List<String> {
        val ids = request(p, start, weeks)
        assertEquals(200, t.post("/api/sessions/${ids[0]}/respond", p.trainer, mapOf("accept" to true)).status)
        return ids
    }

    private fun move(id: String, who: String, to: ZonedDateTime) =
        t.post("/api/sessions/$id/reschedule", who, mapOf("startsAt" to iso(to)))

    private fun answer(id: String, who: String, accept: Boolean, to: ZonedDateTime) =
        t.post("/api/sessions/$id/reschedule/respond", who, mapOf("accept" to accept, "startsAt" to iso(to)))

    private fun session(id: String, who: String) = t.get("/api/sessions/$id", who).body

    @Test
    fun `onaylanmamis istek dogrudan degisir, alan degistirirse onay karsi tarafa gecer`() {
        val p = pair()
        val id = request(p, monday(10)).single()

        val own = move(id, p.student, monday(11))
        assertEquals(200, own.status, own.body.toString())
        same(monday(11), session(id, p.trainer)["startsAt"])
        assertTrue(session(id, p.trainer)["canRespond"].asBoolean())

        // Eski saati gören onay veremez.
        val stale = t.post("/api/sessions/$id/respond", p.trainer, mapOf("accept" to true, "startsAt" to iso(monday(10))))
        assertEquals(409, stale.status, stale.body.toString())

        assertEquals(200, move(id, p.trainer, monday(12)).status)
        val view = session(id, p.student)
        assertEquals("requested", view["status"].asText())
        same(monday(12), view["startsAt"])
        assertTrue(view["canRespond"].asBoolean())
        assertFalse(session(id, p.trainer)["canRespond"].asBoolean())
    }

    @Test
    fun `bekleyen seri istegi butun olarak tasinir`() {
        val p = pair()
        val ids = request(p, monday(10), weeks = 3)
        val moved = move(ids[0], p.student, monday(14).plusWeeks(1))
        assertEquals(200, moved.status, moved.body.toString())
        ids.forEachIndexed { i, id -> same(monday(14).plusWeeks(i + 1L), session(id, p.student)["startsAt"]) }
    }

    @Test
    fun `onaylanmis derste yeni saat onaya kadar gecerli olmaz, hak korunur`() {
        val p = pair()
        assertEquals(201, t.post("/api/relationships/${p.relId}/packages", p.trainer, mapOf("credits" to 5)).status)
        val id = scheduled(p, monday(10)).single()

        assertEquals(200, move(id, p.student, monday(15)).status)
        var view = session(id, p.trainer)
        same(monday(10), view["startsAt"])
        same(monday(15), view["proposedStartsAt"])
        assertTrue(view["canRespondReschedule"].asBoolean())
        assertFalse(session(id, p.student)["canRespondReschedule"].asBoolean())
        // Teklif sahibi kendi teklifini yanıtlayamaz, karşı taraf önce yanıtlamalıdır.
        assertEquals(403, answer(id, p.student, true, monday(15)).status)
        assertEquals(409, move(id, p.trainer, monday(16)).status)
        assertEquals(409, answer(id, p.trainer, true, monday(16)).status)

        assertEquals(200, answer(id, p.trainer, true, monday(15)).status)
        view = session(id, p.student)
        same(monday(15), view["startsAt"])
        assertTrue(view["proposedStartsAt"].isNull)
        assertEquals("scheduled", view["status"].asText())
        assertEquals("reserved", view["creditState"].asText())
    }

    @Test
    fun `ret ve geri cekme eski saati korur`() {
        val p = pair()
        val id = scheduled(p, monday(10)).single()

        assertEquals(200, move(id, p.trainer, monday(15)).status)
        assertEquals(200, answer(id, p.student, false, monday(15)).status)
        same(monday(10), session(id, p.student)["startsAt"])
        assertTrue(session(id, p.student)["proposedStartsAt"].isNull)

        assertEquals(200, move(id, p.trainer, monday(16)).status)
        assertEquals(403, t.delete("/api/sessions/$id/reschedule", p.student).status)
        assertEquals(200, t.delete("/api/sessions/$id/reschedule", p.trainer).status)
        assertTrue(session(id, p.student)["proposedStartsAt"].isNull)
    }

    @Test
    fun `iptal suresi gectikten sonra da ders baslayana kadar yeni saat istenebilir`() {
        val p = pair()
        val id = scheduled(p, monday(10)).single()
        t.clock.now = monday(10).minusHours(1).toInstant()

        assertTrue(session(id, p.student)["canReschedule"].asBoolean())
        assertEquals(200, move(id, p.student, monday(15)).status)
        same(monday(10), session(id, p.trainer)["startsAt"])

        // Eski saat gelince teklif düşer.
        t.clock.now = monday(10).plusMinutes(1).toInstant()
        assertTrue(session(id, p.student)["proposedStartsAt"].isNull)
        assertEquals(409, answer(id, p.trainer, true, monday(15)).status)
        assertFalse(session(id, p.student)["canReschedule"].asBoolean())
    }

    @Test
    fun `dolu saate tasinamaz, seride sadece secilen ders degisir`() {
        val p = pair()
        val ids = scheduled(p, monday(10), weeks = 3)
        scheduled(p, monday(15))

        assertEquals(409, move(ids[0], p.trainer, monday(15)).status)
        // Dersin kendi saatiyle çakışan yeni saat sorun değil.
        val half = monday(10).plusMinutes(30)
        assertEquals(200, move(ids[0], p.trainer, half).status)
        assertEquals(200, answer(ids[0], p.student, true, half).status)
        same(monday(10).plusWeeks(1), session(ids[1], p.student)["startsAt"])
    }

    private fun slot(weekday: Int, start: String, end: String) = mapOf("weekday" to weekday, "start" to start, "end" to end)

    /** Hoca her pazartesi 09:00-20:00 çalışır, sadece `week` haftasında pazartesi 09:00-12:00. */
    private fun shortMondayIn(p: Pair3, week: LocalDate) {
        val all = t.put("/api/me/availability", p.trainer, mapOf("slots" to listOf(slot(1, "09:00", "20:00")), "restricted" to true))
        assertEquals(200, all.status, all.body.toString())
        val special = t.put("/api/me/availability", p.trainer, mapOf("slots" to listOf(slot(1, "09:00", "12:00")), "week" to week.toString()))
        assertEquals(200, special.status, special.body.toString())
    }

    @Test
    fun `seri isteginde her haftanin calisma saati ayri kontrol edilir`() {
        val p = pair()
        val secondWeek = monday(15).toLocalDate().plusWeeks(1)
        shortMondayIn(p, secondWeek)

        val body = mapOf(
            "relationshipId" to p.relId,
            "startsAt" to iso(monday(15)),
            "repeatWeekly" to true,
            "repeatUntil" to monday(15).toLocalDate().plusWeeks(2).toString(),
        )
        val rejected = t.post("/api/sessions", p.student, body)
        assertEquals(400, rejected.status, rejected.body.toString())
        assertEquals("outside_working_hours", rejected.body["error"]["code"].asText())
        val date = secondWeek.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy"))
        assertTrue(rejected.body["error"]["message"].asText().startsWith("$date dersi: "), rejected.body.toString())

        // Her haftaya sığan saat sorun değil.
        assertEquals(201, t.post("/api/sessions", p.student, body + ("startsAt" to iso(monday(10)))).status)
    }

    @Test
    fun `ogrenci bekleyen seriyi tasirken her hafta kontrol edilir`() {
        val p = pair()
        val ids = request(p, monday(10), weeks = 3)
        shortMondayIn(p, monday(10).toLocalDate().plusWeeks(2))

        val moved = move(ids[0], p.student, monday(15))
        assertEquals(400, moved.status, moved.body.toString())
        assertEquals("outside_working_hours", moved.body["error"]["code"].asText())
        ids.forEachIndexed { i, id -> same(monday(10).plusWeeks(i.toLong()), session(id, p.student)["startsAt"]) }

        // Hoca taşırsa çalışma saati sınırı uygulanmaz.
        assertEquals(200, move(ids[0], p.trainer, monday(15)).status)
    }

    @Test
    fun `saat degisikligi geri cekilince karsi tarafa bildirim gider`() {
        val p = pair()
        val token = "ExponentPushToken[saat-ogrenci$counter]"
        assertEquals(204, t.put("/api/me/push-token", p.student, mapOf("token" to token, "platform" to "ios")).status)
        val id = scheduled(p, monday(10)).single()

        assertEquals(200, move(id, p.trainer, monday(15)).status)
        assertEquals(200, t.delete("/api/sessions/$id/reschedule", p.trainer).status)
        t.notifications.sendPending()
        val last = t.push.sent.filter { it.token == token }.last()
        assertEquals("Saat değişikliği isteği geri çekildi", last.title)
        assertTrue(last.body.contains("10:00"), last.body)
        assertEquals(id, last.data["sessionId"])
    }
}
