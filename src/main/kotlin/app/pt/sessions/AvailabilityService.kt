package app.pt.sessions

import app.pt.api.badRequest
import app.pt.db.generated.Tables.AVAILABILITY_WEEKS
import app.pt.db.generated.Tables.AVAILABILITY_WEEK_SLOTS
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.Tables.TRAINER_AVAILABILITY
import app.pt.relationships.RelationshipService
import app.pt.users.User
import org.jooq.DSLContext
import java.time.Clock
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.UUID

/** Bir çalışma aralığı. weekday: 1 = Pazartesi ... 7 = Pazar; saatler yerel (Europe/Istanbul), "HH:mm". */
data class AvailabilitySlot(val weekday: Int?, val start: String?, val end: String?)

data class AvailabilityWeek(val weekStart: LocalDate, val slots: List<AvailabilitySlot>)

data class AvailabilityView(
    val slots: List<AvailabilitySlot>,
    /** false ise saat sınırı yok; true ve slots boşsa her saat kapalı. */
    val restricted: Boolean,
    /** true ise slots istenen haftaya özel düzendir. */
    val override: Boolean = false,
    /** Bu haftadan itibaren özel düzeni olan haftalar. */
    val weeks: List<AvailabilityWeek> = emptyList(),
)

/** week: verilirse (pazartesi) sadece o hafta değişir. restricted: verilmezse boş liste sınırı kaldırır. */
data class UpdateAvailabilityRequest(
    val slots: List<AvailabilitySlot>?,
    val week: LocalDate? = null,
    val restricted: Boolean? = null,
)

/**
 * Hocanın çalışma saatleri: kalıcı haftalık düzen ve istenirse tek haftaya özel düzen. Sınır yoksa öğrenci her saate
 * ders isteyebilir; varsa isteği o günün aralıklarından birine tamamen sığmalı. Hoca kendisi her saate ders koyabilir.
 */
