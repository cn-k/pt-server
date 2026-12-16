package app.pt

import app.pt.sessions.SessionRules
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NotificationApiTest {
    private lateinit var t: TestApp
    private var counter = 0

    @BeforeAll
    fun setUp() {
        t = TestApp()
    }

    @AfterAll
    fun tearDown() = t.close()

    private data class Pair3(val trainer: String, val student: String, val relId: String)

    private fun pair(): Pair3 {
        counter++
        val trainer = "bildirim-hoca$counter@ornek.com"
        val student = "bildirim-ogrenci$counter@ornek.com"
        t.patch("/api/me", trainer, mapOf("displayName" to "Hoca $counter"))
        t.patch("/api/me", student, mapOf("displayName" to "Öğrenci $counter"))
        val code = t.post("/api/invites", trainer).body["code"].asText()
        val rel = t.post("/api/invites/accept", student, mapOf("code" to code))
        return Pair3(trainer, student, rel.body["id"].asText())
    }

    private fun nextMondayAt(hour: Int): ZonedDateTime {
        val monday = LocalDate.now(SessionRules.ZONE).plusDays(2).with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        return ZonedDateTime.of(monday, LocalTime.of(hour, 0), SessionRules.ZONE)
    }

    private fun request(p: Pair3, start: ZonedDateTime) = t.post(
        "/api/sessions", p.student,
        mapOf("relationshipId" to p.relId, "startsAt" to start.toOffsetDateTime().toString(), "durationMinutes" to 60),
    )

    private fun sentTo(token: String) = t.push.sent.filter { it.token == token }

    @Test
    fun `ders istegi, kabul, iptal ve hatirlatma bildirimi gider`() {
        val p = pair()
        val trainerToken = "ExponentPushToken[hoca$counter]"
        val studentToken = "ExponentPushToken[ogrenci$counter]"
        assertEquals(400, t.put("/api/me/push-token", p.trainer, mapOf("token" to "gecersiz")).status)
        assertEquals(204, t.put("/api/me/push-token", p.trainer, mapOf("token" to trainerToken, "platform" to "android")).status)
        assertEquals(204, t.put("/api/me/push-token", p.student, mapOf("token" to studentToken, "platform" to "ios")).status)

        // Öğrenci ister: hocaya "Yeni ders isteği".
        val sessionId = request(p, nextMondayAt(18)).body[0]["id"].asText()
        t.notifications.sendPending()
        val toTrainer = sentTo(trainerToken).single()
        assertEquals("Yeni ders isteği", toTrainer.title)
        assertTrue(toTrainer.body.startsWith("Öğrenci $counter · "), toTrainer.body)
        assertTrue(toTrainer.body.contains("18:00"), toTrainer.body)
        assertEquals(sessionId, toTrainer.data["sessionId"])
        assertEquals(0, sentTo(studentToken).size)

        // Hoca kabul eder: öğrenciye "kabul edildi". Gönderilen bildirim tekrar gitmez.
        t.post("/api/sessions/$sessionId/respond", p.trainer, mapOf("accept" to true))
        t.notifications.sendPending()
        assertEquals("Ders isteğin kabul edildi", sentTo(studentToken).single().title)
        assertEquals(1, sentTo(trainerToken).size)

        // Varsayılan: dersten önceki akşam 22:00'de iki tarafa bir kez "Yarın dersin var".
        val eve = nextMondayAt(18).toLocalDate().minusDays(1).atTime(22, 0).atZone(SessionRules.ZONE)
        t.clock.now = eve.minusMinutes(5).toInstant()
        assertEquals(0, t.notifications.enqueueReminders())
        t.clock.now = eve.plusMinutes(5).toInstant()
        assertEquals(1, t.notifications.enqueueReminders())
        assertEquals(0, t.notifications.enqueueReminders())
        t.notifications.sendPending()
        assertEquals("Yarın dersin var", sentTo(trainerToken).last().title)
        assertEquals("18:00 · Hoca $counter", sentTo(studentToken).last().body)

        // Hoca iptal eder: öğrenciye "iptal edildi", neden de yazar.
        t.clock.now = Instant.now()
        t.post("/api/sessions/$sessionId/cancel", p.trainer, mapOf("reason" to "Hastayım"))
        t.notifications.sendPending()
        val cancelled = sentTo(studentToken).last()
        assertEquals("Ders iptal edildi", cancelled.title)
        assertTrue(cancelled.body.endsWith("Hastayım"), cancelled.body)
    }

    @Test
    fun `paket bitmek uzereyken iki tarafa haber verilir`() {
        val p = pair()
        val studentToken = "ExponentPushToken[paket$counter]"
        t.put("/api/me/push-token", p.student, mapOf("token" to studentToken))
        t.post("/api/relationships/${p.relId}/packages", p.trainer, mapOf("credits" to 2))
        val id = request(p, nextMondayAt(9)).body[0]["id"].asText()
        t.post("/api/sessions/$id/respond", p.trainer, mapOf("accept" to true))
        t.notifications.sendPending()
        assertTrue(sentTo(studentToken).any { it.title == "Paketin bitiyor" && it.body.startsWith("Pakette 1 ders hakkı kaldı") })
    }

    @Test
    fun `hoca hatirlatma zamanini ve paket esigini ayarlar`() {
        val p = pair()
        val studentToken = "ExponentPushToken[ayar$counter]"
        t.put("/api/me/push-token", p.student, mapOf("token" to studentToken))
        val defaults = t.get("/api/me/notification-settings", p.trainer).body
        assertEquals("evening", defaults["reminderMode"].asText())
        assertEquals(22, defaults["eveningHour"].asInt())
        assertEquals(1, defaults["lowCreditThreshold"].asInt())
        assertEquals(400, t.put("/api/me/notification-settings", p.trainer, mapOf("reminderMode" to "dun")).status)
        assertEquals(400, t.put("/api/me/notification-settings", p.trainer, mapOf("hoursBefore" to 0)).status)
        val saved = t.put("/api/me/notification-settings", p.trainer, mapOf("reminderMode" to "hours", "hoursBefore" to 3, "lowCreditThreshold" to 3))
        assertEquals(200, saved.status)
        assertEquals(3, t.get("/api/me/notification-settings", p.trainer).body["hoursBefore"].asInt())

        // Eşik 3: 5 haklı pakette 2 ders kabul edilince (5 -> 4 -> 3) bir kez haber verilir.
        t.post("/api/relationships/${p.relId}/packages", p.trainer, mapOf("credits" to 5))
        val first = request(p, nextMondayAt(9)).body[0]["id"].asText()
        t.post("/api/sessions/$first/respond", p.trainer, mapOf("accept" to true))
        t.notifications.sendPending()
        assertEquals(0, sentTo(studentToken).count { it.title == "Paketin bitiyor" })
        val second = request(p, nextMondayAt(11)).body[0]["id"].asText()
        t.post("/api/sessions/$second/respond", p.trainer, mapOf("accept" to true))
        t.notifications.sendPending()
        assertEquals("Pakette 3 ders hakkı kaldı. Yenilemek için hocanla konuş.", sentTo(studentToken).single { it.title == "Paketin bitiyor" }.body)

        // Hatırlatma 3 saat önce: önceki akşam gitmez, 09:00 dersi için 06:00'dan sonra gider.
        val nine = nextMondayAt(9)
        t.clock.now = nine.toLocalDate().minusDays(1).atTime(22, 30).atZone(SessionRules.ZONE).toInstant()
        assertEquals(0, t.notifications.enqueueReminders())
        t.clock.now = nine.minusHours(3).plusMinutes(1).toInstant()
        assertEquals(1, t.notifications.enqueueReminders())
        t.notifications.sendPending()
        assertEquals("Dersin 09:00'da", sentTo(studentToken).last().title)

        // Kapalı: hatırlatma hiç gitmez.
        t.put("/api/me/notification-settings", p.trainer, mapOf("reminderMode" to "off"))
        t.clock.now = nextMondayAt(11).minusMinutes(10).toInstant()
        assertEquals(0, t.notifications.enqueueReminders())
        t.clock.now = Instant.now()
    }

    @Test
    fun `kayitsiz cihaz silinir, cikista adres kaldirilir, adres yeni hesaba gecer`() {
        val p = pair()
        val token = "ExponentPushToken[eski$counter]"
        t.put("/api/me/push-token", p.trainer, mapOf("token" to token))
        t.push.deadTokens += token
        request(p, nextMondayAt(10))
        t.notifications.sendPending()
        t.push.deadTokens -= token
        request(p, nextMondayAt(12))
        t.notifications.sendPending()
        assertEquals(1, sentTo(token).size)

        // Aynı cihazda önce öğrenci, sonra hoca girerse bildirim son girene gider.
        val shared = "ExponentPushToken[ortak$counter]"
        t.put("/api/me/push-token", p.student, mapOf("token" to shared))
        t.put("/api/me/push-token", p.trainer, mapOf("token" to shared))
        request(p, nextMondayAt(14))
        t.notifications.sendPending()
        assertEquals("Yeni ders isteği", sentTo(shared).single().title)

        assertEquals(204, t.delete("/api/me/push-token", p.trainer, mapOf("token" to shared)).status)
        request(p, nextMondayAt(16))
        t.notifications.sendPending()
        assertEquals(1, sentTo(shared).size)
    }
}
