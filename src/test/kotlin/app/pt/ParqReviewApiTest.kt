package app.pt

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ParqReviewApiTest {
    private lateinit var t: TestApp

    @BeforeAll
    fun start() {
        t = TestApp()
    }

    @AfterAll
    fun stop() = t.close()

    @Test
    fun `yeni form hoca gorene kadar isaretli kalir ve gecmis saklanir`() {
        val trainer = "onay-hoca@ornek.com"
        val student = "onay-ogrenci@ornek.com"
        val code = t.createInvite(trainer).body["code"].asText()
        val relId = t.post("/api/invites/accept", student, mapOf("code" to code)).body["id"].asText()
        val url = "/api/relationships/$relId/parq"
        fun consent(who: String) =
            t.get("/api/relationships", who).body.first { it["id"].asText() == relId }["studentHealthConsent"]
        // Rıza durumu sadece hocaya gelir.
        assertEquals(false, consent(trainer).asBoolean())
        t.patch("/api/me", student, mapOf("healthDataConsent" to true))
        assertEquals(true, consent(trainer).asBoolean())
        assertEquals(true, consent(student)?.isNull ?: true)
        fun submit(g1: Boolean) {
            t.clock.now = t.clock.now.plusSeconds(60)
            val answers = (1..7).associate { "g$it" to false }.toMutableMap<String, Boolean>()
            if (g1) {
                answers["g1"] = true
                (1..10).forEach { answers["f$it"] = false }
            }
            val res = t.post(url, student, mapOf("answers" to answers, "declared" to true))
            assertEquals(201, res.status, res.body.toString())
        }
        fun needed() = t.get("/api/relationships", trainer).body.first { it["id"].asText() == relId }["parqReviewNeeded"].asBoolean()

        fun missing(who: String) = t.get("/api/relationships", who).body.first { it["id"].asText() == relId }["parqMissing"].asBoolean()

        assertEquals(false, needed())
        // Form doldurulmadıysa sadece hocaya "form yok" işareti gelir.
        assertEquals(true, missing(trainer))
        assertEquals(false, missing(student))
        submit(false)
        assertEquals(false, missing(trainer))
        assertEquals(true, needed())
        val first = t.get(url, trainer).body["latest"]["id"].asText()
        assertEquals(403, t.post("$url/review", student, mapOf("responseId" to first)).status)
        assertEquals(false, t.post("$url/review", trainer, mapOf("responseId" to first)).body["reviewNeeded"].asBoolean())
        assertEquals(false, needed())

        submit(true)
        assertEquals(true, needed())
        assertEquals(409, t.post("$url/review", trainer, mapOf("responseId" to first)).status)
        val body = t.get(url, trainer).body
        assertEquals(2, body["history"].size())
        assertEquals(first, body["reviewedId"].asText())
        assertEquals(true, t.get(url, student).body["reviewedId"].isNull)
    }
}
