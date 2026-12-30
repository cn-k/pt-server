package app.pt

import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PersonalWorkoutApiTest {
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
        t.clock.now = Instant.parse("2027-01-06T09:00:00Z")
    }

    private fun student() = "pw-ogrenci${++counter}@ornek.com"
    private fun code(r: Response) = r.body["error"]["code"].asText()
    private fun exercise(email: String, name: String) = t.get("/api/exercises", email).body.first { it["name"].asText() == name }["id"].asText()
    private fun at(iso: String) = mapOf("startsAt" to iso)
    private fun run(email: String, seconds: Int = 1800) =
        mapOf("exercises" to listOf(mapOf("exerciseId" to exercise(email, "Koşu"), "sets" to 1, "targetSeconds" to seconds)))
    private val today = "2027-01-06T19:00:00+03:00"

    private fun list(email: String): JsonNode {
        fun q(s: String) = URLEncoder.encode(s, "UTF-8")
        return t.get("/api/personal-workouts?from=${q("2027-01-04T00:00:00+03:00")}&to=${q("2027-01-11T00:00:00+03:00")}", email).body
    }

    @Test
    fun `hocasi olmayan kisi kosu ekler, yaptim deyince hedef yazilir`() {
        val s = student()
        val created = t.post("/api/personal-workouts", s, at(today) + run(s))
        assertEquals(201, created.status, created.body.toString())
        assertEquals("Koşu", created.body["name"].asText())
        assertTrue(created.body["canLog"].asBoolean())
        val url = "/api/personal-workouts/${created.body["id"].asText()}"
        val done = t.post("$url/done", s, mapOf("done" to true)).body
        assertTrue(!done["doneAt"].isNull)
        assertEquals(listOf(1800), done["exercises"][0]["loggedSets"].map { it["seconds"].asInt() })
        // Geri alınca setler kalır; yeniden "Yaptım" girilen seti ezmez.
        val exerciseId = done["exercises"][0]["id"].asText()
        assertTrue(t.post("$url/done", s, mapOf("done" to false)).body["doneAt"].isNull)
        assertEquals("seconds_required", code(t.put("$url/exercises/$exerciseId/sets/1", s, mapOf("reps" to 5))))
        assertEquals(200, t.put("$url/exercises/$exerciseId/sets/1", s, mapOf("seconds" to 1500)).status)
        assertEquals(1500, t.post("$url/done", s, mapOf("done" to true)).body["exercises"][0]["loggedSets"][0]["seconds"].asInt())
        assertEquals(0, t.delete("$url/exercises/$exerciseId/sets/1", s).body["exercises"][0]["loggedSets"].size())

        assertEquals(1, list(s).size())
        val other = student()
        assertEquals(0, list(other).size())
        assertEquals(404, t.get(url, other).status)
        assertEquals(404, t.delete(url, other).status)
        assertEquals(204, t.delete(url, s).status)
        assertEquals(0, list(s).size())
    }

    @Test
    fun `gunu gelmeyen isaretlenmez, tasinir, sinirlar korunur`() {
        val s = student()
        val w = t.post("/api/personal-workouts", s, at("2027-01-08T07:15:00+03:00") + run(s)).body
        val url = "/api/personal-workouts/${w["id"].asText()}"
        val e = w["exercises"][0]["id"].asText()
        assertTrue(!w["canLog"].asBoolean())
        assertEquals("not_started", code(t.post("$url/done", s, mapOf("done" to true))))
        assertEquals("not_started", code(t.put("$url/exercises/$e/sets/1", s, mapOf("seconds" to 60))))
        val moved = t.put(url, s, at("2027-01-05T08:00:00+03:00"))
        assertEquals(200, moved.status, moved.body.toString())
        // Süre verilmezse 1 saat; taşırken verilmezse değişmez.
        assertEquals(60, moved.body["durationMinutes"].asInt())
        assertEquals("invalid_duration", code(t.put(url, s, at("2027-01-05T08:00:00+03:00") + mapOf("durationMinutes" to 0))))
        val longer = t.put(url, s, at("2027-01-05T08:00:00+03:00") + mapOf("durationMinutes" to 90)).body
        assertEquals(OffsetDateTime.parse("2027-01-05T09:30:00+03:00").toInstant(), OffsetDateTime.parse(longer["endsAt"].asText()).toInstant())
        assertEquals(90, t.put(url, s, at("2027-01-05T08:30:00+03:00")).body["durationMinutes"].asInt())
        assertEquals(45, t.post("/api/personal-workouts", s, at(today) + run(s) + mapOf("durationMinutes" to 45)).body["durationMinutes"].asInt())
        assertEquals(200, t.post("$url/done", s, mapOf("done" to true)).status)
        assertEquals("already_done", code(t.put(url, s, at("2027-01-09T08:00:00+03:00"))))

        assertEquals("invalid_time", code(t.post("/api/personal-workouts", s, run(s))))
        assertEquals("invalid_time", code(t.post("/api/personal-workouts", s, at("2026-10-01T08:00:00+03:00") + run(s))))
        assertEquals("invalid_body", code(t.post("/api/personal-workouts", s, at(today))))
        assertEquals("invalid_seconds", code(t.post("/api/personal-workouts", s, at(today) + run(s, 0))))
        assertEquals(400, t.get("/api/personal-workouts", s).status)
    }

    @Test
    fun `kendi programindan gun ekler, program degisse de antrenman degismez`() {
        val s = student()
        fun body(reps: Int) = mapOf(
            "name" to "Kendi programım",
            "days" to listOf(
                mapOf(
                    "name" to "Bacak",
                    "exercises" to listOf(
                        mapOf("exerciseId" to exercise(s, "Squat"), "sets" to 2, "targetReps" to reps, "targetWeightKg" to 30),
                        mapOf("exerciseId" to exercise(s, "Squat"), "sets" to 1, "targetSeconds" to 45, "measureType" to "time"),
                        mapOf("exerciseId" to exercise(s, "Lunge"), "sets" to 2),
                    ),
                ),
                mapOf("name" to "Boş", "exercises" to emptyList<Any>()),
            ),
        )
        val program = t.post("/api/programs", s, body(10))
        assertEquals(201, program.status, program.body.toString())
        val dayId = program.body["days"][0]["id"].asText()
        val w = t.post("/api/personal-workouts", s, at(today) + mapOf("programDayId" to dayId)).body
        assertEquals("Bacak", w["name"].asText())
        assertEquals(dayId, w["programDayId"].asText())
        assertEquals("empty_day", code(t.post("/api/personal-workouts", s, at(today) + mapOf("programDayId" to program.body["days"][1]["id"].asText()))))
        // Başkasının programından eklenemez.
        assertEquals(404, t.post("/api/personal-workouts", student(), at(today) + mapOf("programDayId" to dayId)).status)

        t.put("/api/programs/${program.body["id"].asText()}", s, body(20))
        val url = "/api/personal-workouts/${w["id"].asText()}"
        assertEquals(10, t.get(url, s).body["exercises"][0]["targetReps"].asInt())
        // Hedefi olmayan egzersize set yazılmaz.
        val done = t.post("$url/done", s, mapOf("done" to true)).body["exercises"]
        assertEquals(listOf(2, 1, 0), done.map { it["loggedSets"].size() })
        assertEquals("time", done[1]["exercise"]["measureType"].asText())
        assertEquals(45, done[1]["loggedSets"][0]["seconds"].asInt())
    }

    @Test
    fun `hoca yalnizca ogrenci gosterirse gorur, derslere ve gelisime karismaz`() {
        val s = student()
        val trainer = "pw-hoca$counter@ornek.com"
        val rel = t.post("/api/invites/accept", s, mapOf("code" to t.createInvite(trainer).body["code"].asText())).body["id"].asText()
        val w = t.post("/api/personal-workouts", s, at(today) + run(s)).body
        t.post("/api/personal-workouts/${w["id"].asText()}/done", s, mapOf("done" to true))
        val url = "/api/relationships/$rel/personal-workouts"
        val sharing = "/api/relationships/$rel/personal-sharing"

        val hidden = t.get(url, trainer).body
        assertEquals(false, hidden["shared"].asBoolean())
        assertEquals(0, hidden["workouts"].size())
        assertEquals(403, t.put(sharing, trainer, mapOf("shared" to true)).status)
        assertEquals(true, t.put(sharing, s, mapOf("shared" to true)).body["personalShared"].asBoolean())
        val seen = t.get(url, trainer).body["workouts"]
        assertEquals("Koşu", seen.single()["name"].asText())
        assertEquals(false, seen[0]["canLog"].asBoolean())
        assertEquals(404, t.get("/api/personal-workouts/${w["id"].asText()}", trainer).status)
        assertEquals(403, t.get(url, s).status)

        assertEquals(0, t.get("/api/relationships/$rel/progress", trainer).body["workoutsInWindow"].asInt())
        val me = t.get("/api/me", s).body
        assertEquals(false, me["isTrainer"].asBoolean())
        assertEquals(200, t.post("/api/relationships/$rel/end", s).status)
        assertEquals(403, t.get(url, trainer).status)
        assertEquals(1, list(s).size())
        assertTrue(t.delete("/api/me", s).status in 200..204)
    }
}
