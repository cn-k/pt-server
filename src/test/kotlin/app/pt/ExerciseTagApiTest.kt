package app.pt

import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExerciseTagApiTest {
    private lateinit var t: TestApp
    private val hoca = "etiket-hoca@ornek.com"
    private val diger = "etiket-diger@ornek.com"

    @BeforeAll
    fun setUp() {
        t = TestApp()
        t.readyToInvite(hoca)
        t.readyToInvite(diger)
    }

    @AfterAll
    fun tearDown() = t.close()

    private fun tags(who: String) = t.get("/api/tags", who).body.associate { it["name"].asText() to it["id"].asText() }

    private fun exercise(who: String, name: String) = t.get("/api/exercises", who).body.first { it["name"].asText() == name }

    private fun names(who: String, e: JsonNode): Set<String> {
        val byId = tags(who).entries.associate { it.value to it.key }
        return e["tagIds"].map { byId.getValue(it.asText()) }.toSet()
    }

    @Test
    fun `hazir egzersizler hazir etiketlerle gelir`() {
        // Diğer testlerin taktığı etiketlerden etkilenmemek için ayrı kullanıcı.
        val yeni = "etiket-yeni@ornek.com"
        assertEquals(setOf("Pull", "Sırt", "Posterior"), names(yeni, exercise(yeni, "Barfiks")))
        assertEquals(100, t.get("/api/exercises", yeni).body.size())
        assertTrue(t.get("/api/exercises", yeni).body.all { it["tagIds"].size() > 0 })
    }

    @Test
    fun `hocanin etiketi ve hazir egzersize taktigi etiket sadece ona gorunur`() {
        val created = t.post("/api/tags", hoca, mapOf("name" to "Isınma"))
        assertEquals(201, created.status, created.body.toString())
        assertTrue(created.body["custom"].asBoolean())
        val mine = created.body["id"].asText()
        for (name in listOf(" ısınma ", "pull", "SIRT")) {
            assertEquals(409, t.post("/api/tags", hoca, mapOf("name" to name)).status, name)
        }
        assertEquals(201, t.post("/api/tags", diger, mapOf("name" to "Isınma")).status)

        val barfiks = exercise(hoca, "Barfiks")["id"].asText()
        val core = tags(hoca).getValue("Core")
        // Hazır etiketler gönderilmese de kalır.
        val saved = t.put("/api/exercises/$barfiks/tags", hoca, mapOf("tagIds" to listOf(mine, core)))
        assertEquals(200, saved.status, saved.body.toString())
        assertEquals(setOf("Pull", "Sırt", "Posterior", "Isınma", "Core"), names(hoca, exercise(hoca, "Barfiks")))
        assertEquals(3, exercise(hoca, "Barfiks")["fixedTagIds"].size())
        assertEquals(setOf("Pull", "Sırt", "Posterior"), names(diger, exercise(diger, "Barfiks")))

        // Başkasının etiketi takılamaz ve silinemez; hazır etiket silinemez.
        assertEquals(400, t.put("/api/exercises/$barfiks/tags", diger, mapOf("tagIds" to listOf(mine))).status)
        assertEquals(404, t.delete("/api/tags/$mine", diger).status)
        assertEquals(404, t.delete("/api/tags/$core", hoca).status)
        assertEquals(204, t.delete("/api/tags/$mine", hoca).status)
        assertEquals(setOf("Pull", "Sırt", "Posterior", "Core"), names(hoca, exercise(hoca, "Barfiks")))
    }

    @Test
    fun `yeni egzersiz etiketleriyle eklenir`() {
        val pull = tags(hoca).getValue("Pull")
        val made = t.post("/api/exercises", hoca, mapOf("name" to "Halka Barfiks", "measureType" to "reps", "tagIds" to listOf(pull)))
        assertEquals(201, made.status, made.body.toString())
        assertEquals(setOf("Pull"), names(hoca, made.body))
        assertEquals(setOf("Pull"), names(hoca, exercise(hoca, "Halka Barfiks")))
    }
}
