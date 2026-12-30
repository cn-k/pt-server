package app.pt

import java.util.UUID
import app.pt.db.generated.Tables.PROGRAMS
import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import kotlin.test.assertEquals

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProgramHistoryApiTest {
    private lateinit var t: TestApp

    @BeforeAll
    fun start() {
        t = TestApp()
    }

    @AfterAll
    fun stop() = t.close()

    private val trainer = "gecmis-hoca@ornek.com"
    private val student = "gecmis-ogrenci@ornek.com"

    private fun program(name: String): String =
        t.post("/api/programs", trainer, mapOf("name" to name, "days" to listOf(mapOf("name" to "$name günü")))).body["id"].asText()

    private fun names(list: JsonNode) = list.map { it["name"].asText() }

    @Test
    fun `eski programlar o gunku haliyle kalir ve paylasim kurali gecerlidir`() {
        val code = t.createInvite(trainer).body["code"].asText()
        val relId = t.post("/api/invites/accept", student, mapOf("code" to code)).body["id"].asText()
        val history = "/api/relationships/$relId/programs"
        fun assign(id: String?) = assertEquals(200, t.put("/api/relationships/$relId/program", trainer, mapOf("programId" to id)).status)

        val first = program("Bir")
        val second = program("İki")
        assign(first)
        assign(first)
        assign(second)
        // Eski program sonradan değişse de geçmiş değişmez.
        t.put("/api/programs/$first", trainer, mapOf("name" to "Değişti", "days" to listOf(mapOf("name" to "x"))))

        val list = t.get(history, student).body
        assertEquals(listOf("İki", "Bir"), names(list))
        assertEquals(true, list[0]["endedAt"].isNull)
        assertEquals(false, list[1]["endedAt"].isNull)
        val old = "$history/${list[1]["id"].asText()}"
        assertEquals(403, t.get(old, student).status)
        assertEquals("Bir", t.get(old, trainer).body["name"].asText())
        t.put("/api/relationships/$relId/program-sharing", trainer, mapOf("shared" to true))
        assertEquals("Bir günü", t.get(old, student).body["days"][0]["name"].asText())
        assertEquals(404, t.get(old, "baska@ornek.com").status)

        // Silinen program geçmişte kalır, güncel program boşalır.
        assertEquals(204, t.delete("/api/programs/$second", trainer).status)
        assertEquals(listOf(false, false), t.get(history, trainer).body.map { it["endedAt"].isNull })
        assertEquals(true, t.get("/api/relationships", trainer).body.first { it["id"].asText() == relId }["assignedProgram"].isNull)

        val third = program("Üç")
        assign(third)
        t.post("/api/relationships/$relId/end", trainer)
        assertEquals(3, t.get(history, trainer).body.count { !it["endedAt"].isNull })
        assertEquals(0, t.get(history, student).body.size())
    }

    @Test
    fun `gelisimde guncel ve gecmis programlarin egzersizleri gelir, ogrenci paylasilmayani gormez`() {
        val trainer = "ph-gelisim-hoca@ornek.com"
        val student = "ph-gelisim-ogrenci@ornek.com"
        val rel = t.post("/api/invites/accept", student, mapOf("code" to t.createInvite(trainer).body["code"].asText())).body["id"].asText()
        val ids = t.get("/api/exercises", trainer).body.associate { it["name"].asText() to it["id"].asText() }
        fun assign(name: String, vararg exercises: Map<String, Any?>) {
            val id = t.post("/api/programs", trainer, mapOf("name" to name, "days" to listOf(mapOf("name" to "A", "exercises" to exercises.toList())))).body["id"].asText()
            assertEquals(200, t.put("/api/relationships/$rel/program", trainer, mapOf("programId" to id)).status)
        }
        val squat = mapOf("exerciseId" to ids["Squat"], "sets" to 1, "targetReps" to 5)
        val plank = mapOf("exerciseId" to ids["Plank"], "sets" to 1, "targetSeconds" to 30)
        assign("Eski", plank, squat)
        assign("Yeni", squat, mapOf("exerciseId" to ids["Squat"], "sets" to 1, "targetSeconds" to 30, "measureType" to "time"))

        fun list(email: String) = t.get("/api/relationships/$rel/progress/history?weeks=all", email).body["programExercises"]
            .map { it["name"].asText() to it["current"].asBoolean() }
        val all = listOf("Squat" to true, "Squat (süre)" to true, "Plank" to false)
        assertEquals(all, list(trainer))
        assertEquals(emptyList(), list(student))
        t.put("/api/relationships/$rel/program-sharing", trainer, mapOf("shared" to true))
        assertEquals(all, list(student))
    }

    @Test
    fun `hesap silinince hic atanmamis programlar silinir, atanmis olan kalir`() {
        val trainer = "ph-silinen-hoca@ornek.com"
        val student = "ph-silinen-ogrenci@ornek.com"
        val rel = t.post("/api/invites/accept", student, mapOf("code" to t.createInvite(trainer).body["code"].asText())).body["id"].asText()
        val squat = t.get("/api/exercises", trainer).body.first { it["name"].asText() == "Squat" }["id"].asText()
        fun program(email: String, name: String): UUID {
            val days = listOf(mapOf("name" to "A", "exercises" to listOf(mapOf("exerciseId" to squat, "sets" to 1, "targetReps" to 5))))
            return UUID.fromString(t.post("/api/programs", email, mapOf("name" to name, "days" to days)).body["id"].asText())
        }
        fun exists(id: UUID) = t.database.dsl.fetchExists(PROGRAMS, PROGRAMS.ID.eq(id))

        val assigned = program(trainer, "Atanan")
        val draft = program(trainer, "Taslak")
        val own = program(student, "Kendi")
        assertEquals(200, t.put("/api/relationships/$rel/program", trainer, mapOf("programId" to assigned)).status)

        assertEquals(204, t.delete("/api/me", trainer).status)
        assertEquals(listOf(true, false, true), listOf(assigned, draft, own).map(::exists))
        assertEquals(204, t.delete("/api/me", student).status)
        assertEquals(false, exists(own))
    }
}
