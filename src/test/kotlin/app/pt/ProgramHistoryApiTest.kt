package app.pt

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
}
