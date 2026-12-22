package app.pt

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.time.LocalDate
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
        val code = t.createInvite(trainer).body["code"].asText()
        val rel = t.post("/api/invites/accept", student, mapOf("code" to code))
        assertEquals(200, rel.status)
        t.patch("/api/me", student, mapOf("healthDataConsent" to true))
        return Triple(trainer, student, rel.body["id"].asText())
    }

    @Test
    fun `olcumu sadece hoca girer, ikisi de gorur`() {
        val (trainer, student, relId) = pair()
        fun canAdd(who: String) = t.get("/api/relationships", who).body.first { it["id"].asText() == relId }["canAddMeasurement"].asBoolean()
        assertTrue(canAdd(trainer))
        assertFalse(canAdd(student))
        val byTrainer = t.post("/api/relationships/$relId/measurements", trainer, mapOf("weightKg" to 80.5, "waistCm" to 90))
        assertEquals(201, byTrainer.status)
        assertTrue(byTrainer.body["recordedByMe"].asBoolean())
        assertEquals(403, t.post("/api/relationships/$relId/measurements", student, mapOf("weightKg" to 79.2)).status)
        assertEquals(201, t.post("/api/relationships/$relId/measurements", trainer, mapOf("weightKg" to 79.2)).status)

        val seenByStudent = t.get("/api/relationships/$relId/measurements", student)
        assertEquals(200, seenByStudent.status)
        assertEquals(2, seenByStudent.body.size())
        val seenByTrainer = t.get("/api/relationships/$relId/measurements", trainer)
        assertEquals(2, seenByTrainer.body.size())
        val trainerEntry = seenByTrainer.body.first { it["waistCm"].isNumber }
        assertEquals(0, BigDecimal("80.5").compareTo(trainerEntry["weightKg"].decimalValue()))
    }

    @Test
    fun `dort bolge deri kivrimindan yag orani hesaplanir`() {
        val (trainer, student, relId) = pair()
        val url = "/api/relationships/$relId/measurements"
        val folds = mapOf("bicepsMm" to 8, "tricepsMm" to 12, "subscapularMm" to 14, "suprailiacMm" to 16)
        // Cinsiyet ve doğum tarihi yoksa hesaplanamaz; ölçüm yine kaydedilir.
        val unknown = t.post(url, trainer, folds).body
        assertTrue(unknown["bodyFatPct"].isNull)
        assertTrue(unknown["bodyFatSource"].isNull)

        t.patch("/api/me", student, mapOf("gender" to "male", "birthDate" to LocalDate.now().minusYears(25).toString()))
        // Toplam 50 mm, erkek 20-29: D = 1.1631 - 0.0632 * log10(50) = 1.05573; Siri: 495/D - 450 = 18.9
        val computed = t.post(url, trainer, folds)
        assertEquals(0, BigDecimal("18.9").compareTo(computed.body["bodyFatPct"].decimalValue()), computed.body.toString())
        assertEquals("skinfold", computed.body["bodyFatSource"].asText())
        // Elle girilen oran korunur ve kaynağı "cihaz" olarak işaretlenir.
        val manual = t.post(url, trainer, folds + ("bodyFatPct" to 20))
        assertEquals(20, manual.body["bodyFatPct"].asInt())
        assertEquals("device", manual.body["bodyFatSource"].asText())
        // Yağ oranı olmayan ölçümde kaynak da yoktur.
        assertTrue(t.post(url, trainer, mapOf("weightKg" to 80)).body["bodyFatSource"].isNull)
        assertEquals(201, t.post(url, trainer, mapOf("heightCm" to 180, "neckCm" to 38, "calfCm" to 37)).status)
        assertEquals(0, BigDecimal("41.5").compareTo(t.post(url, trainer, mapOf("musclePct" to 41.5)).body["musclePct"].decimalValue()))
        assertEquals(400, t.post(url, trainer, mapOf("musclePct" to 95)).status)
    }

    @Test
    fun `olcum degerlendirmesini ogrenci gormesi hocanin anahtarina baglidir`() {
        val (trainer, student, relId) = pair()
        val url = "/api/relationships/$relId/measurement-evaluation"
        fun shared(who: String) = t.get("/api/relationships", who).body.first { it["id"].asText() == relId }["measurementEvalShared"].asBoolean()

        // Varsayılan kapalı: öğrenci ham değerleri görür, renkli değerlendirmeyi görmez.
        assertEquals(false, shared(trainer))
        assertEquals(false, shared(student))
        assertEquals(403, t.put(url, student, mapOf("shared" to true)).status)
        assertEquals(400, t.put(url, trainer, emptyMap<String, Any>()).status)
        val on = t.put(url, trainer, mapOf("shared" to true))
        assertEquals(200, on.status, on.body.toString())
        assertEquals(true, on.body["measurementEvalShared"].asBoolean())
        assertEquals(true, shared(student))
        assertEquals(false, t.put(url, trainer, mapOf("shared" to false)).body["measurementEvalShared"].asBoolean())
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
        t.post("/api/relationships/$relId/measurements", trainer, mapOf("weightKg" to 70))
        assertEquals(200, t.post("/api/relationships/$relId/end", trainer).status)
        assertEquals(409, t.get("/api/relationships/$relId/measurements", trainer).status)
        assertEquals(1, t.get("/api/relationships/$relId/measurements", student).body.size())
    }

    @Test
    fun `olcumu sadece giren ya da ogrencinin kendisi siler`() {
        val (trainer, student, relId) = pair()
        val other = pair()
        val id = t.post("/api/relationships/$relId/measurements", trainer, mapOf("weightKg" to 70)).body["id"].asText()
        assertEquals(404, t.delete("/api/measurements/$id", other.first).status)
        assertFalse(t.get("/api/relationships/$relId/measurements", student).body[0]["recordedByMe"].asBoolean())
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
