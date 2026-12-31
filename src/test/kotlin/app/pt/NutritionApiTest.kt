package app.pt

import app.pt.config.AppConfig
import app.pt.nutrition.NutritionMath
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NutritionApiTest {
    private lateinit var t: TestApp
    private var counter = 0
    private val today: LocalDate get() = LocalDate.ofInstant(t.clock.instant(), ZoneId.of("Europe/Istanbul"))
    private val setup = mapOf("goal" to "lose", "activity" to "medium", "healthRisk" to false, "heightCm" to 180, "weightKg" to 80)

    @BeforeAll
    fun setUp() {
        t = TestApp()
    }

    @AfterAll
    fun tearDown() = t.close()

    private fun student(age: Long = 30, app: TestApp = t): String {
        val email = "beslenme${++counter}@ornek.com"
        app.patch("/api/me", email, mapOf("gender" to "male", "birthDate" to today.minusYears(age).toString(), "healthDataConsent" to true))
        return email
    }

    private fun connect(student: String, app: TestApp = t): Pair<String, String> {
        val trainer = "beslenme-hoca${++counter}@ornek.com"
        val code = app.createInvite(trainer).body["code"].asText()
        return trainer to app.post("/api/invites/accept", student, mapOf("code" to code)).body["id"].asText()
    }

    private fun food(who: String, name: String) = t.get("/api/foods", who).body.first { it["name"].asText() == name }
    private fun code(r: Response) = r.body["error"]["code"].asText()
    private fun titles(who: String) = t.get("/api/me/notifications", who).body.map { it["title"].asText() }

    @Test
    fun `hazir yemeklerin degerleri tutarli, kaynagi ve porsiyonu var`() {
        val foods = t.get("/api/foods", "liste@ornek.com").body
        assertTrue(foods.size() >= 200, "yalnızca ${foods.size()} yemek")
        assertEquals(foods.size(), foods.map { it["name"].asText().lowercase() }.toSet().size)
        for (f in foods) {
            val name = f["name"].asText()
            val fromMacros = f["proteinG"].asDouble() * 4 + f["carbG"].asDouble() * 4 + f["fatG"].asDouble() * 9
            val kcal = f["kcal"].asDouble()
            // Lif ve alkol nedeniyle birebir tutmaz; büyük fark yanlış satır demektir.
            if (name != "Bira") assertTrue(kotlin.math.abs(kcal - fromMacros) <= maxOf(15.0, kcal * 0.25), "$name: $kcal, makrolardan $fromMacros")
            assertTrue(f["portions"].size() > 0, name)
            assertTrue(f["source"].asText() in setOf("usda", "usda_similar", "recipe", "turkomp"), name)
        }
        assertEquals("turkomp", food("liste@ornek.com", "Simit")["source"].asText())
        assertEquals(368, food("liste@ornek.com", "Simit")["kcal"].asInt())
        println("KAYNAKLAR " + foods.groupingBy { it["source"].asText() }.eachCount())
    }

    @Test
    fun `yemekler Turk alfabesine gore siralanir`() {
        val names = t.get("/api/foods", "sira@ornek.com").body.map { it["name"].asText() }
        val firstLetters = names.map { it.lowercase(java.util.Locale.forLanguageTag("tr-TR")).first() }.distinct()
        assertEquals(firstLetters.sortedBy { "abcçdefgğhıijklmnoöpqrsştuüvwxyz".indexOf(it) }, firstLetters)
    }

    @Test
    fun `formul bilinen ornegi verir ve alt sinirin altina inmez`() {
        val s = NutritionMath.suggest("male", 30, BigDecimal(180), BigDecimal(80), "lose", "medium")
        // 10*80 + 6.25*180 - 5*30 + 5 = 1780; x1.55 = 2759; x0.85 = 2345
        assertEquals(1780, s.restingKcal)
        assertEquals(2760, s.maintenanceKcal)
        assertTrue(s.kcal in 2340..2350)
        assertEquals(128, s.proteinG)
        assertEquals(1200, NutritionMath.suggest("female", 60, BigDecimal(150), BigDecimal(45), "lose", "low").kcal)
    }

    @Test
    fun `hocasi olmayanda onay yoktur, hesaplama kaydetmez`() {
        val s = student()
        assertEquals(200, t.post("/api/nutrition/calculate", s, setup).status)
        assertFalse(t.get("/api/nutrition", s).body["active"].asBoolean())
        val saved = t.put("/api/nutrition", s, setup + ("kcal" to 2300))
        assertEquals(200, saved.status, saved.body.toString())
        assertEquals(2300, saved.body["target"]["kcal"].asInt())
        assertEquals("none", saved.body["target"]["approval"].asText())
        assertEquals("student", saved.body["target"]["setBy"].asText())
        assertTrue(saved.body["weight"]["enteredByStudent"].asBoolean())
        assertEquals("kcal_too_low", code(t.put("/api/nutrition", s, setup + ("kcal" to 1400))))
    }

    @Test
    fun `riza ve profil bilgisi olmadan baslamaz`() {
        val s = "beslenme-rizasiz@ornek.com"
        assertEquals("health_consent_required", code(t.put("/api/nutrition", s, setup)))
        t.patch("/api/me", s, mapOf("healthDataConsent" to true))
        assertEquals("profile_incomplete", code(t.put("/api/nutrition", s, setup)))
        assertEquals("nutrition_not_started", code(t.post("/api/nutrition/log", s, mapOf("meal" to "lunch", "foodId" to food(s, "Kinoa")["id"].asText(), "grams" to 100))))
    }

    @Test
    fun `ogrencinin hedefi beklerken gecerlidir, hoca onaylar ya da degistirir`() {
        val s = student()
        val (trainer, rel) = connect(s)
        val url = "/api/relationships/$rel/nutrition"
        assertFalse(t.get(url, trainer).body["following"].asBoolean())
        assertEquals("nutrition_not_started", code(t.put("$url/target", trainer, mapOf("kcal" to 2000, "proteinG" to 120))))

        val first = t.put("/api/nutrition", s, setup + ("kcal" to 2300)).body["target"]
        assertEquals("pending", first["approval"].asText())
        assertEquals(2300, t.get(url, trainer).body["target"]["kcal"].asInt())
        assertTrue("Beslenme hedefi onayını bekliyor" in titles(trainer))
        assertEquals(rel, t.get("/api/me/notifications", trainer).body.first { it["nutritionRelationshipId"].isTextual }["nutritionRelationshipId"].asText())

        // Öğrenci bu arada değiştirdiyse eski hedef onaylanamaz.
        val second = t.put("/api/nutrition", s, setup + ("kcal" to 2400)).body["target"]
        assertEquals("target_changed", code(t.post("$url/target/approve", trainer, mapOf("targetId" to first["id"].asText()))))
        assertEquals(403, t.post("$url/target/approve", s, mapOf("targetId" to second["id"].asText())).status)
        assertEquals(200, t.post("$url/target/approve", trainer, mapOf("targetId" to second["id"].asText())).status)
        assertEquals("approved", t.get("/api/nutrition", s).body["target"]["approval"].asText())
        // Aynı hedefi yeniden kaydetmek onayı bozmaz.
        assertEquals("approved", t.put("/api/nutrition", s, setup + ("kcal" to 2400)).body["target"]["approval"].asText())

        assertEquals("kcal_too_low", code(t.put("$url/target", trainer, mapOf("kcal" to 1000, "proteinG" to 120))))
        assertEquals(200, t.put("$url/target", trainer, mapOf("kcal" to 2100, "proteinG" to 140)).status)
        val byTrainer = t.get("/api/nutrition", s).body["target"]
        assertEquals("trainer", byTrainer["setBy"].asText())
        assertEquals("none", byTrainer["approval"].asText())
        assertTrue("Hocan beslenme hedefini belirledi" in titles(s))
    }

    @Test
    fun `gunluk kayitlar yalnizca izinle, calisma bitince hic gorunmez`() {
        val s = student()
        val (trainer, rel) = connect(s)
        val (other, otherRel) = connect(s)
        val url = "/api/relationships/$rel/nutrition"
        assertEquals("trainer_required", code(t.put("/api/nutrition", s, setup)))
        assertEquals(200, t.put("/api/nutrition", s, setup + ("relationshipId" to rel)).status)
        assertEquals(201, t.post("/api/nutrition/log", s, mapOf("meal" to "lunch", "foodId" to food(s, "Kinoa")["id"].asText(), "grams" to 200)).status)
        assertEquals(0, t.get(url, trainer).body["days"].size())
        assertEquals(403, t.get("$url/days/$today", trainer).status)
        assertFalse(t.get("/api/relationships/$otherRel/nutrition", other).body["following"].asBoolean())
        assertEquals(404, t.get(url, other).status)

        t.put("/api/nutrition/sharing", s, mapOf("shareLog" to true))
        assertEquals(240, t.get(url, trainer).body["days"][0]["kcal"].asInt())
        assertEquals(1, t.get("$url/days/$today", trainer).body["entries"].size())

        // Hoca değişince izin sıfırlanır, onay yeni hocaya gider.
        val moved = t.put("/api/nutrition/sharing", s, mapOf("relationshipId" to otherRel)).body
        assertFalse(moved["shareLog"].asBoolean())
        assertEquals("pending", moved["target"]["approval"].asText())
        assertFalse(t.get(url, trainer).body["following"].asBoolean())

        assertEquals(200, t.post("/api/relationships/$otherRel/end", s).status)
        assertEquals(409, t.get("/api/relationships/$otherRel/nutrition", other).status)
        val after = t.get("/api/nutrition", s).body
        assertEquals("none", after["target"]["approval"].asText())
        assertTrue(after["relationshipId"].isNull)
        assertEquals(1, t.get("/api/nutrition/days/$today", s).body["entries"].size())
    }

    @Test
    fun `on sekiz yas alti ve saglik riski hedef almaz ama kayit girebilir`() {
        val young = student(age = 16)
        assertEquals("target_blocked", code(t.post("/api/nutrition/calculate", young, setup)))
        assertEquals("minor", t.put("/api/nutrition", young, setup).body["targetBlocked"].asText())

        val s = student()
        val (trainer, rel) = connect(s)
        t.put("/api/nutrition", s, setup)
        val risky = t.put("/api/nutrition", s, setup + ("healthRisk" to true)).body
        assertEquals("health", risky["targetBlocked"].asText())
        assertTrue(risky["target"].isNull)
        val seen = t.get("/api/relationships/$rel/nutrition", trainer).body
        assertTrue(seen["targetBlocked"].asBoolean())
        assertFalse(seen["canSetTarget"].asBoolean())
        assertEquals("target_blocked", code(t.put("/api/relationships/$rel/nutrition/target", trainer, mapOf("kcal" to 2000, "proteinG" to 120))))
        assertEquals(201, t.post("/api/nutrition/log", s, mapOf("meal" to "snack", "foodId" to food(s, "Kinoa")["id"].asText(), "grams" to 50)).status)
        assertEquals("underweight", code(t.post("/api/nutrition/calculate", student(), setup + ("weightKg" to 55))))
    }

    @Test
    fun `kilo olcum gecmisine yazilir, sasirtici deger sorulur, belirgin degisim bildirilir`() {
        val s = student()
        val (trainer, rel) = connect(s)
        t.put("/api/nutrition", s, setup)
        assertEquals("confirm_weight", code(t.post("/api/nutrition/weight", s, mapOf("weightKg" to 60))))
        assertEquals("invalid_weight", code(t.post("/api/nutrition/weight", s, mapOf("weightKg" to 8))))
        assertTrue(t.post("/api/nutrition/weight", s, mapOf("weightKg" to 79)).body["target"]["weightChangeKg"].isNull)
        val changed = t.post("/api/nutrition/weight", s, mapOf("weightKg" to 77)).body["target"]
        assertEquals(0, BigDecimal(-3).compareTo(changed["weightChangeKg"].decimalValue()))
        // Aynı gün yeniden girilen kilo tek kayıttır ve hoca da görür.
        val seen = t.get("/api/relationships/$rel/measurements", trainer).body
        assertEquals(1, seen.size())
        assertEquals(77, seen[0]["weightKg"].asInt())
        assertTrue(seen[0]["byStudent"].asBoolean())
        assertEquals(404, t.delete("/api/measurements/${seen[0]["id"].asText()}", trainer).status)
        assertTrue(t.post("/api/nutrition/target/keep", s).body["target"]["weightChangeKg"].isNull)
        // Hocanın sonraki ölçümü en yeni kilo olur.
        t.clock.now = t.clock.now.plusSeconds(60)
        assertEquals(201, t.post("/api/relationships/$rel/measurements", trainer, mapOf("weightKg" to 81)).status)
        val weight = t.get("/api/nutrition", s).body["weight"]
        assertEquals(81, weight["weightKg"].asInt())
        assertFalse(weight["enteredByStudent"].asBoolean())
        // Öğrenci aynı gün yeniden girince hocanın ölçümü değişmez.
        t.clock.now = t.clock.now.plusSeconds(60)
        assertEquals(78, t.post("/api/nutrition/weight", s, mapOf("weightKg" to 78)).body["weight"]["weightKg"].asInt())
        assertEquals(listOf(78, 81), t.get("/api/relationships/$rel/measurements", trainer).body.map { it["weightKg"].asInt() }.sorted())
    }

    @Test
    fun `eski hocanin hedefi yeni hocada ve hocasiz ogrencide de ayni birakilabilir`() {
        val s = student()
        val (trainer, rel) = connect(s)
        val (other, otherRel) = connect(s)
        fun change() = t.get("/api/nutrition", s).body["target"]["weightChangeKg"]
        fun weigh(kg: Int) = t.post("/api/nutrition/weight", s, mapOf("weightKg" to kg))
        t.put("/api/nutrition", s, setup + ("relationshipId" to rel))
        assertEquals(200, t.put("/api/relationships/$rel/nutrition/target", trainer, mapOf("kcal" to 2100, "proteinG" to 140)).status)

        // Takip eden hoca varken soru hocaya sorulur, öğrenciye değil; öğrenci hocanın yerine yanıtlayamaz.
        weigh(76)
        assertTrue(change().isNull)
        assertEquals(404, t.post("/api/nutrition/target/keep", s).status)

        t.put("/api/nutrition/sharing", s, mapOf("relationshipId" to otherRel))
        val url = "/api/relationships/$otherRel/nutrition"
        assertEquals(-4, t.get(url, other).body["target"]["weightChangeKg"].asInt())
        val kept = t.post("$url/target/keep", other)
        assertEquals(200, kept.status, kept.body.toString())
        assertTrue(kept.body["target"]["weightChangeKg"].isNull)

        // Takip eden hoca kalmayınca soru öğrenciye geçer.
        t.post("/api/relationships/$otherRel/end", s)
        weigh(72)
        assertEquals(-4, change().asInt())
        assertEquals(200, t.post("/api/nutrition/target/keep", s).status)
        assertTrue(change().isNull)
    }

    @Test
    fun `hedef elle degistirilir, karbonhidrat kalan kaloridir`() {
        val s = student()
        val (trainer, rel) = connect(s)
        fun macros(n: com.fasterxml.jackson.databind.JsonNode) = listOf("kcal", "proteinG", "fatG", "carbG").map { n[it].asInt() }
        val manual = mapOf("kcal" to 2500, "proteinG" to 150, "fatG" to 80)
        assertEquals("nutrition_not_started", code(t.put("/api/nutrition/target", s, manual)))
        // 2350 kcal: protein 128 g, yağ %30 = 78 g, kalan 1136 kcal = 284 g karbonhidrat.
        val start = t.put("/api/nutrition", s, setup).body
        assertEquals(listOf(2350, 128, 78, 284), macros(start["target"]))
        assertEquals(macros(start["target"]), macros(start["suggestion"]))
        val id = start["target"]["id"].asText()
        t.post("/api/relationships/$rel/nutrition/target/approve", trainer, mapOf("targetId" to id))

        // Aynı değerler yeniden onaya gitmez, değişen gider; öneri değişmez.
        assertEquals("approved", t.put("/api/nutrition/target", s, mapOf("kcal" to 2350, "proteinG" to 128, "fatG" to 78)).body["target"]["approval"].asText())
        val changed = t.put("/api/nutrition/target", s, manual).body
        assertEquals(listOf(2500, 150, 80, 295), macros(changed["target"]))
        assertEquals("pending", changed["target"]["approval"].asText())
        assertEquals(2350, changed["suggestion"]["kcal"].asInt())

        assertEquals("kcal_too_low", code(t.put("/api/nutrition/target", s, manual + ("kcal" to 1400))))
        assertEquals("invalid_fat", code(t.put("/api/nutrition/target", s, manual + ("fatG" to 5))))
        assertEquals("invalid_macros", code(t.put("/api/nutrition/target", s, mapOf("kcal" to 1500, "proteinG" to 250, "fatG" to 80))))
        assertEquals(listOf(2000, 120, 60, 245), macros(t.put("/api/relationships/$rel/nutrition/target", trainer, mapOf("kcal" to 2000, "proteinG" to 120, "fatG" to 60)).body["target"]))

        t.put("/api/nutrition", s, setup + ("healthRisk" to true))
        assertEquals("target_blocked", code(t.put("/api/nutrition/target", s, manual)))
        assertTrue(t.get("/api/nutrition", s).body["suggestion"].isNull)
    }

    @Test
    fun `boyun tek yeri profildir`() {
        val s = student()
        val (trainer, rel) = connect(s)
        fun height(node: com.fasterxml.jackson.databind.JsonNode) = node["heightCm"].takeUnless { it.isNull }?.decimalValue()?.toDouble()
        t.put("/api/nutrition", s, setup)
        assertEquals(180.0, height(t.get("/api/me", s).body))
        assertEquals(181.5, height(t.patch("/api/me", s, mapOf("heightCm" to "181,5")).body))
        assertEquals(181.5, height(t.get("/api/nutrition", s).body))
        assertEquals(181.5, height(t.get("/api/relationships/$rel/profile", trainer).body))
        assertEquals("invalid_height", code(t.patch("/api/me", s, mapOf("heightCm" to "18"))))
        // Başka bir alan değişince boy kalır; hocanınki öğrenciye görünmez.
        assertEquals(181.5, height(t.patch("/api/me", s, mapOf("displayName" to "Ada")).body))
        t.patch("/api/me", trainer, mapOf("healthDataConsent" to true, "heightCm" to "175"))
        assertEquals(null, height(t.get("/api/relationships/$rel/profile", s).body))
        // Eski sürüm boyu ölçümle gönderir: bugünkü profili günceller, geçmiş tarihli olan güncellemez.
        t.post("/api/relationships/$rel/measurements", trainer, mapOf("heightCm" to 170, "measuredOn" to today.minusDays(5).toString()))
        assertEquals(181.5, height(t.get("/api/me", s).body))
        t.post("/api/relationships/$rel/measurements", trainer, mapOf("heightCm" to 182))
        assertEquals(182.0, height(t.get("/api/me", s).body))
        // Yetişkinde ölçüme boy eklenmez, büyüme çağında o günkü boy saklanır.
        assertEquals(null, height(t.post("/api/relationships/$rel/measurements", trainer, mapOf("weightKg" to 80)).body))
        val young = student(age = 15)
        val (youngTrainer, youngRel) = connect(young)
        t.patch("/api/me", young, mapOf("heightCm" to "160"))
        assertEquals(160.0, height(t.post("/api/relationships/$youngRel/measurements", youngTrainer, mapOf("weightKg" to 50)).body))
        // Rıza geri alınınca silinir, rızasız kaydedilemez.
        assertEquals(null, height(t.patch("/api/me", s, mapOf("healthDataConsent" to false)).body))
        assertEquals("health_consent_required", code(t.patch("/api/me", s, mapOf("heightCm" to "180"))))
    }

    @Test
    fun `takip baslatmayan ogrenci de kilosunu girer`() {
        val s = student()
        val (trainer, rel) = connect(s)
        val saved = t.post("/api/nutrition/weight", s, mapOf("weightKg" to 70)).body
        assertFalse(saved["active"].asBoolean())
        assertEquals(70, saved["weight"]["weightKg"].asInt())
        assertEquals(1, t.get("/api/relationships/$rel/measurements", trainer).body.size())
    }

    @Test
    fun `duzeltme yalnizca kisiyi ve sonraki kayitlari etkiler`() {
        val s = student()
        val other = student()
        t.put("/api/nutrition", s, setup)
        val soup = food(s, "Mercimek çorbası")
        val id = soup["id"].asText()
        val bowl = soup["portions"].first { it["label"].asText() == "1 kase" }["id"].asText()
        val logged = t.post("/api/nutrition/log", s, mapOf("meal" to "dinner", "foodId" to id, "portionId" to bowl, "count" to 1.5))
        assertEquals(201, logged.status, logged.body.toString())
        assertEquals(375, logged.body["grams"].asInt())
        val before = t.get("/api/nutrition/days/$today", s).body["totals"]["kcal"].asInt()

        val fixed = t.put("/api/foods/$id", s, mapOf("kcal" to 90)).body
        assertNotEquals(id, fixed["id"].asText())
        assertEquals(id, fixed["correctionOf"].asText())
        assertEquals(2, fixed["portions"].size())
        assertEquals(1, t.get("/api/foods", s).body.count { it["name"].asText() == "Mercimek çorbası" })
        assertEquals(90, food(s, "Mercimek çorbası")["kcal"].asInt())
        assertEquals(80, food(other, "Mercimek çorbası")["kcal"].asInt())
        assertEquals(before, t.get("/api/nutrition/days/$today", s).body["totals"]["kcal"].asInt())
        assertEquals(404, t.put("/api/foods/${fixed["id"].asText()}", other, mapOf("kcal" to 10)).status)

        assertEquals(204, t.delete("/api/foods/${fixed["id"].asText()}", s).status)
        assertEquals(80, food(s, "Mercimek çorbası")["kcal"].asInt())
        assertEquals(404, t.delete("/api/foods/$id", s).status)
        assertEquals("invalid_macros", code(t.post("/api/foods", s, mapOf("name" to "X", "kcal" to 100, "proteinG" to 60, "fatG" to 60))))
        assertEquals(201, t.post("/api/foods", s, mapOf("name" to "Annemin böreği", "kcal" to 300)).status)
    }

    @Test
    fun `gun kopyalanir, kayit duzenlenir, baskasininki gorunmez`() {
        val s = student()
        t.put("/api/nutrition", s, setup)
        val egg = food(s, "Haşlanmış yumurta")["id"].asText()
        val yesterday = today.minusDays(1)
        assertEquals("nothing_to_copy", code(t.post("/api/nutrition/days/$today/copy", s)))
        val id = t.post("/api/nutrition/log", s, mapOf("date" to yesterday.toString(), "meal" to "breakfast", "foodId" to egg, "grams" to 100)).body["id"].asText()
        assertEquals(155, t.post("/api/nutrition/days/$today/copy", s).body["totals"]["kcal"].asInt())
        assertEquals(1, t.get("/api/nutrition/recent", s).body.size())
        assertEquals(310, t.put("/api/nutrition/log/$id", s, mapOf("grams" to 200)).body["kcal"].asInt())
        assertEquals(404, t.delete("/api/nutrition/log/$id", student()).status)
        assertEquals(204, t.delete("/api/nutrition/log/$id", s).status)
        assertEquals("invalid_date", code(t.post("/api/nutrition/log", s, mapOf("date" to today.plusDays(1).toString(), "meal" to "lunch", "foodId" to egg, "grams" to 1))))
    }

    @Test
    fun `takibi birakinca gecmis kalir, riza geri alininca her sey silinir`() {
        val s = student()
        val (trainer, rel) = connect(s)
        t.put("/api/nutrition", s, setup)
        t.post("/api/foods", s, mapOf("name" to "Benim yemeğim", "kcal" to 100))
        t.post("/api/nutrition/log", s, mapOf("meal" to "lunch", "foodId" to food(s, "Benim yemeğim")["id"].asText(), "grams" to 100))
        assertFalse(t.delete("/api/nutrition", s).body["active"].asBoolean())
        assertFalse(t.get("/api/relationships/$rel/nutrition", trainer).body["following"].asBoolean())
        assertEquals(1, t.get("/api/nutrition/days/$today", s).body["entries"].size())

        t.patch("/api/me", s, mapOf("healthDataConsent" to false))
        assertEquals(0, t.get("/api/nutrition/days/$today", s).body["entries"].size())
        assertTrue(t.get("/api/nutrition", s).body["goal"].isNull)
        assertFalse(t.get("/api/foods", s).body.any { it["name"].asText() == "Benim yemeğim" })

        val leaving = student()
        t.put("/api/nutrition", leaving, setup)
        assertEquals(204, t.delete("/api/me", leaving).status)
        assertEquals(0, t.database.dsl.fetchCount(app.pt.db.generated.Tables.NUTRITION_PROFILES, app.pt.db.generated.Tables.NUTRITION_PROFILES.USER_ID.`in`(
            t.database.dsl.select(app.pt.db.generated.Tables.USERS.ID).from(app.pt.db.generated.Tables.USERS).where(app.pt.db.generated.Tables.USERS.DELETED_AT.isNotNull),
        )))
    }

    @Test
    fun `canlida hoca yetkisi acikca verilmedikce kapalidir`() {
        val env = mapOf("DATABASE_URL" to "postgresql://u:p@localhost/db")
        assertTrue(AppConfig.fromEnv(env).nutritionTrainerTargets)
        assertFalse(AppConfig.fromEnv(env + ("APP_ENV" to "production")).nutritionTrainerTargets)
        assertTrue(AppConfig.fromEnv(env + mapOf("APP_ENV" to "production", "NUTRITION_TRAINER_TARGETS" to "true")).nutritionTrainerTargets)
    }
}

