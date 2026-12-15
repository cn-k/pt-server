package app.pt

import app.pt.auth.DevTokenVerifier
import app.pt.config.AppConfig
import app.pt.credits.CreditService
import app.pt.measurements.MeasurementService
import app.pt.programs.ProgressService
import app.pt.config.AuthMode
import app.pt.config.DatabaseUrl
import app.pt.db.Database
import app.pt.programs.ProgramService
import app.pt.programs.WorkoutService
import app.pt.relationships.InviteService
import app.pt.relationships.RelationshipService
import app.pt.sessions.SessionService
import app.pt.users.UserService
import com.fasterxml.jackson.databind.JsonNode
import io.javalin.Javalin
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
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
}

data class Response(val status: Int, val body: JsonNode)

/**
 * Test sunucusu: TEST_DATABASE_URL'deki veritabanını her test sınıfında SİLİP baştan kurar.
 * Bu yüzden TEST_DATABASE_URL asla geliştirme veya canlı veritabanını göstermemeli.
 */
class TestApp : AutoCloseable {
    val clock = MutableClock()
    val database: Database
    val sessions: SessionService
    private val app: Javalin
    private val http = HttpClient.newHttpClient()
    private val mapper = objectMapper()
    private val baseUrl: String

    init {
        val env = AppConfig.loadEnv()
        val url = env["TEST_DATABASE_URL"]
            ?: error("TEST_DATABASE_URL tanımlı değil. Testler için ayrı bir PostgreSQL adresi verin (README'ye bakın).")
        database = Database(DatabaseUrl.parse(url, env["TEST_DATABASE_USERNAME"], env["TEST_DATABASE_PASSWORD"]), maxPoolSize = 4)
        database.migrate(cleanFirst = true)

        val users = UserService(database.dsl)
        val credits = CreditService(database.dsl, clock)
        val relationships = RelationshipService(database.dsl, users, credits)
        val invites = InviteService(database.dsl, relationships, "ptapp://invite")
        sessions = SessionService(database.dsl, relationships, credits, clock)
        app = ApiServer(
            DevTokenVerifier(), database.dsl, users, relationships, invites, sessions,
            ProgramService(database.dsl), WorkoutService(database.dsl), credits,
            MeasurementService(database.dsl, relationships, clock),
            ProgressService(database.dsl, relationships),
        ).create().start(0)
        baseUrl = "http://localhost:${app.port()}"
    }

    fun get(path: String, email: String?) = send("GET", path, email, null)
    fun post(path: String, email: String?, body: Any? = emptyMap<String, Any>()) = send("POST", path, email, body)
    fun patch(path: String, email: String?, body: Any?) = send("PATCH", path, email, body)
    fun put(path: String, email: String?, body: Any? = emptyMap<String, Any>()) = send("PUT", path, email, body)
    fun delete(path: String, email: String?) = send("DELETE", path, email, null)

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
