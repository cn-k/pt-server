package app.pt

import app.pt.db.generated.Tables.SESSIONS
import app.pt.db.generated.Tables.SESSION_PARTICIPANTS
import app.pt.db.generated.Tables.SESSION_SERIES
import app.pt.sessions.SessionRules
import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SessionApiTest {
    private lateinit var t: TestApp

    @BeforeAll
    fun setUp() {
        t = TestApp()
    }

    @AfterAll
    fun tearDown() = t.close()

    private var counter = 0

    /** Her test kendi hoca ve öğrencisini kullanır, böylece testler birbirini etkilemez. */
    private fun pair(): Triple<String, String, String> {
        counter++
        val trainer = "hoca$counter@ornek.com"
        val student = "ogrenci$counter@ornek.com"
        val code = t.createInvite(trainer).body["code"].asText()
        val rel = t.post("/api/invites/accept", student, mapOf("code" to code))
        assertEquals(200, rel.status)
        return Triple(trainer, student, rel.body["id"].asText())
    }

    private fun nextMondayAt(hour: Int, minute: Int = 0): ZonedDateTime {
        val today = LocalDate.now(SessionRules.ZONE)
        val monday = today.plusDays(2).with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        return ZonedDateTime.of(monday, LocalTime.of(hour, minute), SessionRules.ZONE)
    }

    private fun sessionBody(relId: String, start: ZonedDateTime, extra: Map<String, Any?> = emptyMap()) =
        mapOf(
            "relationshipId" to relId,
            "startsAt" to start.toOffsetDateTime().toString(),
            "durationMinutes" to 60,
            "location" to mapOf("type" to "gym", "text" to "Kadıköy şube"),
        ) + extra

    private fun range(start: ZonedDateTime, days: Long): String {
        val from = start.minusDays(1).toOffsetDateTime()
        val to = start.plusDays(days).toOffsetDateTime()
        return "from=${enc(from)}&to=${enc(to)}"
    }

    private fun enc(t: OffsetDateTime) = java.net.URLEncoder.encode(t.toString(), Charsets.UTF_8)

    private fun statuses(list: JsonNode) = list.map { it["status"].asText() }

    @Test
    fun `ogrenci ders ister, hoca kabul eder, iki takvimde gorunur`() {
        val (trainer, student, relId) = pair()
        val start = nextMondayAt(18)

        val created = t.post("/api/sessions", student, sessionBody(relId, start))
        assertEquals(201, created.status, created.body.toString())
        val session = created.body[0]
        assertEquals("requested", session["status"].asText())
        assertEquals(true, session["requestedByMe"].asBoolean())
        assertEquals(false, session["canRespond"].asBoolean())
        val id = session["id"].asText()

        val trainerCal = t.get("/api/sessions?${range(start, 1)}", trainer).body
        assertEquals(1, trainerCal.size())
        assertEquals(true, trainerCal[0]["canRespond"].asBoolean())
        assertEquals("trainer", trainerCal[0]["myRole"].asText())

        val accepted = t.post("/api/sessions/$id/respond", trainer, mapOf("accept" to true))
        assertEquals(200, accepted.status)
        assertEquals("scheduled", accepted.body[0]["status"].asText())

        val studentCal = t.get("/api/sessions?${range(start, 1)}", student).body
        assertEquals(listOf("scheduled"), statuses(studentCal))
        assertEquals("Hoca ${trainer.substringBefore('@')}", studentCal[0]["trainer"]["displayName"].asText())
        // Saat Türkiye saatiyle döner.
        assertEquals("+03:00", OffsetDateTime.parse(studentCal[0]["startsAt"].asText()).offset.id)
    }

    @Test
    fun `reddedilen ders takvimde gorunmez ve saati bosaltir`() {
        val (trainer, student, relId) = pair()
        val start = nextMondayAt(9)
        val id = t.post("/api/sessions", trainer, sessionBody(relId, start)).body[0]["id"].asText()
        assertEquals(200, t.post("/api/sessions/$id/respond", student, mapOf("accept" to false)).status)
        assertEquals(0, t.get("/api/sessions?${range(start, 1)}", student).body.size())
        // Aynı saate yeni istek açılabilir.
        assertEquals(201, t.post("/api/sessions", trainer, sessionBody(relId, start)).status)
    }

    @Test
    fun `ders saati 30 dakikalik adima uymali`() {
        val (trainer, _, relId) = pair()
        val res = t.post("/api/sessions", trainer, sessionBody(relId, nextMondayAt(13, 15)))
        assertEquals(400, res.status)
        assertEquals("invalid_slot", res.body["error"]["code"].asText())

        val badDuration = t.post(
            "/api/sessions",
            trainer,
            sessionBody(relId, nextMondayAt(13, 30), mapOf("durationMinutes" to 45)),
        )
        assertEquals("invalid_duration", badDuration.body["error"]["code"].asText())
    }

    @Test
    fun `gecmis saate ders eklenemez`() {
        val (trainer, _, relId) = pair()
        val past = ZonedDateTime.now(SessionRules.ZONE).minusDays(1).withHour(10).withMinute(0).withSecond(0).withNano(0)
        assertEquals("start_in_past", t.post("/api/sessions", trainer, sessionBody(relId, past)).body["error"]["code"].asText())
    }

    @Test
    fun `hoca ayni saatte iki derse giremez`() {
        val (trainer, _, relA) = pair()
        // Aynı hocanın ikinci öğrencisi.
        val code = t.createInvite(trainer).body["code"].asText()
        val relB = t.post("/api/invites/accept", "ikinci-ogrenci@ornek.com", mapOf("code" to code)).body["id"].asText()

        val start = nextMondayAt(11)
        assertEquals(201, t.post("/api/sessions", trainer, sessionBody(relA, start)).status)
        // 11:30'da başlayan ders 11:00-12:00 ile çakışır.
        val clash = t.post("/api/sessions", trainer, sessionBody(relB, start.plusMinutes(30)))
        assertEquals(409, clash.status)
        assertEquals("trainer_busy", clash.body["error"]["code"].asText())
        // 12:00 bitişe bitişik, çakışmaz.
        assertEquals(201, t.post("/api/sessions", trainer, sessionBody(relB, start.plusHours(1))).status)
    }

    @Test
    fun `ogrenci iki farkli hocayla ayni saatte derse giremez`() {
        val (_, student, relA) = pair()
        val code = t.createInvite("diger-hoca@ornek.com").body["code"].asText()
        val relB = t.post("/api/invites/accept", student, mapOf("code" to code)).body["id"].asText()

        val start = nextMondayAt(14)
        assertEquals(201, t.post("/api/sessions", student, sessionBody(relA, start)).status)
        val clash = t.post("/api/sessions", student, sessionBody(relB, start))
        assertEquals(409, clash.status)
        assertEquals("student_busy", clash.body["error"]["code"].asText())
    }

    @Test
    fun `haftalik seri tek onayla kabul edilir, bu ve sonrasi iptal edilir`() {
        val (trainer, student, relId) = pair()
        val start = nextMondayAt(7)
        val until = start.toLocalDate().plusWeeks(3)

        val created = t.post(
            "/api/sessions",
            trainer,
            sessionBody(relId, start, mapOf("repeatWeekly" to true, "repeatUntil" to until.toString())),
        )
        assertEquals(201, created.status, created.body.toString())
        assertEquals(4, created.body.size())
        assertTrue(created.body.all { it["isSeriesRequest"].asBoolean() })
        // Haftada bir, aynı saatte.
        val starts = created.body.map { ZonedDateTime.parse(it["startsAt"].asText()) }
        assertEquals(listOf(7L, 7L, 7L), starts.zipWithNext { a, b -> Duration.between(a, b).toDays() })

        // Herhangi bir dersi kabul etmek tüm seriyi kabul eder.
        val secondId = created.body[1]["id"].asText()
        val accepted = t.post("/api/sessions/$secondId/respond", student, mapOf("accept" to true))
        assertEquals(4, accepted.body.size())
        assertEquals(List(4) { "scheduled" }, statuses(accepted.body))

        // Sadece ilk hafta iptal.
        val firstId = created.body[0]["id"].asText()
        val cancelOne = t.post("/api/sessions/$firstId/cancel", student, mapOf("scope" to "this", "reason" to "Hastayım"))
        assertEquals(listOf("cancelled"), statuses(cancelOne.body))

        // 3. haftadan itibaren hepsini iptal.
        val thirdId = created.body[2]["id"].asText()
        val cancelFollowing = t.post("/api/sessions/$thirdId/cancel", trainer, mapOf("scope" to "following"))
        assertEquals(2, cancelFollowing.body.size())

        val cal = t.get("/api/sessions?${range(start, 30)}", trainer).body
        assertEquals(listOf("cancelled", "scheduled", "cancelled", "cancelled"), statuses(cal))

        val seriesId = UUID.fromString(created.body[0]["seriesId"].asText())
        val series = t.database.dsl.selectFrom(SESSION_SERIES).where(SESSION_SERIES.ID.eq(seriesId)).fetchSingle()
        assertEquals(start.toLocalDate().plusWeeks(2).minusDays(1), series.endsOn)

        // İptal edilen tek hafta istisna olarak işaretlenir, arka plan işi onu yeniden üretmez.
        t.sessions.extendSeries()
        assertEquals(4, t.get("/api/sessions?${range(start, 30)}", trainer).body.size())
    }

    @Test
    fun `suresiz seri 12 hafta uretilir, zaman ilerledikce uzatilir`() {
        val (trainer, student, relId) = pair()
        val start = nextMondayAt(20)
        val created = t.post("/api/sessions", student, sessionBody(relId, start, mapOf("repeatWeekly" to true)))
        assertEquals(201, created.status, created.body.toString())
        val initialCount = created.body.size()
        assertTrue(initialCount in 11..13, "ilk üretim $initialCount ders")

        t.post("/api/sessions/${created.body[0]["id"].asText()}/respond", trainer, mapOf("accept" to true))

        // Zamanı 3 hafta ileri al: arka plan işi 3 haftalık daha ders üretmeli.
        t.clock.now = t.clock.now.plus(Duration.ofDays(21))
        val added = t.sessions.extendSeries()
        assertEquals(3, added)
        assertEquals(0, t.sessions.extendSeries(), "ikinci çalıştırma yeni ders üretmemeli")

        val seriesId = UUID.fromString(created.body[0]["seriesId"].asText())
        val count = t.database.dsl.fetchCount(SESSIONS, SESSIONS.SERIES_ID.eq(seriesId))
        assertEquals(initialCount + 3, count)
        t.clock.now = java.time.Instant.now()
    }

    @Test
    fun `iliski bitince gelecek dersler iptal olur, gecmis dersler eski hocada kalir`() {
        val (trainer, student, relId) = pair()
        val future = nextMondayAt(16)
        val futureId = t.post("/api/sessions", trainer, sessionBody(relId, future)).body[0]["id"].asText()
        t.post("/api/sessions/$futureId/respond", student, mapOf("accept" to true))

        // Geçmişte yapılmış bir ders (API geçmişe ders eklemeye izin vermediği için doğrudan yazılır).
        val past = ZonedDateTime.now(SessionRules.ZONE).minusDays(7).withHour(10).withMinute(0).withSecond(0).withNano(0)
        val pastId = UUID.randomUUID()
        val trainerId = UUID.fromString(t.get("/api/me", trainer).body["id"].asText())
        val studentId = UUID.fromString(t.get("/api/me", student).body["id"].asText())
        t.database.dsl.insertInto(SESSIONS)
            .set(SESSIONS.ID, pastId)
            .set(SESSIONS.TRAINER_ID, trainerId)
            .set(SESSIONS.STARTS_AT, past.toOffsetDateTime())
            .set(SESSIONS.ENDS_AT, past.plusHours(1).toOffsetDateTime())
            .set(SESSIONS.STATUS, "completed")
            .set(SESSIONS.LOCATION_TYPE, "gym")
            .set(SESSIONS.REQUESTED_BY, trainerId)
            .execute()
        t.database.dsl.insertInto(SESSION_PARTICIPANTS)
            .set(SESSION_PARTICIPANTS.SESSION_ID, pastId)
            .set(SESSION_PARTICIPANTS.STUDENT_ID, studentId)
            .set(SESSION_PARTICIPANTS.RELATIONSHIP_ID, UUID.fromString(relId))
            .set(SESSION_PARTICIPANTS.STATUS, "attended")
            .execute()

        val ended = t.post("/api/relationships/$relId/end", student)
        assertEquals("ended", ended.body["status"].asText())

        val studentCal = t.get("/api/sessions?${range(past, 30)}", student).body
        assertEquals(listOf("completed", "cancelled"), statuses(studentCal))
        assertEquals("Hoca ${trainer.substringBefore('@')}", studentCal[0]["trainer"]["displayName"].asText())
        assertEquals(2, t.get("/api/sessions?${range(past, 30)}", trainer).body.size())

        // Bitmiş bağlantı üzerinden yeni ders istenemez.
        assertEquals(409, t.post("/api/sessions", trainer, sessionBody(relId, future.plusWeeks(1))).status)
    }

    @Test
    fun `baskasinin dersi gorulemez ve yanitlanamaz`() {
        val (trainer, student, relId) = pair()
        val id = t.post("/api/sessions", trainer, sessionBody(relId, nextMondayAt(15))).body[0]["id"].asText()
        val detail = t.get("/api/sessions/$id", student)
        assertEquals(200, detail.status)
        assertEquals(true, detail.body["canRespond"].asBoolean())
        assertEquals(404, t.get("/api/sessions/$id", "yabanci@ornek.com").status)
        assertEquals(404, t.post("/api/sessions/$id/respond", "yabanci@ornek.com", mapOf("accept" to true)).status)
    }

    @Test
    fun `ogrenci sadece hocanin calisma saatlerinde ders isteyebilir, hoca her saate koyabilir`() {
        val (trainer, student, relId) = pair()
        // Saat girilmemişken her saat açık.
        assertEquals(0, t.get("/api/me/availability", trainer).body["slots"].size())
        assertEquals(201, t.post("/api/sessions", student, sessionBody(relId, nextMondayAt(7))).status)

        // Geçersiz aralıklar reddedilir.
        val bad = listOf(
            mapOf("weekday" to 8, "start" to "09:00", "end" to "18:00"),
            mapOf("weekday" to 1, "start" to "18:00", "end" to "09:00"),
            mapOf("weekday" to 1, "start" to "09:15", "end" to "18:00"),
            mapOf("weekday" to 1, "start" to "9", "end" to "18:00"),
        )
        bad.forEach { assertEquals(400, t.put("/api/me/availability", trainer, mapOf("slots" to listOf(it))).status, it.toString()) }
        val overlap = listOf(
            mapOf("weekday" to 1, "start" to "09:00", "end" to "13:00"),
            mapOf("weekday" to 1, "start" to "12:00", "end" to "18:00"),
        )
        assertEquals("overlapping_slots", t.put("/api/me/availability", trainer, mapOf("slots" to overlap)).body["error"]["code"].asText())

        // Pazartesi 09:00-12:00 ve 14:00-18:00.
        val slots = listOf(
            mapOf("weekday" to 1, "start" to "14:00", "end" to "18:00"),
            mapOf("weekday" to 1, "start" to "09:00", "end" to "12:00"),
        )
        val saved = t.put("/api/me/availability", trainer, mapOf("slots" to slots))
        assertEquals(200, saved.status, saved.body.toString())
        assertEquals(listOf("09:00", "14:00"), saved.body["slots"].map { it["start"].asText() })
        assertEquals(2, t.get("/api/relationships/$relId/availability", student).body["slots"].size())

        // Aralığa tamamen sığan istek kabul, taşan veya dışındaki istek reddedilir.
        assertEquals(201, t.post("/api/sessions", student, sessionBody(relId, nextMondayAt(9))).status)
        assertEquals(201, t.post("/api/sessions", student, sessionBody(relId, nextMondayAt(17))).status)
        val spill = t.post("/api/sessions", student, sessionBody(relId, nextMondayAt(11, 30)))
        assertEquals("outside_working_hours", spill.body["error"]["code"].asText())
        assertTrue(spill.body["error"]["message"].asText().contains("09:00–12:00"))
        assertEquals(400, t.post("/api/sessions", student, sessionBody(relId, nextMondayAt(12, 30))).status)
        val tuesday = t.post("/api/sessions", student, sessionBody(relId, nextMondayAt(10).plusDays(1)))
        assertTrue(tuesday.body["error"]["message"].asText().contains("Salı"))

        // Hoca kendisi saat dışına da ders koyabilir; tekrar eden istekte de kural geçerli.
        assertEquals(201, t.post("/api/sessions", trainer, sessionBody(relId, nextMondayAt(20))).status)
        assertEquals(400, t.post("/api/sessions", student, sessionBody(relId, nextMondayAt(19), mapOf("repeatWeekly" to true))).status)

        // Boş liste sınırı kaldırır.
        assertEquals(0, t.put("/api/me/availability", trainer, mapOf("slots" to emptyList<Any>())).body["slots"].size())
        assertEquals(201, t.post("/api/sessions", student, sessionBody(relId, nextMondayAt(13))).status)
    }

    @Test
    fun `calisma saatleri gunun tamamini kapsayabilir, gece yarisina kadar 24 00 ile biter`() {
        val (trainer, student, relId) = pair()
        // Gece yarısından sabaha: Pazartesi 00:00-02:00 ve 22:00-24:00.
        val slots = listOf(
            mapOf("weekday" to 1, "start" to "22:00", "end" to "24:00"),
            mapOf("weekday" to 1, "start" to "00:00", "end" to "02:00"),
        )
        val saved = t.put("/api/me/availability", trainer, mapOf("slots" to slots))
        assertEquals(200, saved.status, saved.body.toString())
        assertEquals(listOf("00:00", "22:00"), saved.body["slots"].map { it["start"].asText() })
        assertEquals(listOf("02:00", "24:00"), saved.body["slots"].map { it["end"].asText() })

        // Aralığa sığan istekler kabul edilir; gece yarısını aşan ya da dışında kalan reddedilir.
        assertEquals(201, t.post("/api/sessions", student, sessionBody(relId, nextMondayAt(23))).status)
        assertEquals(201, t.post("/api/sessions", student, sessionBody(relId, nextMondayAt(0, 30))).status)
        assertEquals("outside_working_hours", t.post("/api/sessions", student, sessionBody(relId, nextMondayAt(23, 30))).body["error"]["code"].asText())
        assertEquals("outside_working_hours", t.post("/api/sessions", student, sessionBody(relId, nextMondayAt(5))).body["error"]["code"].asText())

        // 24:00 yalnızca bitiş olabilir.
        val badStart = listOf(mapOf("weekday" to 1, "start" to "24:00", "end" to "24:00"))
        assertEquals(400, t.put("/api/me/availability", trainer, mapOf("slots" to badStart)).status)
    }

    @Test
    fun `haftaya ozel duzen sadece o haftayi degistirir, kapali duzen her saati kapatir`() {
        val trainer = "hafta-hoca@ornek.com"
        val student = "hafta-ogrenci@ornek.com"
        val code = t.createInvite(trainer).body["code"].asText()
        val relId = t.post("/api/invites/accept", student, mapOf("code" to code)).body["id"].asText()
        val monday = LocalDate.now(SessionRules.ZONE).plusWeeks(2).with(DayOfWeek.MONDAY)
        fun request(date: LocalDate, hour: Int, minutes: Int = 60) = t.post(
            "/api/sessions", student,
            mapOf(
                "relationshipId" to relId,
                "startsAt" to date.atTime(hour, 0).atZone(SessionRules.ZONE).toOffsetDateTime().toString(),
                "durationMinutes" to minutes,
            ),
        ).status
        fun slot(start: String, end: String) = mapOf("weekday" to 1, "start" to start, "end" to end)

        // Uç uca aralıklar birleşir: 10:00-12:00 arasına yayılan ders sığar.
        val saved = t.put("/api/me/availability", trainer, mapOf("slots" to listOf(slot("10:00", "11:00"), slot("11:00", "12:00")), "restricted" to true))
        assertEquals(1, saved.body["slots"].size())

        val special = t.put("/api/me/availability", trainer, mapOf("slots" to listOf(slot("15:00", "18:00")), "week" to monday.toString()))
        assertEquals(200, special.status, special.body.toString())
        assertEquals(true, special.body["override"].asBoolean())
        assertEquals(400, request(monday, 10))
        assertEquals(201, request(monday, 15))
        assertEquals(201, request(monday.plusWeeks(1), 10, 120))
        assertEquals(400, request(monday.plusWeeks(1), 16))
        assertEquals(1, t.get("/api/relationships/$relId/availability", student).body["weeks"].size())

        val reset = t.delete("/api/me/availability/weeks/$monday", trainer)
        assertEquals(false, reset.body["override"].asBoolean())
        assertEquals(201, request(monday, 10))

        // Sınır açıkken boş liste: her saat kapalı.
        t.put("/api/me/availability", trainer, mapOf("slots" to emptyList<Any>(), "restricted" to true))
        assertEquals(400, request(monday.plusWeeks(2), 10))

        val body = mapOf("slots" to emptyList<Any>(), "week" to monday.plusDays(1).toString())
        assertEquals(400, t.put("/api/me/availability", trainer, body).status)
        assertEquals(400, t.put("/api/me/availability", trainer, body + ("week" to monday.minusWeeks(5).toString())).status)
    }
}