class AvailabilityService(
    private val dsl: DSLContext,
    private val relationships: RelationshipService,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun mine(me: User, week: LocalDate? = null): AvailabilityView {
        val special = week?.let { loadWeek(dsl, me.id, monday(it)) }
        return if (special != null) {
            AvailabilityView(special.map { it.toView() }, restricted = true, override = true, weeks = upcomingWeeks(me.id))
        } else {
            AvailabilityView(load(dsl, me.id).map { it.toView() }, restricted(dsl, me.id), weeks = upcomingWeeks(me.id))
        }
    }

    /** Kalıcı düzeni ya da `week` verilirse o haftanın düzenini verilen listeyle değiştirir. */
    fun replace(me: User, body: UpdateAvailabilityRequest): AvailabilityView {
        val given = (body.slots ?: throw badRequest("invalid_body", "slots gerekli")).map { parse(it) }
        if (given.size > MAX_SLOTS) throw badRequest("too_many_slots", "En fazla $MAX_SLOTS çalışma aralığı girilebilir")
        given.groupBy { it.weekday }.values.forEach { day ->
            day.sortedBy { it.start }.zipWithNext().forEach { (a, b) ->
                if (b.start < a.end) throw badRequest("overlapping_slots", "Aynı gündeki çalışma aralıkları çakışamaz")
            }
        }
        val slots = merge(given)
        val week = body.week?.let { editableWeek(it) }
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            if (week == null) replaceDefault(tx, me.id, slots, body.restricted ?: slots.isNotEmpty())
            else replaceWeek(tx, me.id, week, slots)
        }
        return mine(me, week)
    }

    /** Haftaya özel düzeni siler; o hafta yine kalıcı düzen geçerli olur. */
    fun resetWeek(me: User, week: LocalDate): AvailabilityView {
        dsl.deleteFrom(AVAILABILITY_WEEKS)
            .where(AVAILABILITY_WEEKS.TRAINER_ID.eq(me.id)).and(AVAILABILITY_WEEKS.WEEK_START.eq(editableWeek(week)))
            .execute()
        return mine(me, week)
    }

    /** Aktif bir bağlantıdaki hocanın çalışma saatleri; iki taraf da görebilir. */
    fun forRelationship(me: User, relationshipId: UUID): AvailabilityView {
        val trainerId = relationships.requireActiveForParty(me, relationshipId).trainerId
        return AvailabilityView(load(dsl, trainerId).map { it.toView() }, restricted(dsl, trainerId), weeks = upcomingWeeks(trainerId))
    }

    private fun upcomingWeeks(trainerId: UUID): List<AvailabilityWeek> =
        dsl.select(AVAILABILITY_WEEKS.WEEK_START).from(AVAILABILITY_WEEKS)
            .where(AVAILABILITY_WEEKS.TRAINER_ID.eq(trainerId)).and(AVAILABILITY_WEEKS.WEEK_START.ge(thisWeek()))
            .orderBy(AVAILABILITY_WEEKS.WEEK_START)
            .fetch { it.value1()!! }
            .map { week -> AvailabilityWeek(week, loadWeek(dsl, trainerId, week).orEmpty().map { it.toView() }) }

    private fun replaceDefault(tx: DSLContext, trainerId: UUID, slots: List<Interval>, restricted: Boolean) {
        tx.update(USERS).set(USERS.AVAILABILITY_RESTRICTED, restricted).where(USERS.ID.eq(trainerId)).execute()
        tx.deleteFrom(TRAINER_AVAILABILITY).where(TRAINER_AVAILABILITY.TRAINER_ID.eq(trainerId)).execute()
        if (!restricted) return
        slots.forEach { s ->
            tx.insertInto(TRAINER_AVAILABILITY)
                .set(TRAINER_AVAILABILITY.ID, UUID.randomUUID())
                .set(TRAINER_AVAILABILITY.TRAINER_ID, trainerId)
                .set(TRAINER_AVAILABILITY.WEEKDAY, s.weekday.toShort())
                .set(TRAINER_AVAILABILITY.START_TIME, s.start)
                .set(TRAINER_AVAILABILITY.END_TIME, s.end)
                .execute()
        }
    }

    private fun replaceWeek(tx: DSLContext, trainerId: UUID, week: LocalDate, slots: List<Interval>) {
        // Aynı haftayı aynı anda kaydeden iki istek sıraya girsin.
        tx.select(USERS.ID).from(USERS).where(USERS.ID.eq(trainerId)).forUpdate().fetch()
        tx.deleteFrom(AVAILABILITY_WEEKS)
            .where(AVAILABILITY_WEEKS.TRAINER_ID.eq(trainerId)).and(AVAILABILITY_WEEKS.WEEK_START.eq(week))
            .execute()
        tx.insertInto(AVAILABILITY_WEEKS)
            .set(AVAILABILITY_WEEKS.TRAINER_ID, trainerId)
            .set(AVAILABILITY_WEEKS.WEEK_START, week)
            .execute()
        slots.forEach { s ->
            tx.insertInto(AVAILABILITY_WEEK_SLOTS)
                .set(AVAILABILITY_WEEK_SLOTS.TRAINER_ID, trainerId)
                .set(AVAILABILITY_WEEK_SLOTS.WEEK_START, week)
                .set(AVAILABILITY_WEEK_SLOTS.WEEKDAY, s.weekday.toShort())
                .set(AVAILABILITY_WEEK_SLOTS.START_TIME, s.start)
                .set(AVAILABILITY_WEEK_SLOTS.END_TIME, s.end)
                .execute()
        }
    }

    private fun thisWeek(): LocalDate = monday(clock.instant().atZone(SessionRules.ZONE).toLocalDate())

    private fun editableWeek(week: LocalDate): LocalDate {
        if (week != monday(week)) throw badRequest("invalid_week", "Hafta pazartesi günüyle belirtilmeli")
        if (week.isBefore(thisWeek())) throw badRequest("invalid_week", "Geçmiş bir hafta değiştirilemez")
        return week
    }

    /** Uç uca aralıkları birleştirir; yoksa ikisine yayılan bir ders "sığmıyor" sayılırdı. */
    private fun merge(slots: List<Interval>): List<Interval> =
        slots.sortedWith(compareBy({ it.weekday }, { it.start })).fold(mutableListOf()) { out, s ->
            val last = out.lastOrNull()
            if (last != null && last.weekday == s.weekday && last.end == s.start) out[out.lastIndex] = last.copy(end = s.end)
            else out.add(s)
            out
        }

    private fun parse(s: AvailabilitySlot): Interval {
        val weekday = s.weekday?.takeIf { it in 1..7 } ?: throw badRequest("invalid_weekday", "Gün 1 (Pazartesi) ile 7 (Pazar) arasında olmalı")
        val start = time(s.start)
        // 24:00 yalnızca bitiş olabilir: günün sonu, LocalTime sınırı yüzünden 23:59 olarak saklanır.
        val end = if (s.end == "24:00") END_OF_DAY else time(s.end)
        if (!end.isAfter(start)) throw badRequest("invalid_range", "Bitiş saati başlangıçtan sonra olmalı")
        return Interval(weekday, start, end)
    }

    private fun time(text: String?): LocalTime {
        // Java "24:00"ı 00:00 diye çözer; başlangıç olarak kabul edilmez.
        if (text == "24:00") throw badRequest("invalid_time", "24:00 yalnızca bitiş saati olabilir")
        val t = try {
            LocalTime.parse(text ?: "", HH_MM)
        } catch (_: DateTimeParseException) {
            throw badRequest("invalid_time", "Saat SS:dd biçiminde olmalı (ör. 09:00)")
        }
        if (t.minute % SessionRules.SLOT_MINUTES != 0) throw badRequest("invalid_time", "Saat tam saat veya buçuk olmalı")
        return t
    }

    data class Interval(val weekday: Int, val start: LocalTime, val end: LocalTime) {
        fun toView() = AvailabilitySlot(weekday, start.format(HH_MM), endText(end))
    }

    companion object {
        private const val MAX_SLOTS = 200
        private val HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

        /** "24:00" (günün sonu) bitişi; LocalTime 24:00'ı taşıyamadığı için 23:59 olarak saklanır. */
        val END_OF_DAY: LocalTime = LocalTime.of(23, 59)

        private fun endText(end: LocalTime) = if (end == END_OF_DAY) "24:00" else end.format(HH_MM)
        private fun endMinutes(end: LocalTime) = if (end == END_OF_DAY) 24 * 60 else end.toSecondOfDay() / 60
        private val DAY_NAMES = listOf("Pazartesi", "Salı", "Çarşamba", "Perşembe", "Cuma", "Cumartesi", "Pazar")

        fun load(dsl: DSLContext, trainerId: UUID): List<Interval> =
            dsl.selectFrom(TRAINER_AVAILABILITY)
                .where(TRAINER_AVAILABILITY.TRAINER_ID.eq(trainerId))
                .orderBy(TRAINER_AVAILABILITY.WEEKDAY, TRAINER_AVAILABILITY.START_TIME)
                .fetch { Interval(it.weekday.toInt(), it.startTime, it.endTime) }

        fun monday(date: LocalDate): LocalDate = date.minusDays(date.dayOfWeek.value - 1L)

        private fun restricted(dsl: DSLContext, trainerId: UUID): Boolean =
            dsl.select(USERS.AVAILABILITY_RESTRICTED).from(USERS).where(USERS.ID.eq(trainerId))
                .fetchOne(USERS.AVAILABILITY_RESTRICTED) == true

        /** Haftaya özel düzen; o hafta için kayıt yoksa null. */
        private fun loadWeek(dsl: DSLContext, trainerId: UUID, week: LocalDate): List<Interval>? {
            val exists = dsl.fetchExists(
                dsl.selectFrom(AVAILABILITY_WEEKS)
                    .where(AVAILABILITY_WEEKS.TRAINER_ID.eq(trainerId)).and(AVAILABILITY_WEEKS.WEEK_START.eq(week)),
            )
            if (!exists) return null
            return dsl.selectFrom(AVAILABILITY_WEEK_SLOTS)
                .where(AVAILABILITY_WEEK_SLOTS.TRAINER_ID.eq(trainerId)).and(AVAILABILITY_WEEK_SLOTS.WEEK_START.eq(week))
                .orderBy(AVAILABILITY_WEEK_SLOTS.WEEKDAY, AVAILABILITY_WEEK_SLOTS.START_TIME)
                .fetch { Interval(it.weekday.toInt(), it.startTime, it.endTime) }
        }

        /**
         * Öğrencinin istediği ders hocanın çalışma saatlerine sığıyor mu? O haftaya özel düzen varsa o, yoksa kalıcı düzen uygulanır.
         * Sığmıyorsa kullanıcıya gösterilecek açıklamayı döner, sığıyorsa null.
         */
        fun violation(dsl: DSLContext, trainerId: UUID, localStart: ZonedDateTime, durationMinutes: Int): String? {
            val special = loadWeek(dsl, trainerId, monday(localStart.toLocalDate()))
            if (special == null && !restricted(dsl, trainerId)) return null
            val intervals = special ?: load(dsl, trainerId)
            val weekday = localStart.dayOfWeek.value
            val startMin = localStart.hour * 60 + localStart.minute
            val endMin = startMin + durationMinutes
            val day = intervals.filter { it.weekday == weekday }
            // Gece yarısını aşan ders hiçbir aralığa sığmaz (aralıklar en geç 24:00'te biter).
            val fits = day.any { startMin >= it.start.toSecondOfDay() / 60 && endMin <= endMinutes(it.end) }
            if (fits) return null
            val dayName = DAY_NAMES[weekday - 1]
            return if (day.isEmpty()) {
                "Hocanız $dayName günleri çalışmıyor. Başka bir gün seçin."
            } else {
                "Bu saat hocanızın çalışma saatleri dışında. $dayName: " +
                    day.joinToString(", ") { "${it.start.format(HH_MM)}–${endText(it.end)}" }
            }
        }
    }
}