/** Hukukçu onayı gelmezse: hoca hedefi görür, koyamaz, onaylayamaz. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NutritionTrainerTargetsOffTest {
    @Test
    fun `yetki kapaliyken onay istenmez`() {
        TestApp(nutritionTrainerTargets = false).use { t ->
            val s = "kapali@ornek.com"
            t.patch("/api/me", s, mapOf("gender" to "female", "birthDate" to "1995-05-05", "healthDataConsent" to true))
            val code = t.createInvite("kapali-hoca@ornek.com").body["code"].asText()
            val rel = t.post("/api/invites/accept", s, mapOf("code" to code)).body["id"].asText()
            val saved = t.put("/api/nutrition", s, mapOf("goal" to "keep", "activity" to "low", "healthRisk" to false, "heightCm" to 165, "weightKg" to 60)).body
            assertEquals("none", saved["target"]["approval"].asText())
            val seen = t.get("/api/relationships/$rel/nutrition", "kapali-hoca@ornek.com").body
            assertTrue(seen["target"]["kcal"].asInt() > 0)
            assertFalse(seen["canSetTarget"].asBoolean())
            assertEquals(403, t.put("/api/relationships/$rel/nutrition/target", "kapali-hoca@ornek.com", mapOf("kcal" to 2000, "proteinG" to 100)).status)
        }
    }
}
