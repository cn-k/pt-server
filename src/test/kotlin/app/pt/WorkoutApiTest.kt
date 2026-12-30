package app.pt

import app.pt.sessions.SessionRules
import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkoutApiTest {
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

    private data class Pair(val trainer: String, val student: String, val relId: String)

    private fun pair(): Pair {
        counter++
        val trainer = "w-hoca$counter@ornek.com"
        val student = "w-ogrenci$counter@ornek.com"
        val code = t.createInvite(trainer).body["code"].asText()
        val relId = t.post("/api/invites/accept", student, mapOf("code" to code)).body["id"].asText()
        return Pair(trainer, student, relId)
    }

    private fun exerciseId(email: String, name: String): String =
        t.get("/api/exercises", email).body.first { it["name"].asText() == name }["id"].asText()

    private fun pullDayProgram(trainer: String): JsonNode {
        val body = mapOf(
            "name" to "Hipertrofi 3 gün",
            "days" to listOf(
                mapOf(
                    "name" to "Pull Day",
                    "exercises" to listOf(
                        mapOf("exerciseId" to exerciseId(trainer, "Biceps Curl"), "sets" to 3, "targetReps" to 10, "targetWeightKg" to 10),
                        mapOf("exerciseId" to exerciseId(trainer, "Plank"), "sets" to 2, "targetSeconds" to 30),
                    ),
                ),
                mapOf("name" to "Push Day", "exercises" to emptyList<Any>()),
            ),
        )
        val res = t.post("/api/programs", trainer, body)
        assertEquals(201, res.status, res.body.toString())
        return res.body
    }

    /** Set girişi ders başlayınca açıldığı için saati dersin başlangıcından bir dakika sonrasına alır. */
    private fun begin(p: Pair, sessionId: String) {
        val startsAt = java.time.OffsetDateTime.parse(t.get("/api/sessions/$sessionId", p.trainer).body["startsAt"].asText()).toInstant()
        t.clock.now = startsAt.plus(Duration.ofMinutes(1))
    }

    /** Planlanmış (onaylanmış) bir ders oluşturur. weekOffset ile farklı haftalara konur. */
    private fun scheduledSession(p: Pair, weekOffset: Long = 0): String {
        val monday = LocalDate.now(SessionRules.ZONE).plusDays(2).with(TemporalAdjusters.next(DayOfWeek.MONDAY)).plusWeeks(weekOffset)
        val start = ZonedDateTime.of(monday, LocalTime.of(10, 0), SessionRules.ZONE)
        val id = t.post(
            "/api/sessions",
            p.trainer,
            mapOf("relationshipId" to p.relId, "startsAt" to start.toOffsetDateTime().toString(), "durationMinutes" to 60),
        ).body[0]["id"].asText()
        assertEquals(200, t.post("/api/sessions/$id/respond", p.student, mapOf("accept" to true)).status)
        return id
    }

    @Test
    fun `egzersiz kutuphanesi genel egzersizleri ve hocanin kendi egzersizlerini icerir`() {
        val p = pair()
        val general = t.get("/api/exercises", p.trainer).body
        assertTrue(general.size() >= 20)
        assertTrue(general.any { it["name"].asText() == "Plank" && it["measureType"].asText() == "time" })
        assertEquals("reps", general.single { it["name"].asText() == "Crunch" }["measureType"].asText())
        fun takesWeight(name: String) = general.single { it["name"].asText() == name }["takesWeight"].asBoolean()
        assertTrue(takesWeight("Barfiks") && takesWeight("Plank") && takesWeight("Squat"))
        assertTrue(!takesWeight("Koşu Bandı") && !takesWeight("Bodyweight Squat"))

        val created = t.post("/api/exercises", p.trainer, mapOf("name" to "Sandbag Carry", "measureType" to "weight_reps"))
        assertEquals(201, created.status)
        assertEquals(true, created.body["custom"].asBoolean())
        assertTrue(t.get("/api/exercises", p.trainer).body.any { it["name"].asText() == "Sandbag Carry" })
        // Başka hoca bu özel egzersizi görmez ve programına ekleyemez.
        val other = pair().trainer
        assertTrue(t.get("/api/exercises", other).body.none { it["name"].asText() == "Sandbag Carry" })

        // Aynı ad iki kez eklenemez: kendi egzersiziyle de genel kütüphaneyle de (büyük/küçük harf, boşluk ve i/ı farkı sayılmaz).
        for (name in listOf("  sandbag   CARRY ", "bench press", "DIPS", "ŞINAV")) {
            val again = t.post("/api/exercises", p.trainer, mapOf("name" to name, "measureType" to "reps"))
            assertEquals(409, again.status, "$name: ${again.body}")
        }
        // Başka hocanın egzersizi engel değildir.
        t.readyToInvite(other)
        assertEquals(201, t.post("/api/exercises", other, mapOf("name" to "Sandbag Carry", "measureType" to "reps")).status)
        val res = t.post(
            "/api/programs",
            other,
            mapOf("name" to "X", "days" to listOf(mapOf("name" to "A", "exercises" to listOf(mapOf("exerciseId" to created.body["id"].asText(), "sets" to 3))))),
        )
        assertEquals(400, res.status)
    }

    @Test
    fun `program olusturulur, guncellenir ve arsivlenir`() {
        val p = pair()
        val program = pullDayProgram(p.trainer)
        assertEquals(2, program["days"].size())
        val pull = program["days"][0]
        assertEquals("Pull Day", pull["name"].asText())
        assertEquals(10, pull["exercises"][0]["targetWeightKg"].asInt())
        assertEquals(30, pull["exercises"][1]["targetSeconds"].asInt())

        val list = t.get("/api/programs", p.trainer).body
        assertEquals(1, list.size())
        assertEquals(2, list[0]["days"][0]["exerciseCount"].asInt())

        val id = program["id"].asText()
        val updated = t.put(
            "/api/programs/$id",
            p.trainer,
            mapOf("name" to "Yeni ad", "days" to listOf(mapOf("name" to "Full Body", "exercises" to emptyList<Any>()))),
        )
        assertEquals(200, updated.status)
        assertEquals("Yeni ad", updated.body["name"].asText())
        assertEquals(listOf("Full Body"), updated.body["days"].map { it["name"].asText() })

        // Başka biri programı göremez.
        assertEquals(404, t.get("/api/programs/$id", p.student).status)

        assertEquals(204, t.delete("/api/programs/$id", p.trainer).status)
        assertEquals(0, t.get("/api/programs", p.trainer).body.size())
    }

    @Test
    fun `gecersiz program reddedilir`() {
        val p = pair()
        assertEquals("invalid_days", t.post("/api/programs", p.trainer, mapOf("name" to "Boş")).body["error"]["code"].asText())
        val badSets = t.post(
            "/api/programs",
            p.trainer,
            mapOf("name" to "X", "days" to listOf(mapOf("name" to "A", "exercises" to listOf(mapOf("exerciseId" to exerciseId(p.trainer, "Squat"), "sets" to 0))))),
        )
        assertEquals("invalid_sets", badSets.body["error"]["code"].asText())
    }

    @Test
    fun `hoca derse program gunu ekler, ogrenci setleri tek tek girer`() {
        val p = pair()
        val program = pullDayProgram(p.trainer)
        val dayId = program["days"][0]["id"].asText()
        val sessionId = scheduledSession(p)

        assertEquals(true, t.get("/api/sessions/$sessionId/workout", p.student).body["workout"].isNull)
        // Öğrenci antrenman ekleyemez.
        assertEquals(403, t.put("/api/sessions/$sessionId/workout", p.student, mapOf("programDayId" to dayId)).status)

        val attached = t.put("/api/sessions/$sessionId/workout", p.trainer, mapOf("programDayId" to dayId))
        assertEquals(200, attached.status, attached.body.toString())
        val workout = attached.body["workout"]
        assertEquals("Pull Day", workout["name"].asText())
        assertEquals(listOf("Biceps Curl", "Plank"), workout["exercises"].map { it["exercise"]["name"].asText() })

        // Takvimde antrenman adı görünür.
        assertEquals("Pull Day", t.get("/api/sessions/$sessionId", p.student).body["workoutName"].asText())

        val curl = workout["exercises"][0]["id"].asText()
        val plank = workout["exercises"][1]["id"].asText()
        val base = "/api/sessions/$sessionId/workout/exercises"

        begin(p, sessionId)
        assertEquals(200, t.put("$base/$curl/sets/1", p.student, mapOf("weightKg" to 10, "reps" to 10)).status)
        assertEquals(200, t.put("$base/$curl/sets/2", p.student, mapOf("weightKg" to 10, "reps" to 8)).status)
        // Aynı set tekrar girilirse üzerine yazılır.
        val overwritten = t.put("$base/$curl/sets/2", p.trainer, mapOf("weightKg" to 12.5, "reps" to 9))
        val curlSets = overwritten.body["workout"]["exercises"][0]["loggedSets"]
        assertEquals(2, curlSets.size())
        assertEquals(12.5, curlSets[1]["weightKg"].asDouble())
        assertEquals(9, curlSets[1]["reps"].asInt())

        // Süreli egzersiz saniye ister.
        assertEquals("seconds_required", t.put("$base/$plank/sets/1", p.student, mapOf("reps" to 10)).body["error"]["code"].asText())
        assertEquals(200, t.put("$base/$plank/sets/1", p.student, mapOf("seconds" to 30)).status)

        // Hedeften fazla set girilebilir (ör. 4. set).
        assertEquals(200, t.put("$base/$curl/sets/4", p.student, mapOf("weightKg" to 8, "reps" to 12)).status)
        // Set silinir.
        val afterDelete = t.delete("$base/$curl/sets/4", p.student)
        assertEquals(2, afterDelete.body["workout"]["exercises"][0]["loggedSets"].size())

        // Set girildikten sonra antrenman değiştirilemez.
        assertEquals(409, t.put("/api/sessions/$sessionId/workout", p.trainer, mapOf("programDayId" to dayId)).status)
        assertEquals(false, afterDelete.body["workout"]["canEditPlan"].asBoolean())
    }

    @Test
    fun `hoca ogrencinin set yetkisini secer, sure dolunca ogrenci degistiremez`() {
        val p = pair()
        val dayId = pullDayProgram(p.trainer)["days"][0]["id"].asText()
        val sessionId = scheduledSession(p)
        val curl = t.put("/api/sessions/$sessionId/workout", p.trainer, mapOf("programDayId" to dayId))
            .body["workout"]["exercises"][0]["id"].asText()
        val set = "/api/sessions/$sessionId/workout/exercises/$curl/sets/1"
        val values = mapOf("weightKg" to 10, "reps" to 10)
        fun rel(email: String) = t.get("/api/relationships", email).body.first { it["id"].asText() == p.relId }
        fun permission(value: String, email: String = p.trainer) =
            t.put("/api/relationships/${p.relId}/set-permission", email, mapOf("permission" to value)).status
        fun workout(email: String) = t.get("/api/sessions/$sessionId/workout", email).body["workout"]

        begin(p, sessionId)
        assertEquals("allow", rel(p.student)["setPermission"].asText())
        assertEquals(403, permission("allow", p.student))
        assertEquals(400, permission("x"))

        assertEquals(200, permission("deny"))
        assertEquals("denied", workout(p.student)["logLock"].asText())
        assertEquals(403, t.put(set, p.student, values).status)
        assertEquals(200, t.put(set, p.trainer, values).status)

        assertEquals(200, permission("notify"))
        assertEquals(200, t.put(set, p.student, values).status)
        assertEquals(true, workout(p.trainer)["studentChanged"].asBoolean())
        assertEquals(true, workout(p.trainer)["exercises"][0]["loggedSets"][0]["byStudent"].asBoolean())
        assertEquals(false, workout(p.student)["studentChanged"].asBoolean())
        assertEquals(listOf(sessionId), rel(p.trainer)["unseenWorkoutSessionIds"].map { it.asText() })
        assertEquals(0, rel(p.student)["unseenWorkoutSessionIds"].size())
        assertEquals(403, t.post("/api/sessions/$sessionId/workout/review", p.student).status)
        assertEquals(200, t.post("/api/sessions/$sessionId/workout/review", p.trainer).status)
        assertEquals(0, rel(p.trainer)["unseenWorkoutSessionIds"].size())

        // Ders gününden iki gün sonrası: öğrenci kilitli, hoca değiştirebilir.
        t.clock.now = Instant.now().plus(Duration.ofDays(40))
        assertEquals("expired", workout(p.student)["logLock"].asText())
        assertEquals("log_expired", t.put(set, p.student, values).body["error"]["code"].asText())
        assertEquals(409, t.delete(set, p.student).status)
        assertEquals(200, t.put(set, p.trainer, values).status)
        t.clock.now = Instant.now()
    }

    @Test
    fun `siradaki antrenman onerilir, gunler sirayla doner, yapilmayan ders sirayi ilerletmez`() {
        val p = pair()
        val program = pullDayProgram(p.trainer)
        val pull = program["days"][0]["id"].asText()
        val push = program["days"][1]["id"].asText()
        val sessions = (0L..3L).map { scheduledSession(p, weekOffset = it) }
        fun suggestion(sessionId: String, who: String = p.trainer) = t.get("/api/sessions/$sessionId/workout", who).body["suggestion"]
        fun attach(sessionId: String, dayId: String) =
            assertEquals(200, t.put("/api/sessions/$sessionId/workout", p.trainer, mapOf("programDayId" to dayId)).status)

        // Atanmış program yokken öneri yok.
        assertTrue(suggestion(sessions[0]).isNull)

        t.put("/api/relationships/${p.relId}/program", p.trainer, mapOf("programId" to program["id"].asText()))
        // İlk ders programın ilk günüyle başlar; öneri sadece hocaya görünür.
        assertEquals(pull, suggestion(sessions[0])["programDayId"].asText())
        assertEquals("Pull Day", suggestion(sessions[0])["name"].asText())
        assertEquals("Hipertrofi 3 gün", suggestion(sessions[0])["programName"].asText())
        assertTrue(suggestion(sessions[0], p.student).isNull)

        // Antrenman eklenmiş derste öneri olmaz; sonraki ders sıradaki günü alır.
        attach(sessions[0], pull)
        assertTrue(suggestion(sessions[0]).isNull)
        assertEquals(push, suggestion(sessions[1])["programDayId"].asText())
        // Araya antrenman eklenmeyen ders girse de sıra aynı kalır.
        assertEquals(push, suggestion(sessions[2])["programDayId"].asText())

        // Son günden sonra başa döner.
        attach(sessions[1], push)
        assertEquals(pull, suggestion(sessions[2])["programDayId"].asText())

        // Yapılmayan (iptal edilen) dersin antrenmanı sırayı ilerletmez: aynı gün sonraki derse kalır.
        assertEquals(200, t.post("/api/sessions/${sessions[1]}/cancel", p.trainer, mapOf("scope" to "this")).status)
        assertEquals(push, suggestion(sessions[2])["programDayId"].asText())

        // Kendinden sonraki derslerin antrenmanı öneriyi etkilemez.
        attach(sessions[3], pull)
        assertEquals(push, suggestion(sessions[2])["programDayId"].asText())
    }

    @Test
    fun `siradaki antrenmanda gelinen ders set girilmese de sayilir, gelmeyen sayilmaz`() {
        val p = pair()
        val program = pullDayProgram(p.trainer)
        val pull = program["days"][0]["id"].asText()
        val push = program["days"][1]["id"].asText()
        t.put("/api/relationships/${p.relId}/program", p.trainer, mapOf("programId" to program["id"].asText()))
        val sessions = (0L..2L).map { scheduledSession(p, weekOffset = it) }

        // İlk derste Pull eklenir ve seti girilir; ikinci derste Push eklenir ama hoca set girmez.
        val w = t.put("/api/sessions/${sessions[0]}/workout", p.trainer, mapOf("programDayId" to pull)).body["workout"]
        val curl = w["exercises"][0]["id"].asText()
        begin(p, sessions[0])
        assertEquals(200, t.put("/api/sessions/${sessions[0]}/workout/exercises/$curl/sets/1", p.student, mapOf("weightKg" to 10, "reps" to 10)).status)
        assertEquals(200, t.put("/api/sessions/${sessions[1]}/workout", p.trainer, mapOf("programDayId" to push)).status)

        val before = t.clock.now
        try {
            t.clock.now = Instant.now().plus(Duration.ofDays(40))
            t.sessions.completePastSessions()
            // Üçüncü ders: ikinci derse gelindi (set girilmese de) → Push yapıldı sayılır, sıra Pull'a döner.
            assertEquals(pull, t.get("/api/sessions/${sessions[2]}/workout", p.trainer).body["suggestion"]["programDayId"].asText())
            // İkinci derste öğrenci gelmedi olarak işaretlenirse o antrenman yapılmamıştır: sıra Pull'dan sonrası, yani Push.
            assertEquals(200, t.post("/api/sessions/${sessions[1]}/attendance", p.trainer, mapOf("attended" to false)).status)
            assertEquals(push, t.get("/api/sessions/${sessions[2]}/workout", p.trainer).body["suggestion"]["programDayId"].asText())
        } finally {
            t.clock.now = before
        }
    }

    @Test
    fun `program duzenlenince gunlerin kimligi korunur, siradaki antrenman bozulmaz, silinen gunun gecmisi kalir`() {
        val p = pair()
        val program = pullDayProgram(p.trainer)
        val programId = program["id"].asText()
        val pull = program["days"][0]["id"].asText()
        val push = program["days"][1]["id"].asText()
        t.put("/api/relationships/${p.relId}/program", p.trainer, mapOf("programId" to programId))
        val first = scheduledSession(p, weekOffset = 0)
        val second = scheduledSession(p, weekOffset = 1)
        assertEquals(200, t.put("/api/sessions/$first/workout", p.trainer, mapOf("programDayId" to pull)).status)
        fun suggestion() = t.get("/api/sessions/$second/workout", p.trainer).body["suggestion"]
        val curl = mapOf("exerciseId" to exerciseId(p.trainer, "Biceps Curl"), "sets" to 3, "targetReps" to 10)

        // Kimlik gönderen istemci: günler yerinde güncellenir, adlar değişir.
        val renamed = t.put(
            "/api/programs/$programId", p.trainer,
            mapOf(
                "name" to "Hipertrofi 3 gün",
                "days" to listOf(
                    mapOf("id" to pull, "name" to "Çekiş", "exercises" to listOf(curl)),
                    mapOf("id" to push, "name" to "İtiş", "exercises" to emptyList<Any>()),
                ),
            ),
        )
        assertEquals(200, renamed.status, renamed.body.toString())
        assertEquals(listOf(pull, push), renamed.body["days"].map { it["id"].asText() })
        assertEquals(push, suggestion()["programDayId"].asText())
        assertEquals("İtiş", suggestion()["name"].asText())

        // Kimlik göndermeyen (eski) istemci: günler sıraya göre eşleşir.
        val legacy = t.put(
            "/api/programs/$programId", p.trainer,
            mapOf("name" to "Hipertrofi 3 gün", "days" to listOf(mapOf("name" to "A", "exercises" to listOf(curl)), mapOf("name" to "B", "exercises" to emptyList<Any>()))),
        )
        assertEquals(listOf(pull, push), legacy.body["days"].map { it["id"].asText() })
        assertEquals(push, suggestion()["programDayId"].asText())

        // Gün silinince önceki antrenman kopyası olduğu gibi kalır.
        val shrunk = t.put("/api/programs/$programId", p.trainer, mapOf("name" to "Hipertrofi 3 gün", "days" to listOf(mapOf("id" to push, "name" to "Tek gün", "exercises" to listOf(curl)))))
        assertEquals(listOf(push), shrunk.body["days"].map { it["id"].asText() })
        val kept = t.get("/api/sessions/$first/workout", p.trainer).body["workout"]
        assertEquals("Pull Day", kept["name"].asText())
        assertEquals(listOf("Biceps Curl", "Plank"), kept["exercises"].map { it["exercise"]["name"].asText() })
    }

    @Test
    fun `set girisi dersin baslangicindan 15 dakika oncesine kadar kapalidir`() {
        val p = pair()
        val dayId = pullDayProgram(p.trainer)["days"][0]["id"].asText()
        val sessionId = scheduledSession(p)
        val workout = t.put("/api/sessions/$sessionId/workout", p.trainer, mapOf("programDayId" to dayId)).body["workout"]
        val exercise = workout["exercises"][0]["id"].asText()
        val path = "/api/sessions/$sessionId/workout/exercises/$exercise/sets/1"
        val set = mapOf("weightKg" to 10, "reps" to 10)
        val startsAt = java.time.OffsetDateTime.parse(t.get("/api/sessions/$sessionId", p.trainer).body["startsAt"].asText()).toInstant()

        // Henüz başlamamış derste ne hoca ne öğrenci set girebilir; antrenman kartı bunu logLock ile bildirir.
        assertEquals("not_started", t.put(path, p.trainer, set).body["error"]["code"].asText())
        assertEquals(409, t.put(path, p.student, set).status)
        assertEquals("not_started", t.get("/api/sessions/$sessionId/workout", p.student).body["workout"]["logLock"].asText())
        assertEquals(false, t.get("/api/sessions/$sessionId/workout", p.student).body["workout"]["canLog"].asBoolean())

        // 20 dakika kala hâlâ kapalı, 10 dakika kala açılır.
        t.clock.now = startsAt.minus(Duration.ofMinutes(20))
        assertEquals(409, t.put(path, p.student, set).status)
        t.clock.now = startsAt.minus(Duration.ofMinutes(10))
        assertEquals(200, t.put(path, p.student, set).status)
        assertTrue(t.get("/api/sessions/$sessionId/workout", p.student).body["workout"]["logLock"].isNull)
        // Silme de aynı kurala bağlıdır.
        assertEquals(200, t.delete(path, p.trainer).status)
    }

    @Test
    fun `program degisince gelecek derslerin antrenmani programdan guncellenir`() {
        val p = pair()
        val program = pullDayProgram(p.trainer)
        val programId = program["id"].asText()
        val pull = program["days"][0]["id"].asText()
        val push = program["days"][1]["id"].asText()
        val sessions = (0L..3L).map { scheduledSession(p, weekOffset = it) }
        fun attach(i: Int, dayId: String) = assertEquals(200, t.put("/api/sessions/${sessions[i]}/workout", p.trainer, mapOf("programDayId" to dayId)).status)
        fun workout(i: Int) = t.get("/api/sessions/${sessions[i]}/workout", p.trainer).body["workout"]
        attach(0, pull)
        attach(1, push)
        assertEquals(200, t.put("/api/sessions/${sessions[2]}/workout", p.trainer, mapOf("empty" to true)).status)

        // Programdan eklenen ve henüz başlamamış antrenmanlar sayılır; programsız olan sayılmaz.
        val upcoming = t.get("/api/programs/$programId/upcoming", p.trainer)
        assertEquals(200, upcoming.status, upcoming.body.toString())
        assertEquals(2, upcoming.body["workouts"].asInt())
        assertEquals(1, upcoming.body["students"].asInt())
        // Başkasının programı görünmez.
        assertEquals(404, t.get("/api/programs/$programId/upcoming", p.student).status)
        assertEquals(404, t.post("/api/programs/$programId/refresh-upcoming", p.student, emptyMap<String, String>()).status)

        // Program değişir: Pull günü yalnızca Plank olur ve adı değişir; Push'ın içeriği aynı kalır.
        val plank = mapOf("exerciseId" to exerciseId(p.trainer, "Plank"), "sets" to 4, "targetSeconds" to 45)
        val edit = t.put(
            "/api/programs/$programId", p.trainer,
            mapOf("name" to "Hipertrofi 3 gün", "days" to listOf(
                mapOf("id" to pull, "name" to "Çekiş", "exercises" to listOf(plank)),
                mapOf("id" to push, "name" to "Push Day", "exercises" to emptyList<Any>()),
            )),
        )
        assertEquals(200, edit.status, edit.body.toString())
        // Düzenleme tek başına eski antrenmanı değiştirmez.
        assertEquals("Pull Day", workout(0)["name"].asText())

        val refreshed = t.post("/api/programs/$programId/refresh-upcoming", p.trainer, emptyMap<String, String>())
        assertEquals(200, refreshed.status, refreshed.body.toString())
        assertEquals(2, refreshed.body["updated"].asInt())
        assertEquals("Çekiş", workout(0)["name"].asText())
        assertEquals(listOf("Plank"), workout(0)["exercises"].map { it["exercise"]["name"].asText() })
        assertEquals(4, workout(0)["exercises"][0]["sets"].asInt())
        assertEquals(0, workout(1)["exercises"].size())
        // Programsız antrenmana dokunulmaz.
        assertEquals("Serbest antrenman", workout(2)["name"].asText())

        // Ders başlayıp set girilince o antrenman artık güncellenmez.
        begin(p, sessions[0])
        val ex = workout(0)["exercises"][0]["id"].asText()
        assertEquals(200, t.put("/api/sessions/${sessions[0]}/workout/exercises/$ex/sets/1", p.student, mapOf("seconds" to 40)).status)
        t.put("/api/programs/$programId", p.trainer, mapOf("name" to "Hipertrofi 3 gün", "days" to listOf(
            mapOf("id" to pull, "name" to "Çekiş 2", "exercises" to listOf(plank)), mapOf("id" to push, "name" to "Push Day", "exercises" to emptyList<Any>()))))
        // Başlamış ders sayılmaz; yalnızca Push günündeki gelecek ders kaldı.
        assertEquals(1, t.get("/api/programs/$programId/upcoming", p.trainer).body["workouts"].asInt())
        assertEquals(1, t.post("/api/programs/$programId/refresh-upcoming", p.trainer, emptyMap<String, String>()).body["updated"].asInt())
        assertEquals("Çekiş", workout(0)["name"].asText())
    }

    @Test
    fun `hoca ayari aciksa siradaki antrenman dersten 24 saat once otomatik eklenir, kaldirilan geri eklenmez`() {
        val p = pair()
        val program = pullDayProgram(p.trainer)
        val pull = program["days"][0]["id"].asText()
        val push = program["days"][1]["id"].asText()
        t.put("/api/relationships/${p.relId}/program", p.trainer, mapOf("programId" to program["id"].asText()))
        val sessions = (0L..3L).map { scheduledSession(p, weekOffset = it) }
        fun startOf(i: Int) = java.time.OffsetDateTime.parse(t.get("/api/sessions/${sessions[i]}", p.trainer).body["startsAt"].asText()).toInstant()
        fun workout(i: Int) = t.get("/api/sessions/${sessions[i]}/workout", p.trainer).body["workout"]
        fun me(email: String) = t.get("/api/me", email).body

        // Varsayılan kapalı: 20 saat kala bile antrenman eklenmez.
        assertEquals(false, me(p.trainer)["autoWorkout"].asBoolean())
        t.clock.now = startOf(0).minus(Duration.ofHours(20))
        assertEquals(0, t.workouts.attachUpcoming())
        assertTrue(workout(0).isNull)

        // Ayar hocanın kendi hesabında; öğrencinin açması hocanın derslerini etkilemez.
        assertEquals(200, t.patch("/api/me", p.student, mapOf("autoWorkout" to true)).status)
        assertEquals(0, t.workouts.attachUpcoming())
        assertEquals(true, t.patch("/api/me", p.trainer, mapOf("autoWorkout" to true)).body["autoWorkout"].asBoolean())

        // 24 saatten uzaktaki derse eklenmez; içine girince programın ilk günü eklenir, ikinci çalışma tekrar eklemez.
        t.clock.now = startOf(0).minus(Duration.ofHours(30))
        assertEquals(0, t.workouts.attachUpcoming())
        t.clock.now = startOf(0).minus(Duration.ofHours(20))
        assertEquals(1, t.workouts.attachUpcoming())
        assertEquals(0, t.workouts.attachUpcoming())
        assertEquals("Pull Day", workout(0)["name"].asText())
        assertEquals(true, workout(0)["autoAssigned"].asBoolean())
        assertEquals(listOf("Biceps Curl", "Plank"), workout(0)["exercises"].map { it["exercise"]["name"].asText() })
        assertTrue(workout(1).isNull)

        // Sonraki ders sıradaki günü alır.
        t.clock.now = startOf(1).minus(Duration.ofHours(20))
        assertEquals(1, t.workouts.attachUpcoming())
        assertEquals("Push Day", workout(1)["name"].asText())

        // İptal edilen ders sırayı ilerletmez: üçüncü ders iptal, dördüncü dersin antrenmanı Pull olur (Push'tan sonra).
        assertEquals(200, t.post("/api/sessions/${sessions[2]}/cancel", p.trainer, mapOf("scope" to "this")).status)
        t.clock.now = startOf(2).minus(Duration.ofHours(20))
        assertEquals(0, t.workouts.attachUpcoming())
        t.clock.now = startOf(3).minus(Duration.ofHours(20))
        assertEquals(1, t.workouts.attachUpcoming())
        assertEquals("Pull Day", workout(3)["name"].asText())

        // Hoca değiştirince otomatik işareti kalkar ve yeniden eklenmez.
        assertEquals(200, t.put("/api/sessions/${sessions[3]}/workout", p.trainer, mapOf("programDayId" to push)).status)
        assertEquals(false, workout(3)["autoAssigned"].asBoolean())
        assertEquals("Push Day", workout(3)["name"].asText())
        assertEquals(0, t.workouts.attachUpcoming())

        // Hoca kaldırırsa ayar açık olsa da aynı derse geri eklenmez.
        assertEquals(200, t.delete("/api/sessions/${sessions[3]}/workout", p.trainer).status)
        assertEquals(0, t.workouts.attachUpcoming())
        assertTrue(workout(3).isNull)
        // Elle yeniden eklenebilir.
        assertEquals(200, t.put("/api/sessions/${sessions[3]}/workout", p.trainer, mapOf("programDayId" to pull)).status)
        assertEquals("Pull Day", workout(3)["name"].asText())

        // Ayar kapatılınca hiçbir derse eklenmez.
        val extra = scheduledSession(p, weekOffset = 4)
        t.clock.now = java.time.OffsetDateTime.parse(t.get("/api/sessions/$extra", p.trainer).body["startsAt"].asText()).toInstant().minus(Duration.ofHours(20))
        assertEquals(false, t.patch("/api/me", p.trainer, mapOf("autoWorkout" to false)).body["autoWorkout"].asBoolean())
        assertEquals(0, t.workouts.attachUpcoming())
    }

    @Test
    fun `araya ders eklenince otomatik eklenen antrenmanlar yeniden siralanir, elle secilen degismez`() {
        val p = pair()
        val program = pullDayProgram(p.trainer)
        val pull = program["days"][0]["id"].asText()
        t.put("/api/relationships/${p.relId}/program", p.trainer, mapOf("programId" to program["id"].asText()))
        assertEquals(200, t.patch("/api/me", p.trainer, mapOf("autoWorkout" to true)).status)
        fun at(day: java.time.DayOfWeek, hour: Int): String {
            val d = LocalDate.now(SessionRules.ZONE).plusDays(2).with(TemporalAdjusters.next(day))
            val id = t.post("/api/sessions", p.trainer, mapOf(
                "relationshipId" to p.relId, "startsAt" to ZonedDateTime.of(d, LocalTime.of(hour, 0), SessionRules.ZONE).toOffsetDateTime().toString(), "durationMinutes" to 60,
            )).body[0]["id"].asText()
            assertEquals(200, t.post("/api/sessions/$id/respond", p.student, mapOf("accept" to true)).status)
            return id
        }
        fun workout(id: String) = t.get("/api/sessions/$id/workout", p.trainer).body["workout"]
        fun startOf(id: String) = java.time.OffsetDateTime.parse(t.get("/api/sessions/$id", p.trainer).body["startsAt"].asText()).toInstant()

        // Salı 17:00 dersi tek başına: sıranın ilk günü (Pull) eklenir.
        val evening = at(java.time.DayOfWeek.TUESDAY, 17)
        t.clock.now = startOf(evening).minus(Duration.ofHours(20))
        assertEquals(1, t.workouts.attachUpcoming())
        assertEquals("Pull Day", workout(evening)["name"].asText())

        // Sonradan aynı gün 16:00'ya ders eklenir: o Pull'u alır, 17:00 dersi otomatik olarak Push'a kayar.
        val afternoon = at(java.time.DayOfWeek.TUESDAY, 16)
        assertEquals(2, t.workouts.attachUpcoming())
        assertEquals("Pull Day", workout(afternoon)["name"].asText())
        assertEquals("Push Day", workout(evening)["name"].asText())
        assertEquals(true, workout(evening)["autoAssigned"].asBoolean())
        assertEquals(0, t.workouts.attachUpcoming())

        // Hoca 17:00 dersine kendi günü seçerse (Pull) artık otomatik değişmez.
        assertEquals(200, t.put("/api/sessions/$evening/workout", p.trainer, mapOf("programDayId" to pull)).status)
        assertEquals(false, workout(evening)["autoAssigned"].asBoolean())
        assertEquals(0, t.workouts.attachUpcoming())
        assertEquals("Pull Day", workout(evening)["name"].asText())
        // 16:00 dersi kaldırılırsa yeniden eklenmez ve 17:00'a dokunulmaz.
        assertEquals(200, t.delete("/api/sessions/$afternoon/workout", p.trainer).status)
        assertEquals(0, t.workouts.attachUpcoming())
        assertTrue(workout(afternoon).isNull)
        assertEquals(pull, t.get("/api/sessions/$afternoon/workout", p.trainer).body["suggestion"]["programDayId"].asText())
    }

    @Test
    fun `onay bekleyen derse set girilemez`() {
        val p = pair()
        val dayId = pullDayProgram(p.trainer)["days"][0]["id"].asText()
        val start = ZonedDateTime.of(
            LocalDate.now(SessionRules.ZONE).plusDays(2).with(TemporalAdjusters.next(DayOfWeek.TUESDAY)),
            LocalTime.of(9, 0),
            SessionRules.ZONE,
        )
        val sessionId = t.post(
            "/api/sessions",
            p.trainer,
            mapOf("relationshipId" to p.relId, "startsAt" to start.toOffsetDateTime().toString()),
        ).body[0]["id"].asText()
        val workout = t.put("/api/sessions/$sessionId/workout", p.trainer, mapOf("programDayId" to dayId)).body["workout"]
        assertEquals(false, workout["canLog"].asBoolean())
        val exId = workout["exercises"][0]["id"].asText()
        val res = t.put("/api/sessions/$sessionId/workout/exercises/$exId/sets/1", p.student, mapOf("weightKg" to 10, "reps" to 10))
        assertEquals(409, res.status)
    }

    @Test
    fun `sonraki derste onceki performans gorunur`() {
        val p = pair()
        val dayId = pullDayProgram(p.trainer)["days"][0]["id"].asText()
        val first = scheduledSession(p, weekOffset = 0)
        val second = scheduledSession(p, weekOffset = 1)

        val w1 = t.put("/api/sessions/$first/workout", p.trainer, mapOf("programDayId" to dayId)).body["workout"]
        val curl1 = w1["exercises"][0]["id"].asText()
        begin(p, first)
        t.put("/api/sessions/$first/workout/exercises/$curl1/sets/1", p.student, mapOf("weightKg" to 10, "reps" to 10))
        t.put("/api/sessions/$first/workout/exercises/$curl1/sets/2", p.student, mapOf("weightKg" to 10, "reps" to 9))

        val w2 = t.put("/api/sessions/$second/workout", p.trainer, mapOf("programDayId" to dayId)).body["workout"]
        val previous = w2["exercises"][0]["previous"]
        assertEquals(listOf(10, 9), previous["sets"].map { it["reps"].asInt() })
        // Plank için önceki kayıt yok.
        assertTrue(w2["exercises"][1]["previous"].isNull)
        // İlk derste "önceki" yok (ondan önce ders yok).
        assertTrue(t.get("/api/sessions/$first/workout", p.student).body["workout"]["exercises"][0]["previous"].isNull)
    }

    @Test
    fun `gelisim yapilan derslerdeki setlerden hesaplanir`() {
        val p = pair()
        val dayId = pullDayProgram(p.trainer)["days"][0]["id"].asText()
        val ids = (0L..2L).map { scheduledSession(p, weekOffset = it) }
        // Her hafta curl ağırlığı artar: 10, 12.5, 15 kg × 10 tekrar, iki set.
        listOf(10.0, 12.5, 15.0).zip(ids).forEach { (kg, id) ->
            begin(p, id)
            val ex = t.put("/api/sessions/$id/workout", p.trainer, mapOf("programDayId" to dayId)).body["workout"]["exercises"][0]["id"].asText()
            t.put("/api/sessions/$id/workout/exercises/$ex/sets/1", p.student, mapOf("weightKg" to kg, "reps" to 10))
            t.put("/api/sessions/$id/workout/exercises/$ex/sets/2", p.student, mapOf("weightKg" to kg, "reps" to 8))
        }
        // Henüz yapılmamış dersler sayılmaz.
        assertEquals(0, t.get("/api/relationships/${p.relId}/progress", p.trainer).body["workoutsInWindow"].asInt())

        t.clock.now = Instant.now().plus(Duration.ofDays(40))
        t.sessions.completePastSessions()
        val progress = t.get("/api/relationships/${p.relId}/progress?window=2", p.student)
        assertEquals(200, progress.status, progress.body.toString())
        assertEquals(2, progress.body["workoutsInWindow"].asInt())
        // Son iki antrenman: (12.5 + 15) × 18 = 495 kg; önceki tek antrenman pencereyi doldurmaz.
        assertEquals(0, BigDecimal("495").compareTo(progress.body["volumeRecentKg"].decimalValue()))
        assertTrue(progress.body["volumePreviousKg"].isNull)
        val curl = progress.body["exercises"].single { it["name"].asText() == "Biceps Curl" }
        assertEquals(0, BigDecimal("12.5").compareTo(curl["first"].decimalValue()))
        assertEquals(0, BigDecimal("15").compareTo(curl["last"].decimalValue()))
        assertEquals(3, progress.body["recentWorkouts"].size())

        val history = t.get("/api/relationships/${p.relId}/progress/history?weeks=12", p.student)
        assertEquals(200, history.status, history.body.toString())
        assertEquals(3, history.body["workouts"].size())
        val points = history.body["exercises"].single { it["name"].asText() == "Biceps Curl" }["sessions"]
        assertEquals(listOf(10.0, 12.5, 15.0), points.map { it["maxWeightKg"].asDouble() })
        // 15 kg × 10 ve × 8: hacim 270, Epley 15 × (1 + 10/30) = 20.
        assertEquals(270.0, points[2]["volumeKg"].asDouble())
        assertEquals(20.0, points[2]["est1RmKg"].asDouble())
        assertEquals(18, points[2]["totalReps"].asInt())
        assertEquals(2, points[2]["sets"].size())
        assertEquals(400, t.get("/api/relationships/${p.relId}/progress/history?weeks=0", p.student).status)
        assertEquals(400, t.get("/api/relationships/${p.relId}/progress/history?weeks=105", p.student).status)
        // "all": ilk antrenmanın haftasından bu haftaya kadar; sütun sayısı ve başlangıç ona göre.
        val everything = t.get("/api/relationships/${p.relId}/progress/history?weeks=all", p.student)
        assertEquals(200, everything.status, everything.body.toString())
        assertEquals(3, everything.body["workouts"].size())
        val firstWorkout = java.time.OffsetDateTime.parse(everything.body["workouts"].first()["startsAt"].asText())
            .atZoneSameInstant(app.pt.sessions.SessionRules.ZONE).toLocalDate()
        val from = java.time.LocalDate.parse(everything.body["from"].asText())
        assertEquals(java.time.DayOfWeek.MONDAY, from.dayOfWeek)
        assertTrue(!firstWorkout.isBefore(from) && firstWorkout.isBefore(from.plusWeeks(1)))

        // Hazır etiketleri iki taraf da görür; hocanın kendi etiketi sadece hocaya döner.
        val tagId = t.post("/api/tags", p.trainer, mapOf("name" to "Kol günü")).body["id"].asText()
        t.put("/api/exercises/${exerciseId(p.trainer, "Biceps Curl")}/tags", p.trainer, mapOf("tagIds" to listOf(tagId)))
        fun curlTags(email: String) = t.get("/api/relationships/${p.relId}/progress/history", email)
            .body["exercises"].single { it["name"].asText() == "Biceps Curl" }["tags"].map { it["name"].asText() }
        assertTrue("Kol" in curlTags(p.student))
        assertTrue("Kol günü" !in curlTags(p.student))
        assertTrue("Kol günü" in curlTags(p.trainer))

        assertEquals(400, t.get("/api/relationships/${p.relId}/progress?window=0", p.trainer).status)
        t.post("/api/relationships/${p.relId}/end", p.student)
        assertEquals(403, t.get("/api/relationships/${p.relId}/progress", p.trainer).status)
        assertEquals(200, t.get("/api/relationships/${p.relId}/progress", p.student).status)
        t.clock.now = Instant.now()
    }

    @Test
    fun `tekrarli egzersiz sureyle, sureli egzersiz tekrarla yapilabilir`() {
        val p = pair()
        val squat = exerciseId(p.trainer, "Squat")
        val plank = exerciseId(p.trainer, "Plank")
        fun save(vararg exercises: Map<String, Any>, id: String? = null): Response {
            val body = mapOf("name" to "Süreli", "days" to listOf(mapOf("name" to "A", "exercises" to exercises.toList())))
            return if (id == null) t.post("/api/programs", p.trainer, body) else t.put("/api/programs/$id", p.trainer, body)
        }
        val timed = mapOf("exerciseId" to squat, "sets" to 2, "targetSeconds" to 45, "measureType" to "time")
        val program = save(timed, mapOf("exerciseId" to plank, "sets" to 1, "targetReps" to 12, "measureType" to "reps"), mapOf("exerciseId" to squat, "sets" to 1)).body
        fun types(n: JsonNode) = n.map { it["exercise"]["measureType"].asText() }
        val rows = program["days"][0]["exercises"]
        assertEquals(listOf("time", "reps", "weight_reps"), types(rows))
        assertEquals("weight_reps", rows[0]["exercise"]["defaultMeasureType"].asText())
        assertTrue(rows[0]["exercise"]["takesWeight"].asBoolean())
        assertEquals(400, save(timed + ("measureType" to "km")).status)
        // Türü göndermeyen eski uygulama kaydedince seçim kaybolmaz.
        assertEquals(listOf("time", "weight_reps"), types(save(timed - "measureType", mapOf("exerciseId" to squat, "sets" to 1, "targetReps" to 5), id = program["id"].asText()).body["days"][0]["exercises"]))

        // Derse kopyalanır; süreli set girilir, tekrar tek başına yetmez.
        val first = scheduledSession(p)
        val dayId = program["days"][0]["id"].asText()
        var w = t.put("/api/sessions/$first/workout", p.trainer, mapOf("programDayId" to dayId)).body["workout"]
        assertEquals(listOf("time", "weight_reps"), types(w["exercises"]))
        begin(p, first)
        val (a, b) = w["exercises"].map { it["id"].asText() }
        fun log(session: String, exercise: String, body: Map<String, Any>) = t.put("/api/sessions/$session/workout/exercises/$exercise/sets/1", p.trainer, body)
        assertEquals("seconds_required", log(first, a, mapOf("reps" to 10)).body["error"]["code"].asText())
        assertEquals(200, log(first, a, mapOf("seconds" to 50, "weightKg" to 20)).status)
        assertEquals(200, log(first, b, mapOf("reps" to 8, "weightKg" to 60)).status)

        // Seti girilmişse tür değişmez, hedef değişir; türü gönderilmezse aynı kalır.
        fun update(session: String, exercise: String, body: Map<String, Any>) = t.put("/api/sessions/$session/workout/exercises/$exercise", p.trainer, body)
        assertEquals(409, update(first, a, mapOf("sets" to 2, "targetReps" to 10, "measureType" to "weight_reps")).status)
        val kept = update(first, a, mapOf("sets" to 3, "targetSeconds" to 60))
        assertEquals(200, kept.status, kept.body.toString())
        assertEquals("time", types(kept.body["workout"]["exercises"])[0])
        assertEquals(200, t.post("/api/sessions/$first/attendance", p.trainer, mapOf("attended" to true)).status)

        // Gelişimde ayrı seriler; süreli olan yüke sayılmaz.
        val series = t.get("/api/relationships/${p.relId}/progress/history?weeks=all", p.student).body["exercises"]
        assertEquals(mapOf("Squat (süre)" to "time", "Squat" to "weight_reps"), series.associate { it["name"].asText() to it["measureType"].asText() })
        assertEquals(2, series.map { it["key"].asText() }.toSet().size)
        assertTrue(series.any { it["key"].asText() == squat })
        val timedPoint = series.single { it["measureType"].asText() == "time" }["sessions"][0]
        assertEquals(50, timedPoint["maxSeconds"].asInt())
        assertEquals(0, timedPoint["volumeKg"].asInt())

        // "Geçen sefer" aynı türdekini gösterir; seti yokken tür değiştirilebilir.
        val second = scheduledSession(p, 1)
        w = t.put("/api/sessions/$second/workout", p.trainer, mapOf("programDayId" to dayId)).body["workout"]
        assertEquals(50, w["exercises"][0]["previous"]["sets"][0]["seconds"].asInt())
        assertEquals(8, w["exercises"][1]["previous"]["sets"][0]["reps"].asInt())
        val switched = update(second, w["exercises"][0]["id"].asText(), mapOf("sets" to 3, "targetReps" to 10, "measureType" to "weight_reps")).body["workout"]["exercises"][0]
        assertEquals("weight_reps", switched["exercise"]["measureType"].asText())
        assertEquals(8, switched["previous"]["sets"][0]["reps"].asInt())
    }

    @Test
    fun `baglanti bitince hoca antrenman verisini goremez, ogrenci gorur`() {
        val p = pair()
        val dayId = pullDayProgram(p.trainer)["days"][0]["id"].asText()
        val sessionId = scheduledSession(p)
        t.put("/api/sessions/$sessionId/workout", p.trainer, mapOf("programDayId" to dayId))
        t.post("/api/relationships/${p.relId}/end", p.student)

        assertEquals(403, t.get("/api/sessions/$sessionId/workout", p.trainer).status)
        assertEquals(200, t.get("/api/sessions/$sessionId/workout", p.student).status)
        assertEquals(404, t.get("/api/sessions/$sessionId/workout", "yabanci@ornek.com").status)
    }

    @Test
    fun `hoca ogrenciye program atar ve kaldirir, arsivlenen program gorunmez`() {
        val p = pair()
        val programId = pullDayProgram(p.trainer)["id"].asText()
        fun assigned(email: String) =
            t.get("/api/relationships", email).body.first { it["id"].asText() == p.relId }["assignedProgram"]

        assertTrue(assigned(p.trainer).isNull)

        val res = t.put("/api/relationships/${p.relId}/program", p.trainer, mapOf("programId" to programId))
        assertEquals(200, res.status, res.body.toString())
        assertEquals("Hipertrofi 3 gün", res.body["assignedProgram"]["name"].asText())
        assertEquals(programId, assigned(p.student)["id"].asText())

        // Öğrenci atayamaz, hoca başkasının programını atayamaz.
        assertEquals(403, t.put("/api/relationships/${p.relId}/program", p.student, mapOf("programId" to programId)).status)
        val other = pair()
        val foreign = pullDayProgram(other.trainer)["id"].asText()
        assertEquals(404, t.put("/api/relationships/${p.relId}/program", p.trainer, mapOf("programId" to foreign)).status)

        // Program arşivlenince atama görünmez.
        assertEquals(204, t.delete("/api/programs/$programId", p.trainer).status)
        assertTrue(assigned(p.trainer).isNull)

        val second = pullDayProgram(p.trainer)["id"].asText()
        t.put("/api/relationships/${p.relId}/program", p.trainer, mapOf("programId" to second))
        val cleared = t.put("/api/relationships/${p.relId}/program", p.trainer, mapOf("programId" to null))
        assertEquals(200, cleared.status)
        assertTrue(cleared.body["assignedProgram"].isNull)
    }

    @Test
    fun `program paylasimi kapaliyken ogrenci sadece adlari gorur, calisma bitince hicbirini`() {
        val p = pair()
        val programId = pullDayProgram(p.trainer)["id"].asText()
        fun rel(email: String) = t.get("/api/relationships", email).body.first { it["id"].asText() == p.relId }

        // Atanmış program yokken.
        assertEquals(404, t.get("/api/relationships/${p.relId}/program", p.trainer).status)
        t.put("/api/relationships/${p.relId}/program", p.trainer, mapOf("programId" to programId))

        // Varsayılan kapalı: öğrenci program ve gün adlarını görür, ayrıntıyı göremez; hoca görür.
        val student = rel(p.student)
        assertEquals(false, student["programShared"].asBoolean())
        assertEquals("Hipertrofi 3 gün", student["assignedProgram"]["name"].asText())
        assertEquals(listOf("Pull Day", "Push Day"), student["assignedProgram"]["dayNames"].map { it.asText() })
        assertEquals(403, t.get("/api/relationships/${p.relId}/program", p.student).status)
        assertEquals(200, t.get("/api/relationships/${p.relId}/program", p.trainer).status)

        // Sadece hoca açıp kapatabilir.
        assertEquals(403, t.put("/api/relationships/${p.relId}/program-sharing", p.student, mapOf("shared" to true)).status)
        assertEquals(400, t.put("/api/relationships/${p.relId}/program-sharing", p.trainer, emptyMap<String, Any>()).status)
        val shared = t.put("/api/relationships/${p.relId}/program-sharing", p.trainer, mapOf("shared" to true))
        assertEquals(200, shared.status, shared.body.toString())
        assertEquals(true, shared.body["programShared"].asBoolean())

        val program = t.get("/api/relationships/${p.relId}/program", p.student)
        assertEquals(200, program.status, program.body.toString())
        assertEquals("Biceps Curl", program.body["days"][0]["exercises"][0]["exercise"]["name"].asText())

        // Başkası göremez.
        assertEquals(404, t.get("/api/relationships/${p.relId}/program", "yabanci@ornek.com").status)

        // Çalışma bitince öğrenci izin açık olsa bile programı da adını da görmez.
        assertEquals(200, t.post("/api/relationships/${p.relId}/end", p.trainer, emptyMap<String, Any>()).status)
        assertEquals(403, t.get("/api/relationships/${p.relId}/program", p.student).status)
        assertTrue(rel(p.student)["assignedProgram"].isNull)
    }

    @Test
    fun `hoca derse ozel egzersiz ekler, duzenler, siralar ve cikarir, programsiz antrenman`() {
        val p = pair()
        val sessionId = scheduledSession(p)
        val base = "/api/sessions/$sessionId/workout"
        val curl = exerciseId(p.trainer, "Biceps Curl")
        val plank = exerciseId(p.trainer, "Plank")

        // Antrenman yokken egzersiz eklenemez; boş antrenman başlatılır.
        assertEquals(404, t.post("$base/exercises", p.trainer, mapOf("exerciseId" to curl, "sets" to 3)).status)
        assertEquals(400, t.put(base, p.trainer, emptyMap<String, Any>()).status)
        val empty = t.put(base, p.trainer, mapOf("empty" to true))
        assertEquals(200, empty.status, empty.body.toString())
        assertEquals("Serbest antrenman", empty.body["workout"]["name"].asText())
        assertEquals(0, empty.body["workout"]["exercises"].size())

        // Öğrenci düzenleyemez; geçersiz set sayısı reddedilir.
        assertEquals(403, t.post("$base/exercises", p.student, mapOf("exerciseId" to curl, "sets" to 3)).status)
        assertEquals(400, t.post("$base/exercises", p.trainer, mapOf("exerciseId" to curl, "sets" to 0)).status)

        t.post("$base/exercises", p.trainer, mapOf("exerciseId" to curl, "sets" to 3, "targetReps" to 10, "targetWeightKg" to 12.5))
        val added = t.post("$base/exercises", p.trainer, mapOf("exerciseId" to plank, "sets" to 2, "targetSeconds" to 30)).body["workout"]
        assertEquals(listOf("Biceps Curl", "Plank"), added["exercises"].map { it["exercise"]["name"].asText() })
        val curlRow = added["exercises"][0]["id"].asText()
        val plankRow = added["exercises"][1]["id"].asText()

        // Hedef değişir.
        val updated = t.put("$base/exercises/$curlRow", p.trainer, mapOf("sets" to 4, "targetReps" to 8, "targetWeightKg" to 15)).body["workout"]
        assertEquals(4, updated["exercises"][0]["sets"].asInt())
        assertEquals(8, updated["exercises"][0]["targetReps"].asInt())

        // Sıra değişir; uçtaki egzersiz yukarı taşınınca bir şey olmaz.
        val moved = t.post("$base/exercises/$plankRow/move", p.trainer, mapOf("direction" to "up")).body["workout"]
        assertEquals(listOf("Plank", "Biceps Curl"), moved["exercises"].map { it["exercise"]["name"].asText() })
        val same = t.post("$base/exercises/$plankRow/move", p.trainer, mapOf("direction" to "up")).body["workout"]
        assertEquals(listOf("Plank", "Biceps Curl"), same["exercises"].map { it["exercise"]["name"].asText() })
        assertEquals(400, t.post("$base/exercises/$plankRow/move", p.trainer, mapOf("direction" to "left")).status)

        // Set girildikten sonra da eklenebilir; seti girilmiş egzersiz çıkarılamaz, girilmemiş çıkarılır.
        begin(p, sessionId)
        assertEquals(200, t.put("$base/exercises/$curlRow/sets/1", p.student, mapOf("weightKg" to 15, "reps" to 8)).status)
        val afterLog = t.get(base, p.trainer).body["workout"]
        assertEquals(false, afterLog["canEditPlan"].asBoolean())
        assertEquals(true, afterLog["canEditExercises"].asBoolean())
        assertEquals("has_logged_sets", t.delete("$base/exercises/$curlRow", p.trainer).body["error"]["code"].asText())
        val removed = t.delete("$base/exercises/$plankRow", p.trainer)
        assertEquals(200, removed.status, removed.body.toString())
        assertEquals(listOf("Biceps Curl"), removed.body["workout"]["exercises"].map { it["exercise"]["name"].asText() })
        assertEquals(1, removed.body["workout"]["exercises"][0]["position"].asInt())

        // Başka dersin egzersizi bu dersten değiştirilemez.
        val other = scheduledSession(p, weekOffset = 1)
        t.put("/api/sessions/$other/workout", p.trainer, mapOf("empty" to true, "name" to "Kardiyo"))
        assertEquals(404, t.delete("/api/sessions/$other/workout/exercises/$curlRow", p.trainer).status)
    }
}
