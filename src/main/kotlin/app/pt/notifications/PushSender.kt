package app.pt.notifications

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

data class PushMessage(val token: String, val title: String, val body: String, val data: Map<String, String> = emptyMap())

data class PushResult(val token: String, val ok: Boolean, val deviceNotRegistered: Boolean = false)

/** Bildirimleri cihazlara ulaştırır. Testlerde sahte bir gönderici kullanılır. */
interface PushSender {
    fun send(messages: List<PushMessage>): List<PushResult>
}

/**
 * Expo'nun bildirim servisi (https://docs.expo.dev/push-notifications/sending-notifications/).
 * Apple ve Google'a iletimi Expo yapar. İstek başına en fazla 100 mesaj.
 * `accessToken`: Expo hesabında "push güvenliği" açıksa gerekir (EXPO_ACCESS_TOKEN).
 */
class ExpoPushSender(private val accessToken: String? = null) : PushSender {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val mapper: ObjectMapper = jacksonObjectMapper()

    override fun send(messages: List<PushMessage>): List<PushResult> =
        messages.chunked(100).flatMap { chunk ->
            val payload = chunk.map {
                mapOf("to" to it.token, "title" to it.title, "body" to it.body, "data" to it.data, "sound" to "default")
            }
            val request = HttpRequest.newBuilder(URI("https://exp.host/--/api/v2/push/send"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .apply { if (!accessToken.isNullOrBlank()) header("Authorization", "Bearer $accessToken") }
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)))
                .build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) error("Expo push HTTP ${response.statusCode()}")
            val tickets = mapper.readTree(response.body())["data"]
            chunk.mapIndexed { i, m ->
                val t = tickets?.get(i)
                val ok = t?.get("status")?.asText() == "ok"
                val dead = t?.get("details")?.get("error")?.asText() == "DeviceNotRegistered"
                PushResult(m.token, ok, dead)
            }
        }
}
