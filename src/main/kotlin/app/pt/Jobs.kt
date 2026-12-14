package app.pt

import app.pt.sessions.SessionService
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Zamanlanmış işler: tekrarlayan dersleri ileriye doğru üretmek ve geçmiş dersleri tamamlandı yapmak.
 * Tek sunucu için tasarlandı; birden fazla sunucuya çıkıldığında kilit mekanizması eklenmeli.
 */
class Jobs(private val sessions: SessionService) : AutoCloseable {
    private val log = LoggerFactory.getLogger(Jobs::class.java)
    private var executor: ScheduledExecutorService? = null

    fun start() {
        val ex = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "pt-jobs").apply { isDaemon = true } }
        ex.scheduleWithFixedDelay(::runOnce, 1, 60, TimeUnit.MINUTES)
        executor = ex
    }

    fun runOnce() {
        try {
            val completed = sessions.completePastSessions()
            val created = sessions.extendSeries()
            if (completed > 0 || created > 0) log.info("Zamanlanmış iş: {} ders tamamlandı, {} ders üretildi", completed, created)
        } catch (e: Exception) {
            log.error("Zamanlanmış iş hatası", e)
        }
    }

    override fun close() {
        executor?.shutdownNow()
    }
}
