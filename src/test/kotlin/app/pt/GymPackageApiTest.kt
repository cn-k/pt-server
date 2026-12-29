package app.pt

import app.pt.db.generated.Tables.GYMS
import app.pt.db.generated.Tables.GYM_MEMBERS
import app.pt.db.generated.Tables.NOTIFICATION_OUTBOX
import app.pt.db.generated.Tables.ORGANIZATIONS
import app.pt.sessions.SessionRules
import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.net.URLEncoder
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.UUID

/** Paketleri salonun sattığı düzen: ayar, hoca istisnası, tek yetkili taraf ve hocalar arası aktarma. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GymPackageApiTest {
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

    private data class Gym(val id: String, val name: String, val manager: String, val trainerCode: String, val studentCode: String)

    private fun userId(email: String) = t.get("/api/me", email).body["id"].asText()

    /** Yöneticisi olan, henüz hocası ve üyesi olmayan şube. */
    private fun gym(manager: String = "paket-yonetici${++counter}@ornek.com"): Gym {
        val n = ++counter
        t.readyToInvite(manager)
        val orgId = UUID.randomUUID()
        val id = UUID.randomUUID()
        val name = "Salon %04d".format(n)
        t.database.dsl.insertInto(ORGANIZATIONS).set(ORGANIZATIONS.ID, orgId).set(ORGANIZATIONS.NAME, "Kurum $n").execute()
        t.database.dsl.insertInto(GYMS).set(GYMS.ID, id).set(GYMS.ORGANIZATION_ID, orgId).set(GYMS.NAME, name).execute()
        t.database.dsl.insertInto(GYM_MEMBERS).set(GYM_MEMBERS.GYM_ID, id)
            .set(GYM_MEMBERS.USER_ID, UUID.fromString(userId(manager))).set(GYM_MEMBERS.ROLE, "manager").execute()
        val trainerCode = t.post("/api/gyms/$id/trainer-invites", manager).body["code"].asText()
        val studentCode = t.post("/api/gyms/$id/student-code", manager).body["code"].asText()
        return Gym("$id", name, manager, trainerCode, studentCode)
    }

    private fun trainer() = "paket-hoca${++counter}@ornek.com"
    private fun student() = "paket-ogrenci${++counter}@ornek.com"

    private fun joinGym(who: String, code: String) {
        val r = t.post("/api/gyms/join", who, mapOf("code" to code, "phone" to "+90 532 000 00 00"))
        assertEquals(200, r.status, r.body.toString())
    }

    private fun connect(trainer: String, student: String): String {
        val code = t.createInvite(trainer).body["code"].asText()
        val r = t.post("/api/invites/accept", student, mapOf("code" to code))
        assertEquals(200, r.status, r.body.toString())
        return r.body["id"].asText()
    }

    private fun rel(id: String, who: String): JsonNode =
        t.get("/api/relationships", who).body.first { it["id"].asText() == id }

    private fun gymOf(id: String, who: String): String? = rel(id, who)["gym"]?.takeIf { !it.isNull }?.get("id")?.asText()

    private fun monday(hour: Int): ZonedDateTime {
        val day = LocalDate.now(SessionRules.ZONE).plusDays(2).with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        return ZonedDateTime.of(day, LocalTime.of(hour, 0), SessionRules.ZONE)
    }

    private fun lesson(relId: String, trainer: String, student: String, at: ZonedDateTime): String {
        val r = t.post("/api/sessions", trainer, mapOf("relationshipId" to relId, "startsAt" to at.toOffsetDateTime().toString()))
        assertEquals(201, r.status, r.body.toString())
        val id = (if (r.body.isArray) r.body[0] else r.body["sessions"]?.get(0) ?: r.body)["id"].asText()
        val accepted = t.post("/api/sessions/$id/respond", student, mapOf("accept" to true))
        assertEquals(200, accepted.status, accepted.body.toString())
        return id
    }

    private fun schedule(who: String): JsonNode {
        fun enc(z: ZonedDateTime) = URLEncoder.encode(z.toOffsetDateTime().toString(), Charsets.UTF_8)
        val r = t.get("/api/gym-schedule?from=${enc(monday(0))}&to=${enc(monday(0).plusDays(1))}", who)
        assertEquals(200, r.status, r.body.toString())
        return r.body
    }

    private fun titles(who: String): List<String> = t.database.dsl.select(NOTIFICATION_OUTBOX.TITLE).from(NOTIFICATION_OUTBOX)
        .where(NOTIFICATION_OUTBOX.USER_ID.eq(UUID.fromString(userId(who)))).fetch(NOTIFICATION_OUTBOX.TITLE)

    private fun students(g: Gym): JsonNode = t.get("/api/gyms/${g.id}/students", g.manager).body

    private fun studentPage(g: Gym, who: String): JsonNode {
        val r = t.get("/api/gyms/${g.id}/students/${userId(who)}", g.manager)
        assertEquals(200, r.status, r.body.toString())
        return r.body
    }

    private fun setGym(id: String, who: String, private: Boolean, gymId: String? = null) =
        t.put("/api/relationships/$id/gym", who, mapOf("private" to private, "gymId" to gymId))

    /** Hocası ve üyesi olan, birbirine bağlı şube. */
    private data class Setup(val g: Gym, val trainer: String, val student: String, val rel: String)

    private fun setup(by: String? = "gym"): Setup {
        val g = gym()
        val (tr, st) = trainer() to student()
        val r = connect(tr, st)
        joinGym(tr, g.trainerCode)
        joinGym(st, g.studentCode)
        if (by != null) assertEquals(204, packagesBy(g, by).status)
        return Setup(g, tr, st, r)
    }

    /** Aynı öğrencinin salondaki ikinci hocası. */
    private fun secondTrainer(s: Setup): Pair<String, String> {
        val tr = trainer()
        val r = connect(tr, s.student)
        joinGym(tr, t.post("/api/gyms/${s.g.id}/trainer-invites", s.g.manager).body["code"].asText())
        return tr to r
    }

    private fun packagesBy(g: Gym, by: String, who: String = g.manager) = t.put("/api/gyms/${g.id}/packages-by", who, mapOf("by" to by))
    private fun trainerBy(s: Setup, by: String) =
        t.put("/api/gyms/${s.g.id}/trainers/${userId(s.trainer)}/packages-by", s.g.manager, mapOf("by" to by))

    private val pkg = mapOf("credits" to 10, "price" to 9000, "note" to "ocak")
    private fun sell(s: Setup, body: Map<String, Any> = pkg, who: String = s.g.manager, rel: String = s.rel) =
        t.post("/api/gyms/${s.g.id}/relationships/$rel/packages", who, body)

    private fun credits(rel: String, who: String): JsonNode = t.get("/api/relationships/$rel/credits", who).body
    private fun work(s: Setup, rel: String = s.rel): JsonNode =
        students(s.g).single { it["student"]["id"].asText() == userId(s.student) }["work"].single { it["relationshipId"].asText() == rel }
    private fun code(r: Response) = r.body["error"]?.let { if (it.isTextual) it.asText() else it["code"]?.asText() } ?: r.body["code"]?.asText()

    @Test
    fun `basta hoca girer, ayar degisince yalnizca salon ekler`() {
        val s = setup(by = null)
        assertEquals("trainer", work(s)["packagesBy"].asText())
        assertEquals(409, sell(s).status)
        assertEquals(201, t.post("/api/relationships/${s.rel}/packages", s.trainer, pkg).status)

        assertEquals(204, packagesBy(s.g, "gym").status)
        assertEquals(1, titles(s.trainer).count { it == "Paketleri artık salon giriyor" })
        val refused = t.post("/api/relationships/${s.rel}/packages", s.trainer, pkg)
        assertEquals(409, refused.status)
        assertEquals("gym_sells_packages", code(refused), refused.body.toString())
        assertEquals(204, sell(s).status)
        assertEquals("gym", work(s)["packagesBy"].asText())
        assertEquals(s.g.name, credits(s.rel, s.trainer)["packagesBy"]["name"].asText())

        // Eski paket hocada kalır: hoca düzenler, yönetici düzenleyemez.
        val old = credits(s.rel, s.trainer)["packages"].single { it["gym"].isNull }["id"].asText()
        assertEquals(200, t.put("/api/packages/$old/payment", s.trainer, mapOf("paid" to true)).status)
        assertEquals(404, t.put("/api/packages/$old/payment", s.g.manager, mapOf("paid" to false)).status)
    }

    @Test
    fun `salonun paketini hoca degistiremez, ucretini gormez, geliri sayilmaz`() {
        val s = setup()
        assertEquals(204, sell(s).status)
        val own = credits(s.rel, s.trainer)["packages"].single()
        val id = own["id"].asText()
        assertTrue(own["price"].isNull && own["note"].isNull)
        assertEquals(9000, credits(s.rel, s.student)["packages"].single()["price"].asInt())
        assertEquals(9000, work(s)["packages"].single()["price"].asInt())
        assertEquals("ocak", work(s)["packages"].single()["note"].asText())

        assertEquals(403, t.put("/api/packages/$id/payment", s.trainer, mapOf("paid" to true)).status)
        assertEquals(403, t.post("/api/packages/$id/adjust", s.trainer, mapOf("amount" to -1)).status)
        assertEquals(403, t.post("/api/packages/$id/close", s.trainer).status)
        assertEquals(403, t.post("/api/packages/$id/close", s.student).status)
        assertEquals(404, t.post("/api/packages/$id/close", gym().manager).status)
        assertEquals(0, t.get("/api/me/summary", s.trainer).body["packagesSold"].asInt())

        assertEquals(204, t.put("/api/packages/$id/payment", s.g.manager, mapOf("paid" to true)).status)
        assertEquals(204, t.post("/api/packages/$id/adjust", s.g.manager, mapOf("amount" to -1)).status)
        assertTrue(credits(s.rel, s.trainer)["packages"].single()["paid"].asBoolean())
        assertEquals(9, credits(s.rel, s.trainer)["remaining"].asInt())

        // Dersler salonun paketinden kendiliğinden düşer.
        lesson(s.rel, s.trainer, s.student, monday(10))
        assertEquals(8, work(s)["remaining"].asInt())
        assertEquals(204, t.post("/api/packages/$id/close", s.g.manager).status)
        assertEquals(0, credits(s.rel, s.trainer)["remaining"].asInt())
    }

    @Test
    fun `hoca istisnasi sube ayari degisse de kalir`() {
        val s = setup()
        assertEquals(204, trainerBy(s, "trainer").status)
        assertEquals(201, t.post("/api/relationships/${s.rel}/packages", s.trainer, pkg).status)
        assertEquals(409, sell(s).status)
        packagesBy(s.g, "trainer")
        packagesBy(s.g, "gym")
        val detail = t.get("/api/gyms/${s.g.id}", s.g.manager).body
        assertEquals("gym", detail["packagesBy"].asText())
        assertEquals("trainer", detail["packagesByTrainer"][userId(s.trainer)].asText())
        assertEquals(204, trainerBy(s, "gym").status)
        assertEquals(204, sell(s).status)

        assertEquals(403, packagesBy(s.g, "trainer", who = s.trainer).status)
        assertEquals(400, packagesBy(s.g, "baska").status)
        assertEquals(0, t.get("/api/gyms/${s.g.id}", s.trainer).body["packagesByTrainer"].size())
        assertEquals(404, sell(s, who = s.trainer).status)
    }

    @Test
    fun `salonun paketi surerken ozel ogrenci yapilamaz, hoca salondan ayrilamaz`() {
        val s = setup()
        assertEquals(204, sell(s).status)
        val refused = setGym(s.rel, s.trainer, private = true)
        assertEquals(409, refused.status)
        assertEquals("has_gym_packages", code(refused), refused.body.toString())
        assertEquals(200, setGym(s.rel, s.trainer, private = false).status)
        assertEquals(409, t.post("/api/gyms/${s.g.id}/leave", s.trainer, mapOf("role" to "trainer")).status)
        assertEquals(409, t.delete("/api/gyms/${s.g.id}/members/${userId(s.trainer)}?role=trainer", s.g.manager).status)

        t.post("/api/packages/${work(s)["packages"].single()["id"].asText()}/close", s.g.manager)
        assertEquals(200, setGym(s.rel, s.trainer, private = true).status)
        assertEquals(204, t.delete("/api/gyms/${s.g.id}/members/${userId(s.trainer)}?role=trainer", s.g.manager).status)
    }

    @Test
    fun `kalan hak baska hocaya aktarilir, ucret ve odeme ilk pakette kalir`() {
        val s = setup()
        val (tr2, r2) = secondTrainer(s)
        assertEquals(204, sell(s, pkg + ("paid" to true)).status)
        val id = work(s)["packages"].single()["id"].asText()
        t.post("/api/packages/$id/adjust", s.g.manager, mapOf("amount" to -3))
        lesson(s.rel, s.trainer, s.student, monday(10))
        lesson(r2, tr2, s.student, monday(12))
        fun transfer(pkgId: String, to: String, who: String = s.g.manager) =
            t.post("/api/packages/$pkgId/transfer", who, mapOf("relationshipId" to to))

        val other = setup()
        assertEquals(400, transfer(id, other.rel).status)
        assertEquals(400, transfer(id, s.rel).status)
        assertEquals(403, transfer(id, r2, s.trainer).status)
        assertEquals(204, transfer(id, r2).status)
        assertEquals(409, transfer(id, r2).status)

        // 10 - 3 = 7 hak (planlı dersinki dahil) geçti; yeni hocanın planlı dersine 1 hak ayrıldı.
        assertEquals(0, credits(s.rel, s.trainer)["remaining"].asInt())
        assertEquals(1, credits(s.rel, s.trainer)["uncoveredUpcoming"].asInt())
        val moved = work(s, r2)["packages"].single()
        assertEquals(listOf(7, 6, 1), listOf("totalCredits", "remaining", "reserved").map { moved[it].asInt() })
        assertTrue(moved["transferred"].asBoolean() && moved["price"].isNull && moved["paid"].asBoolean())
        assertTrue(work(s)["packages"].single()["moved"].asBoolean() && !moved["moved"].asBoolean())
        assertEquals(9000, work(s)["packages"].single()["price"].asInt())

        // Ödeme iki yerde de aynı kaydı değiştirir; paket geri de aktarılabilir.
        assertEquals(204, t.put("/api/packages/${moved["id"].asText()}/payment", s.g.manager, mapOf("paid" to false)).status)
        assertTrue(!work(s)["packages"].single()["paid"].asBoolean())
        assertEquals(204, transfer(moved["id"].asText(), s.rel).status)
        assertEquals(6, credits(s.rel, s.trainer)["remaining"].asInt())
        assertEquals(1, titles(tr2).count { it == "Sana paket aktarıldı" })
    }

    @Test
    fun `calisma bitse ya da uye ayrilsa da salon sattigi paketi gorur`() {
        val s = setup()
        val (_, r2) = secondTrainer(s)
        assertEquals(204, sell(s).status)
        val id = work(s)["packages"].single()["id"].asText()
        assertEquals(200, t.post("/api/relationships/${s.rel}/end", s.trainer).status)
        val ended = work(s)
        assertTrue(!ended["linked"].asBoolean())
        assertEquals(10, ended["remaining"].asInt())
        assertEquals(204, t.post("/api/packages/$id/transfer", s.g.manager, mapOf("relationshipId" to r2)).status)

        // Üye ayrılır: paketi bitene kadar eski üye olarak kalır, telefonu görünmez.
        t.patch("/api/me", s.student, mapOf("phone" to "05551112233"))
        assertEquals(204, t.post("/api/gyms/${s.g.id}/leave", s.student, mapOf("role" to "student")).status)
        val page = studentPage(s.g, s.student)
        assertTrue(page["student"]["former"].asBoolean() && page["phone"].isNull)
        val moved = work(s, r2)["packages"].single()["id"].asText()
        assertEquals(204, t.post("/api/packages/$moved/close", s.g.manager).status)
        assertEquals(0, students(s.g).size())
        assertEquals(404, t.get("/api/gyms/${s.g.id}/students/${userId(s.student)}", s.g.manager).status)
    }

    @Test
    fun `salonun sattigi paket hocanin ozel ogrencisinin ders istegini kisitlamaz`() {
        val s = setup()
        val (own, member) = student() to student()
        val ownRel = connect(s.trainer, own)
        val memberRel = connect(s.trainer, member)
        joinGym(member, s.g.studentCode)
        assertEquals(204, sell(s).status)
        fun request(who: String, rel: String, hour: Int) =
            t.post("/api/sessions", who, mapOf("relationshipId" to rel, "startsAt" to monday(hour).toOffsetDateTime().toString()))
        assertEquals(201, request(own, ownRel, 10).status)
        assertEquals("no_credit", code(request(member, memberRel, 12)))
        assertEquals(201, request(s.student, s.rel, 14).status)
        assertTrue(!rel(ownRel, own)["trainerUsesPackages"].asBoolean() && rel(memberRel, member)["trainerUsesPackages"].asBoolean())
    }

    private fun month(z: ZonedDateTime = ZonedDateTime.ofInstant(t.clock.now, SessionRules.ZONE)) = java.time.YearMonth.from(z).toString()

    private fun report(g: Gym, month: String, who: String = g.manager, gymId: String? = g.id): JsonNode {
        val r = t.get("/api/gym-reports?month=$month${gymId?.let { "&gymId=$it" } ?: ""}", who)
        assertEquals(200, r.status, r.body.toString())
        return r.body
    }

    @Test
    fun `aylik rapor satisi, tahsilati ve hoca paketlerini ayri sayar`() {
        val s = setup(by = null)
        val (_, r2) = secondTrainer(s)
        val now = month()
        assertEquals(201, t.post("/api/relationships/${s.rel}/packages", s.trainer, mapOf("credits" to 5, "price" to 1000)).status)
        packagesBy(s.g, "gym")
        assertEquals(204, sell(s, pkg + ("paid" to true)).status)
        assertEquals(204, sell(s, mapOf("credits" to 8, "price" to 6000)).status)
        assertEquals(204, sell(s, mapOf("credits" to 1)).status)
        val paid = work(s)["packages"].single { it["totalCredits"].asInt() == 10 }["id"].asText()
        assertEquals(204, t.post("/api/packages/$paid/transfer", s.g.manager, mapOf("relationshipId" to r2)).status)

        val body = report(s.g, now)
        val money = body["money"]
        assertEquals(listOf(9000, 1, 3, 15000, 6000, 1, 1, 1000), listOf(
            "collected", "collectedPackages", "soldPackages", "soldAmount", "unpaidAmount", "withoutPrice", "trainerPackages", "trainerAmount",
        ).map { money[it].asInt() })
        assertEquals(setOf(userId(s.student)), money["unpaid"].map { it["student"]["id"].asText() }.toSet())
        assertEquals(24, body["credits"]["sold"].asInt())
        // Aktarılan paket bitmiş sayılmaz.
        assertEquals(0, body["renewals"]["ended"].asInt())
        assertEquals(listOf(1, 4, 24), listOf("members", "openPackages", "remainingCredits").map { body["today"][it].asInt() })
        assertEquals(9000, body["trainers"].single { it["trainer"]["id"].asText() == userId(s.trainer) }["collected"].asInt())

        // Bütün şubeler: yönettiği tek şube aynı sonucu verir; başkası göremez.
        assertEquals(money, report(s.g, now, gymId = null)["money"])
        assertEquals(404, t.get("/api/gym-reports?gymId=${s.g.id}", s.trainer).status)
        assertEquals(404, t.get("/api/gym-reports?gymId=${s.g.id}", gym().manager).status)
        assertEquals(400, t.get("/api/gym-reports?month=2026-13", s.g.manager).status)
        val months = t.get("/api/gym-reports/months", s.g.manager).body
        assertEquals(listOf(now to 9000), months.map { it["month"].asText() to it["collected"].asInt() })
    }

    @Test
    fun `biten paket yenilendi, bekliyor ya da yenilenmedi sayilir`() {
        val s = setup()
        assertEquals(204, sell(s).status)
        t.clock.now = t.clock.now.plus(Duration.ofMinutes(1))
        val now = month()
        t.post("/api/packages/${work(s)["packages"].single()["id"].asText()}/close", s.g.manager)
        fun counts() = report(s.g, now)["renewals"].let { listOf(it["ended"].asInt(), it["renewed"].asInt(), it["waiting"].size(), it["lost"].size()) }
        assertEquals(listOf(1, 0, 1, 0), counts())
        val closedAt = t.clock.now
        t.clock.now = closedAt.plus(Duration.ofDays(20))
        assertEquals(listOf(1, 0, 0, 1), counts())
        assertTrue(month() == now || report(s.g, now)["today"].isNull)
        t.clock.now = closedAt.plus(Duration.ofDays(3))
        assertEquals(204, sell(s).status)
        assertEquals(listOf(1, 1, 0, 0), counts())
    }

    @Test
    fun `uye ayrilinca ya da ozel yapilinca gecmis ayin ders sayisi degismez`() {
        val s = setup(by = null)
        lesson(s.rel, s.trainer, s.student, monday(10))
        val m = month(monday(10))
        t.clock.now = monday(22).toInstant()
        t.sessions.completePastSessions()
        fun lessons() = report(s.g, m).let { listOf(it["lessons"]["lessons"].asInt(), it["members"]["attending"].asInt()) }
        assertEquals(listOf(1, 1), lessons())
        assertEquals(200, setGym(s.rel, s.trainer, private = true).status)
        assertEquals(listOf(1, 1), lessons())
        // Yönetici dersin kendisini artık görmez; yeniden bağlanınca ders iki kez sayılmaz.
        assertEquals(0, studentPage(s.g, s.student)["lessons"].size())
        assertEquals(200, setGym(s.rel, s.trainer, private = false).status)
        assertEquals(listOf(1, 1), lessons())
        assertEquals(204, t.post("/api/gyms/${s.g.id}/leave", s.student, mapOf("role" to "student")).status)
        assertEquals(listOf(1, 1), lessons())
        val months = t.get("/api/gym-reports/months?gymId=${s.g.id}", s.g.manager).body
        assertEquals(1, months.single { it["month"].asText() == m }["lessons"].asInt())
    }

    @Test
    fun `hoca ogrencisinin yalnizca ortak salondaki grup derslerini gorur`() {
        val s = setup(by = null)
        val other = gym()
        joinGym(s.student, other.studentCode)
        val otherTrainer = trainer()
        joinGym(otherTrainer, other.trainerCode)
        fun gymClass(g: Gym, trainer: String, hour: Int) {
            val id = t.post(
                "/api/gyms/${g.id}/classes", g.manager,
                mapOf("title" to g.name, "startsAt" to monday(hour).toOffsetDateTime().toString(), "capacity" to 4, "trainerId" to userId(trainer)),
            ).body["id"].asText()
            assertEquals(200, t.post("/api/classes/$id/join", s.student).status)
        }
        gymClass(s.g, s.trainer, 9)
        gymClass(other, otherTrainer, 12)
        lesson(s.rel, s.trainer, s.student, monday(15))
        fun visits(who: String) = t.get("/api/relationships/${s.rel}/visits", who)
        assertEquals(listOf(s.g.name), visits(s.trainer).body["classes"].map { it["title"].asText() })
        assertEquals(setOf(s.g.name, other.name), visits(s.student).body["classes"].map { it["title"].asText() }.toSet())
        assertEquals("scheduled", visits(s.trainer).body["lessons"].single()["status"].asText())
        assertEquals(404, visits(s.g.manager).status)
        assertEquals(200, setGym(s.rel, s.trainer, private = true).status)
        assertTrue(visits(s.trainer).body["classes"].isNull)
    }

    private fun history(id: String, who: String) = t.get("/api/packages/$id/history", who)
    private fun payments(id: String, who: String) = history(id, who).body
        .filter { it["kind"].asText() in listOf("paid", "unpaid") }
        .map { it["kind"].asText() to it["actor"].takeIf { a -> !a.isNull }?.asText() }

    @Test
    fun `odemeyi kimin aldigi ve geri aldigi gecmiste kalir, adini yalnizca yonetici gorur`() {
        val s = setup()
        assertEquals(204, sell(s, pkg + ("paid" to true)).status)
        val id = work(s)["packages"][0]["id"].asText()
        val name = t.get("/api/me", s.g.manager).body["displayName"].asText()
        fun pay(paid: Boolean) {
            t.clock.now = t.clock.now.plusSeconds(60)
            assertEquals(204, t.put("/api/packages/$id/payment", s.g.manager, mapOf("paid" to paid)).status)
        }
        pay(true) // zaten ödenmiş: yeni kayıt oluşmaz
        pay(false)
        pay(true)

        assertEquals(listOf("paid" to name, "unpaid" to name, "paid" to name), payments(id, s.g.manager))
        assertEquals(listOf("paid" to null, "unpaid" to null, "paid" to null), payments(id, s.trainer))
        assertEquals(3, payments(id, s.student).size)
        assertEquals(10, credits(s.rel, s.student)["remaining"].asInt())
        assertEquals(404, history(id, gym().manager).status)

        // Hocanın kendi paketinin geçmişini yönetici açamaz.
        assertEquals(204, packagesBy(s.g, "trainer").status)
        assertEquals(201, t.post("/api/relationships/${s.rel}/packages", s.trainer, pkg + ("paid" to true)).status)
        val own = credits(s.rel, s.trainer)["packages"].single { it["gym"].isNull }["id"].asText()
        assertEquals(404, history(own, s.g.manager).status)
        assertEquals(1, payments(own, s.trainer).count { it.second != null })
    }

    @Test
    fun `aktarilan pakette odeme gecmisi ilk paketten gelir`() {
        val s = setup()
        val (_, other) = secondTrainer(s)
        assertEquals(204, sell(s).status)
        val old = work(s)["packages"][0]["id"].asText()
        val moved = t.post("/api/packages/$old/transfer", s.g.manager, mapOf("relationshipId" to other))
        assertEquals(204, moved.status, moved.body.toString())
        val new = work(s, other)["packages"].single { it["transferred"].asBoolean() }["id"].asText()
        assertEquals(204, t.put("/api/packages/$new/payment", s.g.manager, mapOf("paid" to true)).status)
        assertEquals(listOf("paid"), payments(new, s.g.manager).map { it.first })
        assertEquals(listOf("paid"), payments(old, s.g.manager).map { it.first })
    }

    private fun managerInbox(who: String) = t.get("/api/me/notifications?profile=manager", who).body.map { it["title"].asText() }
    private fun pushed(who: String, title: String) = t.database.dsl.fetchExists(
        NOTIFICATION_OUTBOX,
        NOTIFICATION_OUTBOX.USER_ID.eq(UUID.fromString(userId(who))).and(NOTIFICATION_OUTBOX.TITLE.eq(title)).and(NOTIFICATION_OUTBOX.SENT_AT.isNull),
    )

    @Test
    fun `ayrilani yonetici, cikarilani kendisi ogrenir`() {
        val s = setup()
        fun nameOf(who: String) = t.get("/api/me", who).body["displayName"].asText()
        assertEquals(204, t.post("/api/gyms/${s.g.id}/leave", s.student, mapOf("role" to "student")).status)
        assertEquals(204, t.post("/api/gyms/${s.g.id}/leave", s.trainer, mapOf("role" to "trainer")).status)
        val (studentLeft, trainerLeft) = "${nameOf(s.student)} salondan ayrıldı" to "${nameOf(s.trainer)} salondan ayrıldı"
        assertTrue(managerInbox(s.g.manager).containsAll(listOf(studentLeft, trainerLeft)))
        assertTrue(pushed(s.g.manager, trainerLeft))
        assertTrue(!pushed(s.g.manager, studentLeft))

        val (tr, st) = trainer() to student()
        joinGym(tr, t.post("/api/gyms/${s.g.id}/trainer-invites", s.g.manager).body["code"].asText())
        joinGym(st, s.g.studentCode)
        assertEquals(204, t.delete("/api/gyms/${s.g.id}/members/${userId(tr)}?role=trainer", s.g.manager).status)
        assertEquals(204, t.delete("/api/gyms/${s.g.id}/members/${userId(st)}?role=student", s.g.manager).status)
        assertEquals(1, titles(tr).count { it == "Artık ${s.g.name} hocası değilsin" })
        assertEquals(1, titles(st).count { it == "${s.g.name} üyeliğin bitti" })

        val gone = student()
        joinGym(gone, s.g.studentCode)
        val title = "${nameOf(gone)} hesabını sildi"
        assertEquals(204, t.delete("/api/me", gone).status)
        assertTrue(title in managerInbox(s.g.manager))
    }

    @Test
    fun `odeme tarihi secilir, tahsilat o ayin raporuna yazilir`() {
        val s = setup()
        val today = LocalDate.ofInstant(t.clock.now, SessionRules.ZONE)
        val lastMonth = today.minusMonths(1)
        fun collected(day: LocalDate) = t.get("/api/gym-reports?gymId=${s.g.id}&month=${day.toString().take(7)}", s.g.manager)
            .body["money"]["collected"].asInt()
        assertEquals(204, sell(s, pkg + mapOf("paid" to true, "paidOn" to "$lastMonth")).status)
        val id = work(s)["packages"][0]["id"].asText()
        fun pay(body: Map<String, Any>) = t.put("/api/packages/$id/payment", s.g.manager, body)
        fun paidOn() = work(s)["packages"][0]["paidOn"].takeIf { !it.isNull }?.asText()
        assertEquals("$lastMonth", paidOn())
        assertEquals(9000 to 0, collected(lastMonth) to collected(today))

        // Tarihsiz istek (eski uygulama) var olan tarihi değiştirmez.
        assertEquals(204, pay(mapOf("paid" to true)).status)
        assertEquals("$lastMonth", paidOn())
        assertEquals(204, pay(mapOf("paid" to true, "paidOn" to "$today")).status)
        assertEquals(0 to 9000, collected(lastMonth) to collected(today))
        val notes = history(id, s.g.manager).body.filter { it["kind"].asText() == "paid" }.map { it["note"].asText() }
        assertEquals(2, notes.size)
        assertTrue(notes.all { it.startsWith("Ödeme tarihi ") }, notes.toString())

        assertEquals("invalid_payment_date", code(pay(mapOf("paid" to true, "paidOn" to "${today.plusDays(1)}"))))
        assertEquals("invalid_payment_date", code(pay(mapOf("paid" to true, "paidOn" to "${today.minusYears(1).minusDays(1)}"))))
        assertEquals(204, pay(mapOf("paid" to false)).status)
        assertEquals(null, paidOn())
    }
}
