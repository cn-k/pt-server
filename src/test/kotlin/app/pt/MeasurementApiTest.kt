package app.pt

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MeasurementApiTest {
    private lateinit var t: TestApp
    private var counter = 0

    @BeforeAll
    fun setUp() {
        t = TestApp()
    }

    @AfterAll
    fun tearDown() = t.close()

    private fun pair(): Triple<String, String, String> {
        counter++
        val trainer = "olcum-hoca$counter@ornek.com"
        val student = "olcum-ogrenci$counter@ornek.com"
        val code = t.post("/api/invites", trainer).body["code"].asText()
        val rel = t.post("/api/invites/accept", student, mapOf("code" to code))
        assertEquals(200, rel.status)
        t.patch("/api/me", student, mapOf("healthDataConsent" to true))
        return Triple(trainer, student, rel.body["id"].asText())
    }

    @Test
    fun `hoca ve ogrenci olcum girer, ikisi de gorur`() {
        val (trainer, student, relId) = pair()
        val byTrainer = t.post("/api/relationships/$relId/measurements", trainer, mapOf("weightKg" to 80.5, "waistCm" to 90))
        assertEquals(201, byTrainer.status)
        assertTrue(byTrainer.body["recordedByMe"].asBoolean())
        val byStudent = t.post("/api/relationships/$relId/measurements", student, mapOf("weightKg" to 79.2))
        assertEquals(201, byStudent.status)

        val seenByStudent = t.get("/api/relationships/$relId/measurements", student)
        assertEquals(200, seenByStudent.status)
        assertEquals(2, seenByStudent.body.size())
        val seenByTrainer = t.get("/api/relationships/$relId/measurements", trainer)
        assertEquals(2, seenByTrainer.body.size())
        val trainerEntry = seenByTrainer.body.first { it["waistCm"].isNumber }
        assertEquals(0, BigDecimal("80.5").compareTo(trainerEntry["weightKg"].decimalValue()))
    }

    @Test
    fun `bos, gecersiz ve gelecek tarihli olcum reddedilir`() {
        val (trainer, _, relId) = pair()
        assertEquals(400, t.post("/api/relationships/$relId/measurements", trainer, emptyMap<String, Any>()).status)
        assertEquals(400, t.post("/api/relationships/$relId/measurements", trainer, mapOf("weightKg" to -3)).status)
        assertEquals(400, t.post("/api/relationships/$relId/measurements", trainer, mapOf("bodyFatPct" to 95)).status)
        assertEquals(
            400,
            t.post("/api/relationships/$relId/measurements", trainer, mapOf("weightKg" to 70, "measuredOn" to "2999-01-01")).status,
        )
    }

    @Test
    fun `baglanti bitince hoca goremez, ogrenci gorur`() {
        val (trainer, student, relId) = pair()
        t.post("/api/relationships/$relId/measurements", student, mapOf("weightKg" to 70))
        assertEquals(200, t.post("/api/relationships/$relId/end", trainer).status)
        assertEquals(409, t.get("/api/relationships/$relId/measurements", trainer).status)
        assertEquals(1, t.get("/api/relationships/$relId/measurements", student).body.size())
    }

    @Test
    fun `olcumu sadece giren ya da ogrencinin kendisi siler`() {
        val (trainer, student, relId) = pair()
        val other = pair()
        val id = t.post("/api/relationships/$relId/measurements", student, mapOf("weightKg" to 70)).body["id"].asText()
        assertEquals(404, t.delete("/api/measurements/$id", other.first).status)
        assertFalse(t.get("/api/relationships/$relId/measurements", trainer).body[0]["recordedByMe"].asBoolean())
        assertEquals(404, t.delete("/api/measurements/$id", trainer).status)
        assertEquals(204, t.delete("/api/measurements/$id", student).status)
        assertEquals(0, t.get("/api/relationships/$relId/measurements", student).body.size())
    }

    @Test
    fun `olcum acik riza olmadan kaydedilemez, riza geri alininca olcumler silinir`() {
        val (trainer, student, relId) = pair()
        t.patch("/api/me", student, mapOf("healthDataConsent" to false))
        assertEquals(false, t.get("/api/me", student).body["healthDataConsent"].asBoolean())
        val byTrainer = t.post("/api/relationships/$relId/measurements", trainer, mapOf("weightKg" to 70))
        assertEquals("health_consent_required", byTrainer.body["error"]["code"].asText())
        assertEquals(409, t.post("/api/relationships/$relId/measurements", student, mapOf("weightKg" to 70)).status)

        assertEquals(true, t.patch("/api/me", student, mapOf("healthDataConsent" to true)).body["healthDataConsent"].asBoolean())
        assertEquals(201, t.post("/api/relationships/$relId/measurements", trainer, mapOf("weightKg" to 70)).status)
        assertEquals(1, t.get("/api/relationships/$relId/measurements", student).body.size())

        t.patch("/api/me", student, mapOf("healthDataConsent" to false))
        assertEquals(0, t.get("/api/relationships/$relId/measurements", student).body.size())
    }

    @Test
    fun `gizlilik onayi surumuyle kaydedilir, geri bildirim gonderilir`() {
        val (_, student, _) = pair()
        assertEquals(true, t.get("/api/me", student).body["privacyAcceptedVersion"].isNull)
        assertEquals(400, t.post("/api/me/privacy-consent", student, mapOf("version" to "")).status)
        val accepted = t.post("/api/me/privacy-consent", student, mapOf("version" to "2026-12-16"))
        assertEquals("2026-12-16", accepted.body["privacyAcceptedVersion"].asText())

        assertEquals(400, t.post("/api/feedback", student, mapOf("message" to "  ")).status)
        assertEquals(400, t.post("/api/feedback", student, mapOf("message" to "x".repeat(2001))).status)
        assertEquals(201, t.post("/api/feedback", student, mapOf("message" to "Takvim çok güzel", "appVersion" to "1.0.0", "platform" to "android")).status)
        assertEquals(401, t.post("/api/feedback", null, mapOf("message" to "anonim")).status)
    }
}
