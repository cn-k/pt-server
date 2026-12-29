package app.pt

import app.pt.db.generated.Tables.TRAINER_NOTES
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/** Hocanın öğrencisi için tuttuğu not: yalnızca kendisi görür. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TrainerNoteApiTest {
    private lateinit var t: TestApp
    private var counter = 0

    @BeforeAll
    fun setUp() {
        t = TestApp()
    }

    @AfterAll
    fun tearDown() = t.close()

    private fun person(role: String) = "not-$role${++counter}@ornek.com"

    private fun connect(trainer: String, student: String): String {
        val r = t.post("/api/invites/accept", student, mapOf("code" to t.createInvite(trainer).body["code"].asText()))
        assertEquals(200, r.status, r.body.toString())
        return r.body["id"].asText()
    }

    private fun save(rel: String, who: String, body: String?) = t.put("/api/relationships/$rel/note", who, mapOf("body" to body))
    private fun note(rel: String, who: String) = t.get("/api/relationships/$rel/note", who)
    private fun count() = t.database.dsl.fetchCount(TRAINER_NOTES)

    @Test
    fun `hoca notu yazar, degistirir ve siler`() {
        val (trainer, student) = person("hoca") to person("ogrenci")
        val rel = connect(trainer, student)
        assertEquals("", note(rel, trainer).body["body"].asText())
        assertTrue(note(rel, trainer).body["updatedAt"].isNull)
        assertEquals(200, save(rel, trainer, "  Sol dizi hassas\n").status)
        assertEquals("Sol dizi hassas", note(rel, trainer).body["body"].asText())
        assertFalse(note(rel, trainer).body["updatedAt"].isNull)
        assertEquals("Sabahları seviyor", save(rel, trainer, "Sabahları seviyor").body["body"].asText())
        assertEquals(200, save(rel, trainer, "x".repeat(2000)).status)
        assertEquals(400, save(rel, trainer, "x".repeat(2001)).status)
        assertEquals(400, save(rel, trainer, null).status)
        assertEquals(200, save(rel, trainer, "  ").status)
        assertEquals("", note(rel, trainer).body["body"].asText())
    }

    @Test
    fun `notu ogrenci ve baska hoca goremez, hicbir listede gecmez`() {
        val (trainer, student) = person("hoca") to person("ogrenci")
        val rel = connect(trainer, student)
        val other = person("hoca")
        connect(other, student)
        assertEquals(200, save(rel, trainer, "GIZLI-NOT").status)
        assertEquals(403, note(rel, student).status)
        assertEquals(403, save(rel, student, "x").status)
        assertEquals(404, note(rel, other).status)
        assertEquals(404, save(rel, other, "x").status)
        for (path in listOf("/api/relationships", "/api/relationships/$rel/profile", "/api/relationships/$rel/visits", "/api/me")) {
            val r = t.get(path, student)
            assertEquals(200, r.status, path)
            assertFalse("GIZLI-NOT" in r.body.toString(), path)
        }
    }

    @Test
    fun `not calisma bitince kalir, hesap silinince silinir`() {
        val (trainer, student) = person("hoca") to person("ogrenci")
        val rel = connect(trainer, student)
        assertEquals(200, save(rel, trainer, "Kalmalı").status)
        assertTrue(t.post("/api/relationships/$rel/end", trainer).status in 200..204)
        assertEquals("Kalmalı", note(rel, trainer).body["body"].asText())
        val before = count()
        assertEquals(204, t.delete("/api/me", student).status)
        assertEquals(before - 1, count())
        assertEquals("", note(rel, trainer).body["body"].asText())
        assertEquals(409, save(rel, trainer, "Geri gelmemeli").status)

        val rel2 = connect(trainer, person("ogrenci"))
        assertEquals(200, save(rel2, trainer, "Hocayla gider").status)
        assertEquals(204, t.delete("/api/me", trainer).status)
        assertEquals(before - 1, count())
    }
}
