package app.pt

import app.pt.sessions.SessionRules
import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CreditApiTest {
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
        val trainer = "kredi-hoca$counter@ornek.com"
        val student = "kredi-ogrenci$counter@ornek.com"
        val code = t.createInvite(trainer).body["code"].asText()
        val rel = t.post("/api/invites/accept", student, mapOf("code" to code))
        assertEquals(200, rel.status)
        return Pair3(trainer, student, rel.body["id"].asText())
    }

    private fun nextMondayAt(hour: Int): ZonedDateTime {
        val monday = LocalDate.now(SessionRules.ZONE).plusDays(2).with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        return ZonedDateTime.of(monday, LocalTime.of(hour, 0), SessionRules.ZONE)
    }

    /** Öğrenci ister, hoca kabul eder. Kabul edilen derslerin listesini döndürür. */
    private fun scheduled(p: Pair3, start: ZonedDateTime, weeks: Int = 1): List<JsonNode> {
        val body = mutableMapOf<String, Any?>(
            "relationshipId" to p.relId,
            "startsAt" to start.toOffsetDateTime().toString(),
            "durationMinutes" to 60,
        )
        if (weeks > 1) {
            body["repeatWeekly"] = true
            body["repeatUntil"] = start.toLocalDate().plusWeeks(weeks - 1L).toString()
        }
        val created = t.post("/api/sessions", p.student, body)
        assertEquals(201, created.status, created.body.toString())
        val accepted = t.post("/api/sessions/${created.body[0]["id"].asText()}/respond", p.trainer, mapOf("accept" to true))
        assertEquals(200, accepted.status, accepted.body.toString())
        return accepted.body.toList()
    }

    private fun credits(p: Pair3, who: String = p.trainer): JsonNode {
        val r = t.get("/api/relationships/${p.relId}/credits", who)
        assertEquals(200, r.status, r.body.toString())
        return r.body
    }

    private fun addPackage(p: Pair3, credits: Int, extra: Map<String, Any?> = emptyMap()): JsonNode {
        val r = t.post("/api/relationships/${p.relId}/packages", p.trainer, mapOf("credits" to credits) + extra)
        assertEquals(201, r.status, r.body.toString())
        return r.body
    }

    private fun session(id: String, who: String) = t.get("/api/sessions/$id", who).body

    @Test
    fun `onaylanan dersler paketten rezerve edilir, yetmeyenler yeni paketle karsilanir`() {
        val p = pair()
        addPackage(p, 3, mapOf("price" to 4500, "note" to "Ekim paketi"))
        val sessions = scheduled(p, nextMondayAt(18), weeks = 5)
        assertEquals(5, sessions.size)

        var c = credits(p)
        assertEquals(0, c["remaining"].asInt())
        assertEquals(3, c["reserved"].asInt())
        assertEquals(2, c["uncoveredUpcoming"].asInt())
        // İlk üç ders karşılanır, son ikisi paketsiz kalır.
        assertEquals(
            listOf("reserved", "reserved", "reserved", "none", "none"),
            sessions.map { session(it["id"].asText(), p.student)["creditState"].asText() },
        )

        addPackage(p, 10)
        c = credits(p)
        assertEquals(8, c["remaining"].asInt())
        assertEquals(5, c["reserved"].asInt())
        assertEquals(0, c["uncoveredUpcoming"].asInt())

        // Öğrenci de görebilir, bağlantı listesinde kalan hak görünür.
        assertEquals(8, credits(p, p.student)["remaining"].asInt())
        val rel = t.get("/api/relationships", p.student).body.first { it["id"].asText() == p.relId }
        assertEquals(8, rel["creditsRemaining"].asInt())
    }

    @Test
    fun `erken iptal iade eder, ogrencinin gec iptali hakki yakar, hocanin iptali iade eder`() {
        val p = pair()
        addPackage(p, 5)
        val start = nextMondayAt(18)
        val (early, late, byTrainer) = listOf(scheduled(p, start), scheduled(p, start.plusHours(2)), scheduled(p, start.plusHours(4)))
            .map { it.single()["id"].asText() }
        assertEquals(2, credits(p)["remaining"].asInt())

        assertFalse(session(early, p.student)["lateCancelBurnsCredit"].asBoolean())
        assertEquals(200, t.post("/api/sessions/$early/cancel", p.student, mapOf("scope" to "this")).status)
        assertEquals("none", session(early, p.student)["creditState"].asText())
        assertEquals(3, credits(p)["remaining"].asInt())

        // Dersten 3 saat önce: varsayılan kural 12 saat, geç iptal sayılır.
        t.clock.now = start.plusHours(2).minusHours(3).toInstant()
        assertTrue(session(late, p.student)["lateCancelBurnsCredit"].asBoolean())
        assertFalse(session(late, p.trainer)["lateCancelBurnsCredit"].asBoolean())
        assertEquals(200, t.post("/api/sessions/$late/cancel", p.student, mapOf("scope" to "this")).status)
        assertEquals("burned", session(late, p.student)["creditState"].asText())
        val c = credits(p)
        assertEquals(3, c["remaining"].asInt())
        assertEquals(1, c["packages"][0]["burned"].asInt())

        assertEquals(200, t.post("/api/sessions/$byTrainer/cancel", p.trainer, mapOf("scope" to "this")).status)
        assertEquals("none", session(byTrainer, p.student)["creditState"].asText())
        assertEquals(4, credits(p)["remaining"].asInt())
    }

    @Test
    fun `hoca gec iptal kuralini kapatirsa hak iade edilir`() {
        val p = pair()
        val policy = t.put("/api/me/policy", p.trainer, mapOf("lateCancelBurns" to false, "cancelWindowHours" to 24))
        assertEquals(200, policy.status, policy.body.toString())
        assertEquals(24, t.get("/api/me/policy", p.trainer).body["cancelWindowHours"].asInt())
        assertEquals(400, t.put("/api/me/policy", p.trainer, mapOf("cancelWindowHours" to 500)).status)

        addPackage(p, 2)
        val start = nextMondayAt(9)
        val id = scheduled(p, start).single()["id"].asText()
        t.clock.now = start.minusHours(1).toInstant()
        assertEquals(200, t.post("/api/sessions/$id/cancel", p.student, mapOf("scope" to "this")).status)
        assertEquals(2, credits(p)["remaining"].asInt())
        assertFalse(credits(p, p.student)["policy"]["lateCancelBurns"].asBoolean())
    }

    @Test
    fun `ders yapilinca hak kullanilir, gelmeyince yanar, duzeltilince kullanilmis olur`() {
        val p = pair()
        addPackage(p, 4)
        val start = nextMondayAt(11)
        val (done, missed) = listOf(scheduled(p, start), scheduled(p, start.plusHours(2))).map { it.single()["id"].asText() }

        // Ders başlamadan yoklama alınamaz.
        assertEquals(409, t.post("/api/sessions/$missed/attendance", p.trainer, mapOf("attended" to false)).status)

        t.clock.now = start.plusHours(4).toInstant()
        assertEquals(2, t.sessions.completePastSessions())
        assertEquals("consumed", session(done, p.student)["creditState"].asText())

        assertTrue(session(missed, p.trainer)["canMarkAttendance"].asBoolean())
        assertEquals(403, t.post("/api/sessions/$missed/attendance", p.student, mapOf("attended" to false)).status)
        val noShow = t.post("/api/sessions/$missed/attendance", p.trainer, mapOf("attended" to false))
        assertEquals(200, noShow.status, noShow.body.toString())
        assertEquals("no_show", noShow.body["status"].asText())
        assertEquals("burned", noShow.body["creditState"].asText())
        assertEquals(2, credits(p)["remaining"].asInt())

        val fixed = t.post("/api/sessions/$missed/attendance", p.trainer, mapOf("attended" to true))
        assertEquals("completed", fixed.body["status"].asText())
        assertEquals("consumed", fixed.body["creditState"].asText())
        val pkg = credits(p)["packages"][0]
        assertEquals(2, pkg["consumed"].asInt())
        assertEquals(0, pkg["burned"].asInt())
        assertEquals(2, pkg["remaining"].asInt())
    }

    @Test
    fun `gelmeme hak yakmiyorsa iade edilir ve siradaki paketsiz derse gecer`() {
        val p = pair()
        t.put("/api/me/policy", p.trainer, mapOf("noShowBurns" to false))
        addPackage(p, 1)
        val start = nextMondayAt(7)
        val first = scheduled(p, start).single()["id"].asText()
        // Hakkı kalmayan öğrenci isteyemez; ikinci dersi hoca ekler.
        val added = t.post(
            "/api/sessions", p.trainer,
            mapOf("relationshipId" to p.relId, "startsAt" to start.plusDays(1).toOffsetDateTime().toString()),
        )
        val second = added.body[0]["id"].asText()
        assertEquals(200, t.post("/api/sessions/$second/respond", p.student, mapOf("accept" to true)).status)
        assertEquals("none", session(second, p.student)["creditState"].asText())

        t.clock.now = start.plusMinutes(30).toInstant()
        val r = t.post("/api/sessions/$first/attendance", p.trainer, mapOf("attended" to false))
        assertEquals("none", r.body["creditState"].asText())
        assertEquals("reserved", session(second, p.student)["creditState"].asText())
    }

    @Test
    fun `saati gecmis istek yanitlanamaz ve hak dusmez`() {
        val p = pair()
        addPackage(p, 2)
        val start = nextMondayAt(7)
        val body = mapOf("relationshipId" to p.relId, "startsAt" to start.toOffsetDateTime().toString())
        val id = t.post("/api/sessions", p.student, body).body[0]["id"].asText()

        // Ders sürerken hâlâ yanıtlanabilir, bitince yanıtlanamaz.
        t.clock.now = start.plusMinutes(5).toInstant()
        assertEquals(true, session(id, p.trainer)["canRespond"].asBoolean())
        t.clock.now = start.plusMinutes(61).toInstant()
        assertEquals(false, session(id, p.trainer)["canRespond"].asBoolean())
        val res = t.post("/api/sessions/$id/respond", p.trainer, mapOf("accept" to true))
        assertEquals("expired", res.body["error"]["code"].asText())
        assertEquals("requested", session(id, p.trainer)["status"].asText())
    }

    @Test
    fun `suresi dolan istegi hoca yapildi olarak isleyebilir, gelmedi olarak isleyemez`() {
        val p = pair()
        addPackage(p, 2)
        val start = nextMondayAt(7)
        val body = mapOf("relationshipId" to p.relId, "startsAt" to start.toOffsetDateTime().toString())
        val id = t.post("/api/sessions", p.trainer, body).body[0]["id"].asText()
        val path = "/api/sessions/$id/attendance"

        t.clock.now = start.plusMinutes(30).toInstant()
        assertEquals(409, t.post(path, p.trainer, mapOf("attended" to true)).status)
        t.clock.now = start.plusMinutes(61).toInstant()
        assertEquals(true, session(id, p.trainer)["canMarkAttendance"].asBoolean())
        assertEquals(409, t.post(path, p.trainer, mapOf("attended" to false)).status)
        assertEquals(403, t.post(path, p.student, mapOf("attended" to true)).status)

        val done = t.post(path, p.trainer, mapOf("attended" to true))
        assertEquals("completed", done.body["status"].asText())
        assertEquals("consumed", done.body["creditState"].asText())
    }

    @Test
    fun `ders paketin bitis tarihinden sonraya tasinirsa hak o paketten ayrilmaz`() {
        val p = pair()
        val start = nextMondayAt(7)
        addPackage(p, 2, mapOf("expiresOn" to start.toLocalDate().plusDays(2).toString()))
        val id = scheduled(p, start).single()["id"].asText()
        assertEquals("reserved", session(id, p.student)["creditState"].asText())

        val later = start.plusDays(7).toOffsetDateTime().toString()
        assertEquals(200, t.post("/api/sessions/$id/reschedule", p.trainer, mapOf("startsAt" to later)).status)
        val body = mapOf("accept" to true, "startsAt" to later)
        assertEquals(200, t.post("/api/sessions/$id/reschedule/respond", p.student, body).status)
        assertEquals("none", session(id, p.student)["creditState"].asText())
    }

    @Test
    fun `paket sadece tanimlandigi andan sonra baslayan dersleri karsilar`() {
        val p = pair()
        val past = nextMondayAt(7)
        scheduled(p, past)
        t.clock.now = past.plusHours(3).toInstant()
        t.sessions.completePastSessions()

        // Ders paketsiz yapıldı; sonradan paket girilince ondan düşülmez.
        addPackage(p, 10)
        assertEquals(10, credits(p)["remaining"].asInt())

        // Paketten sonraki ders paketten düşer.
        scheduled(p, past.plusWeeks(1))
        assertEquals(9, credits(p)["remaining"].asInt())
    }

    @Test
    fun `iki hocasi olan ogrencinin hakki dersin hocasinin paketinden dusulur`() {
        val a = pair()
        counter++
        val trainerB = "kredi-hoca$counter@ornek.com"
        val code = t.createInvite(trainerB).body["code"].asText()
        val relB = t.post("/api/invites/accept", a.student, mapOf("code" to code))
        assertEquals(200, relB.status)
        val b = Pair3(trainerB, a.student, relB.body["id"].asText())
        assertTrue(a.relId != b.relId)

        addPackage(a, 5)
        addPackage(b, 3)

        val start = nextMondayAt(7)
        scheduled(a, start, weeks = 2)
        val bLesson = scheduled(b, start.plusHours(3)).single()["id"].asText()

        assertEquals(3, credits(a)["remaining"].asInt())
        assertEquals(2, credits(b)["remaining"].asInt())

        // B'nin dersi iptal olunca yalnızca B'nin hakkı geri gelir.
        assertEquals(200, t.post("/api/sessions/$bLesson/cancel", b.trainer).status)
        assertEquals(3, credits(a)["remaining"].asInt())
        assertEquals(3, credits(b)["remaining"].asInt())

        // Hocalar birbirinin ders sayacını ve geçmişini görmez; öğrenci iki bağlantıyı ayrı görür.
        t.clock.now = start.plusWeeks(3).toInstant()
        t.sessions.completePastSessions()
        assertEquals(2, t.get("/api/relationships/${a.relId}/metrics", a.student).body["completedTotal"].asInt())
        assertEquals(0, t.get("/api/relationships/${b.relId}/metrics", a.student).body["completedTotal"].asInt())
    }

    @Test
    fun `dolu saatleri hoca her zaman, ogrenci sadece hoca paylastiysa gorur`() {
        val p = pair()
        val start = nextMondayAt(9)
        val id = scheduled(p, start).single()["id"].asText()
        fun enc(x: ZonedDateTime) = java.net.URLEncoder.encode(x.toOffsetDateTime().toString(), "UTF-8")
        val range = "from=${enc(start.minusHours(1))}&to=${enc(start.plusHours(5))}"
        fun busy(who: String, extra: String = "") = t.get("/api/relationships/${p.relId}/busy?$range$extra", who)

        // Hoca kendi dolu saatini görür; ders ayrıntısı yok.
        val own = busy(p.trainer)
        assertEquals(200, own.status, own.body.toString())
        assertEquals(1, own.body.size())
        assertEquals(setOf("startsAt", "endsAt"), own.body[0].fieldNames().asSequence().toSet())
        // Saati değiştirilen ders kendini dolu saymaz.
        assertEquals(0, busy(p.trainer, "&ignore=$id").body.size())

        // Öğrenci: paylaşılmadıysa yasak, paylaşılınca görür; yalnızca hoca değiştirebilir.
        assertEquals(403, busy(p.student).status)
        assertEquals(403, t.put("/api/relationships/${p.relId}/calendar-sharing", p.student, mapOf("shared" to true)).status)
        val shared = t.put("/api/relationships/${p.relId}/calendar-sharing", p.trainer, mapOf("shared" to true))
        assertEquals(200, shared.status, shared.body.toString())
        assertTrue(shared.body["calendarShared"].asBoolean())
        assertEquals(1, busy(p.student).body.size())

        // Başka bir hocanın dolu saatleri bu bağlantıdan görünmez.
        val other = pair()
        assertEquals(0, t.get("/api/relationships/${other.relId}/busy?$range", other.trainer).body.size())
        assertEquals(404, t.get("/api/relationships/${p.relId}/busy?$range", other.student).status)
    }

    @Test
    fun `paketsiz yapilan ders icin hatirlatma gelir, hakka islenir ya da kapatilir`() {
        val p = pair()
        val first = nextMondayAt(7)
        val lessonA = scheduled(p, first).single()["id"].asText()
        val lessonB = scheduled(p, first.plusHours(2)).single()["id"].asText()
        t.clock.now = first.plusHours(5).toInstant()
        t.sessions.completePastSessions()

        // Paket yokken hatırlatma anlamsız (düşülecek hak yok).
        assertEquals(0, credits(p)["uncoveredPastLessons"].size())

        addPackage(p, 3)
        assertEquals(3, credits(p)["remaining"].asInt())
        val list = credits(p)["uncoveredPastLessons"]
        assertEquals(2, list.size())
        // Öğrenci hatırlatmayı görmez ve işlem yapamaz.
        assertEquals(0, credits(p, p.student)["uncoveredPastLessons"].size())
        assertEquals(403, t.post("/api/relationships/${p.relId}/uncovered/$lessonA/charge", p.student).status)

        // Haktan düş: bu paketten 1 hak gider, defterde not görünür.
        val charged = t.post("/api/relationships/${p.relId}/uncovered/$lessonA/charge", p.trainer)
        assertEquals(200, charged.status, charged.body.toString())
        assertEquals(2, charged.body["remaining"].asInt())
        assertEquals(listOf(lessonB), charged.body["uncoveredPastLessons"].map { it["sessionId"].asText() })
        assertEquals(409, t.post("/api/relationships/${p.relId}/uncovered/$lessonA/charge", p.trainer).status)

        // Kapat: hak düşmez, ders bir daha önerilmez.
        val dismissed = t.post("/api/relationships/${p.relId}/uncovered/$lessonB/dismiss", p.trainer)
        assertEquals(200, dismissed.status, dismissed.body.toString())
        assertEquals(2, dismissed.body["remaining"].asInt())
        assertEquals(0, dismissed.body["uncoveredPastLessons"].size())
    }

    @Test
    fun `yanitsiz kalan istekler listelenir, hoca kaldirabilir`() {
        val p = pair()
        val start = nextMondayAt(7)
        val created = t.post(
            "/api/sessions", p.student,
            mapOf("relationshipId" to p.relId, "startsAt" to start.toOffsetDateTime().toString(), "durationMinutes" to 60),
        )
        assertEquals(201, created.status, created.body.toString())
        val id = created.body[0]["id"].asText()

        // Süresi dolmadan listede yok.
        assertEquals(0, t.get("/api/sessions/unanswered", p.trainer).body.size())
        assertEquals(409, t.post("/api/sessions/$id/dismiss-unanswered", p.trainer).status)

        t.clock.now = start.plusHours(3).toInstant()
        assertEquals(listOf(id), t.get("/api/sessions/unanswered", p.trainer).body.map { it["id"].asText() })
        // Öğrencinin listesi boş; kaldırma sadece hocaya açık.
        assertEquals(0, t.get("/api/sessions/unanswered", p.student).body.size())
        assertEquals(403, t.post("/api/sessions/$id/dismiss-unanswered", p.student).status)

        val after = t.post("/api/sessions/$id/dismiss-unanswered", p.trainer)
        assertEquals(200, after.status, after.body.toString())
        assertEquals(0, after.body.size())
        // Ders silinmez; yine "Ders yapıldı" işaretlenebilir.
        assertEquals(true, session(id, p.trainer)["canMarkAttendance"].asBoolean())

        // 30 günden eski istek listede görünmez.
        t.clock.now = start.plusDays(40).toInstant()
        assertEquals(0, t.get("/api/sessions/unanswered", p.trainer).body.size())
    }

    @Test
    fun `iki paket varsa hak eski olandan dusulur`() {
        val p = pair()
        addPackage(p, 1)
        t.clock.now = t.clock.now.plusSeconds(60)
        addPackage(p, 5)
        val start = nextMondayAt(7)
        scheduled(p, start, weeks = 2)
        val packages = t.get("/api/relationships/${p.relId}/credits", p.trainer).body["packages"]
        val remainingByTotal = packages.associate { it["totalCredits"].asInt() to it["remaining"].asInt() }
        assertEquals(0, remainingByTotal[1])
        assertEquals(4, remainingByTotal[5])
    }

    @Test
    fun `yapilan dersler hem hocanin hem ogrencinin gecmisinde gorunur`() {
        val p = pair()
        addPackage(p, 3)
        val start = nextMondayAt(7)
        val id = scheduled(p, start).single()["id"].asText()
        t.clock.now = start.plusMinutes(90).toInstant()
        t.sessions.completePastSessions()
        for (who in listOf(p.student, p.trainer)) {
            val history = t.get("/api/relationships/${p.relId}/history", who)
            assertEquals(200, history.status, history.body.toString())
            assertEquals(listOf(id), history.body.map { it["id"].asText() }, who)
        }
        val metrics = t.get("/api/relationships/${p.relId}/metrics", p.student)
        assertEquals(1, metrics.body["completedTotal"].asInt(), metrics.body.toString())
    }

    @Test
    fun `paket gecmisi eskiden yeniye, biten pakette bitis tarihi`() {
        val p = pair()
        val pkg = addPackage(p, 2)["packages"][0]
        val id = pkg["id"].asText()
        assertTrue(pkg["finishedOn"].isNull)

        t.post("/api/packages/$id/adjust", p.trainer, mapOf("amount" to -1, "note" to "ilk"))
        t.clock.now = t.clock.now.plusSeconds(60)
        val empty = t.post("/api/packages/$id/adjust", p.trainer, mapOf("amount" to -1, "note" to "ikinci"))
        assertEquals(LocalDate.ofInstant(t.clock.now, SessionRules.ZONE).toString(), empty.body["packages"][0]["finishedOn"].asText())

        val history = t.get("/api/packages/$id/history", p.student)
        assertEquals(200, history.status, history.body.toString())
        assertEquals(listOf("ilk", "ikinci"), history.body.map { it["note"].asText() })
        assertEquals(404, t.get("/api/packages/$id/history", "yabanci@ornek.com").status)
    }

    @Test
    fun `odeme durumunu sadece hoca isaretler, hak hesabini etkilemez`() {
        val p = pair()
        val unpaid = addPackage(p, 5)["packages"][0]
        assertEquals(false, unpaid["paid"].asBoolean())
        val id = unpaid["id"].asText()
        assertEquals(403, t.put("/api/packages/$id/payment", p.student, mapOf("paid" to true)).status)

        val paid = t.put("/api/packages/$id/payment", p.trainer, mapOf("paid" to true))
        assertEquals(200, paid.status, paid.body.toString())
        assertEquals(true, paid.body["packages"][0]["paid"].asBoolean())
        assertEquals(5, paid.body["remaining"].asInt())

        t.post("/api/packages/$id/close", p.trainer)
        val undone = t.put("/api/packages/$id/payment", p.trainer, mapOf("paid" to false))
        assertEquals(false, undone.body["packages"][0]["paid"].asBoolean())

        val atCreation = addPackage(p, 2, mapOf("paid" to true))["packages"]
        assertEquals(1, atCreation.count { it["paid"].asBoolean() })
    }

    @Test
    fun `paket duzeltme, kapatma ve yetki kurallari`() {
        val p = pair()
        val pkgId = addPackage(p, 2)["packages"][0]["id"].asText()

        assertEquals(403, t.post("/api/relationships/${p.relId}/packages", p.student, mapOf("credits" to 5)).status)
        assertEquals(400, t.post("/api/relationships/${p.relId}/packages", p.trainer, mapOf("credits" to 0)).status)
        assertEquals(403, t.post("/api/packages/$pkgId/adjust", p.student, mapOf("amount" to 1)).status)
        assertEquals(404, t.get("/api/relationships/${p.relId}/credits", "yabanci@ornek.com").status)

        // Üst sınır yok: düşülmemiş pakete de ders eklenir; alt sınır 0.
        val extra = t.post("/api/packages/$pkgId/adjust", p.trainer, mapOf("amount" to 1))
        assertEquals(200, extra.status, extra.body.toString())
        assertEquals(3, extra.body["remaining"].asInt())
        assertEquals(409, t.post("/api/packages/$pkgId/adjust", p.trainer, mapOf("amount" to -4)).status)
        val emptied = t.post("/api/packages/$pkgId/adjust", p.trainer, mapOf("amount" to -3))
        assertEquals(0, emptied.body["remaining"].asInt())
        assertEquals(409, t.post("/api/packages/$pkgId/adjust", p.trainer, mapOf("amount" to -1)).status)
        val back = t.post("/api/packages/$pkgId/adjust", p.trainer, mapOf("amount" to 2))
        assertEquals(2, back.body["remaining"].asInt())

        val id = scheduled(p, nextMondayAt(20)).single()["id"].asText()
        assertEquals("reserved", session(id, p.student)["creditState"].asText())

        val closed = t.post("/api/packages/$pkgId/close", p.trainer, mapOf("note" to "Öğrenci ayrıldı"))
        assertEquals(200, closed.status, closed.body.toString())
        assertEquals("closed", closed.body["packages"][0]["status"].asText())
        assertEquals(0, closed.body["remaining"].asInt())
        assertEquals(1, closed.body["uncoveredUpcoming"].asInt())
        assertEquals("none", session(id, p.student)["creditState"].asText())
        assertEquals(409, t.post("/api/packages/$pkgId/close", p.trainer).status)

        val kinds = closed.body["history"].map { it["kind"].asText() }.toSet()
        assertEquals(setOf("adjust", "reserve", "release"), kinds)
    }

    @Test
    fun `baglanti bitince gelecek derslerin haklari iade edilir`() {
        val p = pair()
        addPackage(p, 3)
        scheduled(p, nextMondayAt(16), weeks = 2)
        assertEquals(1, credits(p)["remaining"].asInt())
        assertEquals(200, t.post("/api/relationships/${p.relId}/end", p.student).status)
        val c = credits(p)
        assertEquals(3, c["remaining"].asInt())
        assertEquals(0, c["reserved"].asInt())
    }

    @Test
    fun `paketi olmayan baglantida kalan hak bos gorunur`() {
        val p = pair()
        val rel = t.get("/api/relationships", p.trainer).body.first { it["id"].asText() == p.relId }
        assertNull(rel["creditsRemaining"]?.takeUnless { it.isNull })
        val c = credits(p)
        assertEquals(0, c["remaining"].asInt())
        assertEquals(12, c["policy"]["cancelWindowHours"].asInt())
    }

    @Test
    fun `baglantinin gecmis dersleri en yeniden eskiye doner`() {
        val p = pair()
        val start = nextMondayAt(11)
        val (first, second) = listOf(scheduled(p, start), scheduled(p, start.plusHours(2))).map { it.single()["id"].asText() }
        assertEquals(0, t.get("/api/relationships/${p.relId}/history", p.trainer).body.size())

        t.clock.now = start.plusHours(4).toInstant()
        t.sessions.completePastSessions()
        val history = t.get("/api/relationships/${p.relId}/history", p.student).body
        assertEquals(listOf(second, first), history.map { it["id"].asText() })
        assertEquals(404, t.get("/api/relationships/${p.relId}/history", "yabanci-gecmis@ornek.com").status)
    }

    @Test
    fun `hoca ozeti ve ogrenci metrikleri derslerden ve paketlerden hesaplanir`() {
        val p = pair()
        addPackage(p, 2, mapOf("price" to 1500))
        addPackage(p, 1)
        val start = nextMondayAt(11)
        val (done, missed) = listOf(scheduled(p, start), scheduled(p, start.plusHours(2))).map { it.single()["id"].asText() }
        t.clock.now = start.plusHours(4).toInstant()
        t.sessions.completePastSessions()
        assertEquals(200, t.post("/api/sessions/$missed/attendance", p.trainer, mapOf("attended" to false)).status)
        assertEquals("consumed", session(done, p.trainer)["creditState"].asText())

        val summary = t.get("/api/me/summary", p.trainer).body
        assertEquals(2, summary["packagesSold"].asInt())
        assertEquals(0, BigDecimal("1500").compareTo(summary["revenue"].decimalValue()))
        assertEquals(1, summary["packagesWithoutPrice"].asInt())
        assertEquals(1, summary["lessonsCompleted"].asInt())
        assertEquals(2, summary["creditsUsed"].asInt())
        assertEquals(1, summary["activeStudents"].asInt())
        assertEquals(1, summary["remainingCredits"].asInt())
        assertEquals(p.relId, summary["lowCreditStudents"][0]["relationshipId"].asText())

        // Dönem dışında kalan paket ve ders sayılmaz.
        val future = start.plusYears(1).toOffsetDateTime()
        val empty = t.get("/api/me/summary?from=${enc(future)}&to=${enc(future.plusMonths(1))}", p.trainer).body
        assertEquals(0, empty["packagesSold"].asInt())
        assertEquals(0, empty["lessonsCompleted"].asInt())
        assertEquals(1, empty["remainingCredits"].asInt())

        val metrics = t.get("/api/relationships/${p.relId}/metrics", p.student).body
        assertEquals(1, metrics["completedTotal"].asInt())
        assertEquals(1, metrics["noShowTotal"].asInt())
        assertEquals(0.5, metrics["attendanceRate"].asDouble())
        assertEquals(404, t.get("/api/relationships/${p.relId}/metrics", "yabanci-metrik@ornek.com").status)
    }

    private fun enc(t: java.time.OffsetDateTime) = java.net.URLEncoder.encode(t.toString(), Charsets.UTF_8)

    @Test
    fun `ayni hocaya geri donen ogrencinin eski kaydi haklariyla yeniden acilir`() {
        val p = pair()
        addPackage(p, 8)
        scheduled(p, nextMondayAt(9))
        assertEquals(200, t.post("/api/relationships/${p.relId}/end", p.trainer).status)
        // Bitince gelecekteki ders iptal edilir ve hakkı iade edilir: 8 hak kalır.
        assertEquals(8, credits(p)["remaining"].asInt())

        // Davet koduyla geri dönüş: yeni kayıt oluşmaz, eski kayıt aktif olur.
        val code = t.createInvite(p.trainer).body["code"].asText()
        val back = t.post("/api/invites/accept", p.student, mapOf("code" to code))
        assertEquals(200, back.status, back.body.toString())
        assertEquals(p.relId, back.body["id"].asText())
        assertEquals("active", back.body["status"].asText())
        val list = t.get("/api/relationships", p.trainer).body.filter { it["student"]["email"]?.asText() == p.student || it["id"].asText() == p.relId }
        assertEquals(1, list.size)
        assertEquals(8, list[0]["creditsRemaining"].asInt())
        assertEquals(true, list[0]["endedAt"] == null || list[0]["endedAt"].isNull)

        // E-postayla istekle geri dönüş: kabul edilince yine eski kayıt açılır, bekleyen kayıt silinir.
        assertEquals(200, t.post("/api/relationships/${p.relId}/end", p.student).status)
        t.patch("/api/me", p.student, mapOf("acceptsEmailRequests" to true))
        t.readyToInvite(p.trainer)
        assertEquals(202, t.post("/api/relationships", p.trainer, mapOf("email" to p.student, "counterpartRole" to "student")).status)
        val pending = t.get("/api/relationships", p.student).body.single { it["status"].asText() == "pending" }
        val accepted = t.post("/api/relationships/${pending["id"].asText()}/respond", p.student, mapOf("accept" to true))
        assertEquals(200, accepted.status, accepted.body.toString())
        assertEquals(p.relId, accepted.body["id"].asText())
        assertEquals(1, t.get("/api/relationships", p.student).body.size())
        assertEquals(8, credits(p, p.student)["remaining"].asInt())
    }

    @Test
    fun `hesap silinince kisisel bilgiler ve olcumler silinir, ad ve gecmis hocada kalir`() {
        val p = pair()
        t.patch("/api/me", p.student, mapOf("displayName" to "Ayşe Yılmaz", "phone" to "+90 532 123 45 67", "gender" to "female", "healthDataConsent" to true))
        addPackage(p, 8)
        val sessionId = scheduled(p, nextMondayAt(10))[0]["id"].asText()
        assertEquals(201, t.post("/api/relationships/${p.relId}/measurements", p.trainer, mapOf("weightKg" to 60)).status)
        val oldId = t.get("/api/me", p.student).body["id"].asText()

        assertEquals(204, t.delete("/api/me", p.student).status)

        // Hoca: bağlantı biter, ad "(hesap silindi)" ekiyle kalır, iletişim bilgisi görünmez; gelecek ders iptal, hak iade.
        val rel = t.get("/api/relationships", p.trainer).body.single { it["id"].asText() == p.relId }
        assertEquals("ended", rel["status"].asText())
        assertEquals("Ayşe Yılmaz (hesap silindi)", rel["student"]["displayName"].asText())
        assertTrue(rel["student"]["email"] == null || rel["student"]["email"].isNull)
        assertEquals("cancelled", session(sessionId, p.trainer)["status"].asText())
        assertEquals(8, credits(p)["remaining"].asInt())
        val row = t.database.dsl.selectFrom(app.pt.db.generated.Tables.USERS)
            .where(app.pt.db.generated.Tables.USERS.ID.eq(UUID.fromString(oldId))).fetchSingle()
        assertEquals(null, row.email)
        assertEquals(null, row.phone)
        assertEquals(null, row.gender)
        assertTrue(row.deletedAt != null)
        assertEquals(
            0,
            t.database.dsl.fetchCount(
                app.pt.db.generated.Tables.BODY_MEASUREMENTS,
                app.pt.db.generated.Tables.BODY_MEASUREMENTS.USER_ID.eq(UUID.fromString(oldId)),
            ),
        )

        // Aynı e-postayla giren kişi boş, yeni bir hesapla başlar.
        val fresh = t.get("/api/me", p.student).body
        assertTrue(fresh["id"].asText() != oldId)
        assertEquals(0, t.get("/api/relationships", p.student).body.size())
    }
}
