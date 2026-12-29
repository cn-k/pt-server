package app.pt

import app.pt.gyms.ClassService
import app.pt.notifications.NotificationService
import app.pt.programs.WorkoutService
import app.pt.sessions.SessionService
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Zamanlanmış işler: tekrarlayan dersleri ileriye doğru üretmek ve geçmiş dersleri tamamlandı yapmak.
 * Tek sunucu için tasarlandı; birden fazla sunucuya çıkıldığında kilit mekanizması eklenmeli.
 */
class Jobs(
    private val sessions: SessionService,
    private val classes: ClassService,
    private val notifications: NotificationService,
    private val workouts: WorkoutService,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(Jobs::class.java)
    private var executor: ScheduledExecutorService? = null

    fun start() {
        val ex = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "pt-jobs").apply { isDaemon = true } }
        ex.scheduleWithFixedDelay(::runOnce, 1, 10, TimeUnit.MINUTES)
        // Bildirimler: ders hatırlatmalarını kuyruğa yaz, kuyruğu gönder.
        ex.scheduleWithFixedDelay(::runNotifications, 10, 30, TimeUnit.SECONDS)
        executor = ex
    }

    fun runOnce() {
        try {
            val completed = sessions.completePastSessions()
            val created = sessions.extendSeries() + classes.extendSeries()
            // Ayarı açık öğrencilerde dersten ~24 saat önce programın sıradaki antrenmanı eklenir; yeni üretilen dersler de bu turda görülür.
            val attached = workouts.attachUpcoming()
            if (completed > 0 || created > 0 || attached > 0) {
                log.info("Zamanlanmış iş: {} ders tamamlandı, {} ders üretildi, {} antrenman eklendi", completed, created, attached)
            }
        } catch (e: Exception) {
            log.error("Zamanlanmış iş hatası", e)
        }
    }

    fun runNotifications() {
        try {
            notifications.enqueueReminders()
            // Kalabalık salonun ders duyurusu diğer bildirimleri bekletmesin; hata olursa 0 döner ve sonraki tura kalır.
            var rounds = 0
            while (notifications.sendPending() > 0 && ++rounds < MAX_SEND_ROUNDS) Unit
        } catch (e: Exception) {
            log.error("Bildirim işi hatası", e)
        }
    }

    override fun close() {
        executor?.shutdownNow()
    }

    private companion object {
        const val MAX_SEND_ROUNDS = 20
    }
}
