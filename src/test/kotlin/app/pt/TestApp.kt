package app.pt

import app.pt.web.AppVersionGate
import app.pt.auth.DevTokenVerifier
import app.pt.config.AppConfig
import app.pt.credits.CreditService
import app.pt.measurements.MeasurementService
import app.pt.gyms.ClassService
import app.pt.gyms.GymManagerService
import app.pt.gyms.GymReportService
import app.pt.gyms.GymScheduleService
import app.pt.gyms.GymService
import app.pt.health.ParqService
import app.pt.programs.ProgressService
import app.pt.config.AuthMode
import app.pt.config.DatabaseUrl
import app.pt.config.DbConfig
import app.pt.db.Database
import app.pt.programs.PersonalWorkoutService
import app.pt.programs.ProgramService
import app.pt.programs.WorkoutService
import app.pt.relationships.InviteService
import app.pt.relationships.RelationshipService
import app.pt.relationships.TrainerNoteService
import app.pt.notifications.NotificationService
import app.pt.nutrition.FoodService
import app.pt.nutrition.NutritionService
import app.pt.notifications.PushMessage
import app.pt.notifications.PushResult
import app.pt.notifications.PushSender
import app.pt.sessions.AvailabilityService
import app.pt.sessions.SessionService
import app.pt.users.AccountService
import app.pt.users.UserService
import com.fasterxml.jackson.databind.JsonNode
import io.javalin.Javalin
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** Testlerde zamanı ileri almak için. */
class MutableClock(var now: Instant = Instant.now()) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    /** Saat dilimi korunur; yoksa "bugün" gece 00:00-03:00 arasında UTC'ye göre bir gün geride kalır. */
    override fun withZone(zone: ZoneId): Clock = object : Clock() {
        override fun getZone(): ZoneId = zone
        override fun withZone(other: ZoneId): Clock = this@MutableClock.withZone(other)
        override fun instant(): Instant = now
    }
    override fun instant(): Instant = now
}

data class Response(val status: Int, val body: JsonNode)

/**
 * Testlerin veritabanı. TEST_DATABASE_URL verilmezse Testcontainers ile geçici bir PostgreSQL 17 açılır
 * (Docker gerekir); bütün test sınıfları bu tek konteyneri paylaşır, JVM kapanınca silinir.
 */
object TestDatabase {
    val config: DbConfig by lazy {
        val env = AppConfig.loadEnv()
        val url = env["TEST_DATABASE_URL"]
        if (url != null) {
            DatabaseUrl.parse(url, env["TEST_DATABASE_USERNAME"], env["TEST_DATABASE_PASSWORD"])
        } else {
            val container = PostgreSQLContainer("postgres:17-alpine")
            container.start()
            DbConfig(container.jdbcUrl, container.username, container.password)
        }
    }
}

/**
 * Test sunucusu: test veritabanını her test sınıfında SİLİP baştan kurar.
 * Bu yüzden TEST_DATABASE_URL (verilirse) asla geliştirme veya canlı veritabanını göstermemeli.
 */
class TestApp(minAppVersion: String? = null, nutritionTrainerTargets: Boolean = true) : AutoCloseable {
    val clock = MutableClock()
    val database: Database
    val sessions: SessionService
    val workouts: WorkoutService
    val classes: ClassService
    val push = FakePushSender()
    val notifications: NotificationService
    private val app: Javalin
    private val http = HttpClient.newHttpClient()
    private val mapper = objectMapper()
    val baseUrl: String

    init {
        database = Database(TestDatabase.config, maxPoolSize = 4)
        database.migrate(cleanFirst = true)

        val users = UserService(database.dsl)
        val credits = CreditService(database.dsl, clock)
        val relationships = RelationshipService(database.dsl, users, credits)
        val invites = InviteService(database.dsl, relationships, "fitle://invite")
        sessions = SessionService(database.dsl, relationships, credits, clock)
        notifications = NotificationService(database.dsl, push, clock)
        workouts = WorkoutService(database.dsl, clock)
        val gyms = GymService(database.dsl, clock)
        classes = ClassService(database.dsl, gyms, clock)
        val schedule = GymScheduleService(database.dsl, gyms, credits, clock)
        app = ApiServer(
            DevTokenVerifier(), database.dsl, users, relationships, invites, sessions,
            ProgramService(database.dsl), workouts, credits,
            MeasurementService(database.dsl, relationships, clock),
            ParqService(database.dsl, relationships, clock),
            ProgressService(database.dsl, relationships, clock),
            AvailabilityService(database.dsl, relationships, clock),
            AccountService(database.dsl, relationships, gyms),
            notifications,
            gyms,
            classes,
            schedule,
            GymReportService(database.dsl, gyms, schedule, credits, clock),
            GymManagerService(database.dsl, gyms, clock),
            TrainerNoteService(database.dsl, relationships, clock),
            FoodService(database.dsl, clock),
            NutritionService(database.dsl, relationships, clock, nutritionTrainerTargets),
            PersonalWorkoutService(database.dsl, relationships, clock),
            versionGate = AppVersionGate(minAppVersion),
        ).create().start(0)
        baseUrl = "http://localhost:${app.port()}"
    }

    fun get(path: String, email: String?) = send("GET", path, email, null)

    /** Uygulama sürümü başlığıyla (X-App-Version) istek; sürüm kapısını denemek için. */
    fun getWithVersion(path: String, email: String, version: String?): Response {
        val builder = HttpRequest.newBuilder(URI("$baseUrl$path")).header("Authorization", "Bearer dev:$email")
        if (version != null) builder.header("X-App-Version", version)
        val response = http.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString())
        val json = if (response.body().isBlank()) mapper.createObjectNode() else mapper.readTree(response.body())
        return Response(response.statusCode(), json)
    }

    /** Davet göndermek için ad soyad gerekir (e-posta dev modunda zaten doğrulanmış sayılır). */
    fun readyToInvite(email: String) = patch("/api/me", email, mapOf("displayName" to "Hoca ${email.substringBefore('@')}"))

    fun createInvite(email: String): Response {
        readyToInvite(email)
        return post("/api/invites", email)
    }
    fun post(path: String, email: String?, body: Any? = emptyMap<String, Any>()) = send("POST", path, email, body)
    fun patch(path: String, email: String?, body: Any?) = send("PATCH", path, email, body)
    fun put(path: String, email: String?, body: Any? = emptyMap<String, Any>()) = send("PUT", path, email, body)
    fun delete(path: String, email: String?, body: Any? = null) = send("DELETE", path, email, body)

    private fun send(method: String, path: String, email: String?, body: Any?): Response {
        val builder = HttpRequest.newBuilder(URI("$baseUrl$path"))
            .header("Content-Type", "application/json")
        if (email != null) builder.header("Authorization", "Bearer dev:$email")
        val publisher = if (body == null) HttpRequest.BodyPublishers.noBody()
        else HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))
        val response = http.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
        val json = if (response.body().isBlank()) mapper.createObjectNode() else mapper.readTree(response.body())
        return Response(response.statusCode(), json)
    }

    override fun close() {
        app.stop()
        database.close()
    }
}

/** Bildirimleri göndermek yerine kaydeder; `deadTokens` içindeki adresler "cihaz kayıtlı değil" döner. */
class FakePushSender : PushSender {
    val sent = mutableListOf<PushMessage>()
    val deadTokens = mutableSetOf<String>()

    override fun send(messages: List<PushMessage>): List<PushResult> {
        sent += messages
        return messages.map { PushResult(it.token, it.token !in deadTokens, it.token in deadTokens) }
    }
}
