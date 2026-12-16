package app.pt.sessions

import app.pt.api.badRequest
import app.pt.db.generated.Tables.TRAINER_AVAILABILITY
import app.pt.relationships.RelationshipService
import app.pt.users.User
import org.jooq.DSLContext
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.UUID

/** Bir çalışma aralığı. weekday: 1 = Pazartesi ... 7 = Pazar; saatler yerel (Europe/Istanbul), "HH:mm". */
data class AvailabilitySlot(val weekday: Int?, val start: String?, val end: String?)

data class AvailabilityView(val slots: List<AvailabilitySlot>)

data class UpdateAvailabilityRequest(val slots: List<AvailabilitySlot>?)

/**
 * Hocanın haftalık çalışma saatleri. Saat girilmemişse öğrenci her saate ders isteyebilir;
 * girilmişse öğrencinin isteği bu aralıklardan birinin içine tamamen sığmalı. Hoca kendisi her saate ders koyabilir.
 */
class AvailabilityService(private val dsl: DSLContext, private val relationships: RelationshipService) {
    fun mine(me: User): AvailabilityView = AvailabilityView(load(dsl, me.id).map { it.toView() })

    /** Bütün aralıkları verilen listeyle değiştirir; boş liste saat sınırını kaldırır. */
    fun replace(me: User, body: UpdateAvailabilityRequest): AvailabilityView {
        val slots = (body.slots ?: throw badRequest("invalid_body", "slots gerekli")).map { parse(it) }
        if (slots.size > MAX_SLOTS) throw badRequest("too_many_slots", "En fazla $MAX_SLOTS çalışma aralığı girilebilir")
        slots.groupBy { it.weekday }.values.forEach { day ->
            day.sortedBy { it.start }.zipWithNext().forEach { (a, b) ->
                if (b.start < a.end) throw badRequest("overlapping_slots", "Aynı gündeki çalışma aralıkları çakışamaz")
            }
        }
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            tx.deleteFrom(TRAINER_AVAILABILITY).where(TRAINER_AVAILABILITY.TRAINER_ID.eq(me.id)).execute()
            slots.forEach { s ->
                tx.insertInto(TRAINER_AVAILABILITY)
                    .set(TRAINER_AVAILABILITY.ID, UUID.randomUUID())
                    .set(TRAINER_AVAILABILITY.TRAINER_ID, me.id)
                    .set(TRAINER_AVAILABILITY.WEEKDAY, s.weekday.toShort())
                    .set(TRAINER_AVAILABILITY.START_TIME, s.start)
                    .set(TRAINER_AVAILABILITY.END_TIME, s.end)
                    .execute()
            }
        }
        return mine(me)
    }

    /** Aktif bir bağlantıdaki hocanın çalışma saatleri; iki taraf da görebilir. */
    fun forRelationship(me: User, relationshipId: UUID): AvailabilityView {
        val rel = relationships.requireActiveForParty(me, relationshipId)
        return AvailabilityView(load(dsl, rel.trainerId).map { it.toView() })
    }

    private fun parse(s: AvailabilitySlot): Interval {
        val weekday = s.weekday?.takeIf { it in 1..7 } ?: throw badRequest("invalid_weekday", "Gün 1 (Pazartesi) ile 7 (Pazar) arasında olmalı")
        val start = time(s.start)
        val end = time(s.end)
        if (!end.isAfter(start)) throw badRequest("invalid_range", "Bitiş saati başlangıçtan sonra olmalı")
        return Interval(weekday, start, end)
    }

    private fun time(text: String?): LocalTime {
        val t = try {
            LocalTime.parse(text ?: "", HH_MM)
        } catch (_: DateTimeParseException) {
            throw badRequest("invalid_time", "Saat SS:dd biçiminde olmalı (ör. 09:00)")
        }
        if (t.minute % SessionRules.SLOT_MINUTES != 0) throw badRequest("invalid_time", "Saat tam saat veya buçuk olmalı")
        return t
    }

    data class Interval(val weekday: Int, val start: LocalTime, val end: LocalTime) {
        fun toView() = AvailabilitySlot(weekday, start.format(HH_MM), end.format(HH_MM))
    }

    companion object {
        private const val MAX_SLOTS = 28
        private val HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
        private val DAY_NAMES = listOf("Pazartesi", "Salı", "Çarşamba", "Perşembe", "Cuma", "Cumartesi", "Pazar")

        fun load(dsl: DSLContext, trainerId: UUID): List<Interval> =
            dsl.selectFrom(TRAINER_AVAILABILITY)
                .where(TRAINER_AVAILABILITY.TRAINER_ID.eq(trainerId))
                .orderBy(TRAINER_AVAILABILITY.WEEKDAY, TRAINER_AVAILABILITY.START_TIME)
                .fetch { Interval(it.weekday.toInt(), it.startTime, it.endTime) }

        /**
         * Öğrencinin istediği ders hocanın çalışma saatlerine sığıyor mu? Hoca saat girmemişse her saat uygundur.
         * Sığmıyorsa kullanıcıya gösterilecek açıklamayı döner, sığıyorsa null.
         */
        fun violation(dsl: DSLContext, trainerId: UUID, localStart: ZonedDateTime, durationMinutes: Int): String? {
            val intervals = load(dsl, trainerId)
            if (intervals.isEmpty()) return null
            val weekday = localStart.dayOfWeek.value
            val startMin = localStart.hour * 60 + localStart.minute
            val endMin = startMin + durationMinutes
            val day = intervals.filter { it.weekday == weekday }
            // Gece yarısını aşan ders hiçbir aralığa sığmaz (aralıklar en geç 23:30'da biter).
            val fits = day.any { startMin >= it.start.toSecondOfDay() / 60 && endMin <= it.end.toSecondOfDay() / 60 }
            if (fits) return null
            val dayName = DAY_NAMES[weekday - 1]
            return if (day.isEmpty()) {
                "Hocanız $dayName günleri çalışmıyor. Başka bir gün seçin."
            } else {
                "Bu saat hocanızın çalışma saatleri dışında. $dayName: " +
                    day.joinToString(", ") { "${it.start.format(HH_MM)}–${it.end.format(HH_MM)}" }
            }
        }
    }
}
