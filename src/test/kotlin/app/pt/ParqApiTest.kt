package app.pt

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ParqApiTest {
    private lateinit var t: TestApp
    private var counter = 0

    @BeforeAll
    fun setUp() {
        t = TestApp()
    }

    @AfterAll
    fun tearDown() = t.close()

    private fun pair(consent: Boolean = true): Triple<String, String, String> {
        counter++
        val trainer = "parq-hoca$counter@ornek.com"
        val student = "parq-ogrenci$counter@ornek.com"
        val code = t.createInvite(trainer).body["code"].asText()
        val rel = t.post("/api/invites/accept", student, mapOf("code" to code))
        assertEquals(200, rel.status)
        if (consent) t.patch("/api/me", student, mapOf("healthDataConsent" to true))
        return Triple(trainer, student, rel.body["id"].asText())
    }

    private val allNo = (1..7).associate { "g$it" to false }
    private val groups = (1..10).associate { "f$it" to false }

    private fun body(answers: Map<String, Boolean>, details: Map<String, String> = emptyMap()) =
        mapOf("answers" to answers, "details" to details, "declared" to true)

    @Test
    fun `ogrenci doldurur, hoca gorur, 12 ay sonra suresi dolar`() {
        t.clock.now = Instant.now()
        val (trainer, student, relId) = pair()
        val url = "/api/relationships/$relId/parq"
        assertTrue(t.get(url, trainer).body["latest"].isNull)
        assertEquals(403, t.post(url, trainer, body(allNo)).status)

        val saved = t.post(url, student, body(allNo))
        assertEquals(201, saved.status, saved.body.toString())
        assertTrue(saved.body["cleared"].asBoolean())
        assertFalse(t.get(url, trainer).body["latest"]["expired"].asBoolean())

        t.clock.now = Instant.now().plusSeconds(367L * 24 * 3600)
        assertTrue(t.get(url, trainer).body["latest"]["expired"].asBoolean())
        t.clock.now = Instant.now()
    }

    @Test
    fun `evet yaniti takip sorularini zorunlu kilar ve sonucu belirler`() {
        val (_, student, relId) = pair()
        val url = "/api/relationships/$relId/parq"
        assertEquals(400, t.post(url, student, body(allNo - "g7")).status)
        assertEquals(400, t.post(url, student, mapOf("answers" to allNo)).status)

        val yes = allNo + ("g1" to true)
        assertEquals(400, t.post(url, student, body(yes)).status)
        assertTrue(t.post(url, student, body(yes + groups)).body["cleared"].asBoolean())

        val hypertension = yes + groups + mapOf("f4" to true)
        assertEquals(400, t.post(url, student, body(hypertension)).status)
        // Test saati sabit: "en son yanıt" sırası için ilerletilir.
        t.clock.now = t.clock.now.plusSeconds(60)
        val flagged = t.post(url, student, body(hypertension + mapOf("4a" to false, "4b" to true), mapOf("medical" to "Tansiyon")))
        assertEquals(201, flagged.status, flagged.body.toString())
        assertFalse(flagged.body["cleared"].asBoolean())
        assertEquals("Tansiyon", t.get(url, student).body["latest"]["details"]["medical"].asText())
    }

    @Test
    fun `riza olmadan doldurulamaz, riza geri alinınca silinir`() {
        val (_, student, relId) = pair(consent = false)
        val url = "/api/relationships/$relId/parq"
        assertEquals(409, t.post(url, student, body(allNo)).status)
        t.patch("/api/me", student, mapOf("healthDataConsent" to true))
        assertEquals(201, t.post(url, student, body(allNo)).status)
        t.patch("/api/me", student, mapOf("healthDataConsent" to false))
        assertTrue(t.get(url, student).body["latest"].isNull)
    }

    @Test
    fun `18 yasindan kucuk icin veli adi gerekir`() {
        val (_, student, relId) = pair()
        t.patch("/api/me", student, mapOf("birthDate" to "2012-01-01"))
        val url = "/api/relationships/$relId/parq"
        assertEquals(400, t.post(url, student, body(allNo)).status)
        assertEquals(201, t.post(url, student, body(allNo, mapOf("guardian" to "Ayşe Yılmaz"))).status)
    }
}
