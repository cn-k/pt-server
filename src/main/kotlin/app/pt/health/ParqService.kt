package app.pt.health

import app.pt.api.notFound
import app.pt.notifications.NotificationService
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.db.generated.Tables.PARQ_RESPONSES
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.ParqResponsesRecord
import app.pt.relationships.RelationshipService
import app.pt.relationships.RelationshipStatus
import app.pt.sessions.SessionRules
import app.pt.users.User
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import org.jooq.DSLContext
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

data class ParqView(
    val id: UUID,
    val answers: Map<String, Boolean>,
    val details: Map<String, String>,
    /** false ise öğrenci egzersize başlamadan önce doktora ya da uzmana danışmalı. */
    val cleared: Boolean,
    val createdAt: OffsetDateTime,
    /** Form 12 ay geçerlidir. */
    val expired: Boolean,
)

data class ParqEnvelope(
    val latest: ParqView?,
    /** Bütün formlar, en yeni en üstte. Formlar değiştirilmez; her gönderim yeni kayıttır. */
    val history: List<ParqView>,
    /** Sadece hocaya: "Gördüm" dediği son form ve en yeni formu henüz görüp görmediği. */
    val reviewedId: UUID?,
    val reviewNeeded: Boolean,
)

data class ReviewParqRequest(val responseId: UUID? = null)

data class SubmitParqRequest(
    val answers: Map<String, Boolean?>? = null,
    val details: Map<String, String?>? = null,
    val declared: Boolean? = null,
)

/**
 * 2020 PAR-Q+ sağlık anketi. Yalnızca öğrenci doldurur; hoca aktif bağlantıda görür. Soru metinleri mobilde,
 * burada sadece anahtarlar var: g1..g7 genel sorular; biri "evet" ise f1..f10 hastalık grupları, "evet" olan grubun alt soruları.
 */
class ParqService(
    private val dsl: DSLContext,
    private val relationships: RelationshipService,
    private val clock: Clock,
) {
    private val mapper = ObjectMapper()

    fun get(me: User, relationshipId: UUID): ParqEnvelope {
        val rel = relationships.requireParty(me, relationshipId)
        if (rel.studentId != me.id) {
            if (rel.status != RelationshipStatus.ACTIVE) throw conflict("not_active", "Bu bağlantı aktif değil")
            if (rel.trainerId != me.id) throw forbidden()
        }
        val history = dsl.selectFrom(PARQ_RESPONSES)
            .where(PARQ_RESPONSES.USER_ID.eq(rel.studentId))
            .orderBy(PARQ_RESPONSES.CREATED_AT.desc())
            .fetch()
            .map { it.toView() }
        val latest = history.firstOrNull()
        val reviewedId = rel.parqReviewedId.takeIf { rel.trainerId == me.id }
        return ParqEnvelope(latest, history, reviewedId, rel.trainerId == me.id && latest != null && latest.id != reviewedId)
    }

    /** Hoca en yeni formu gördüğünü işaretler. Bu arada yeni form geldiyse 409: görülmemiş form onaylanmaz. */
    fun review(me: User, relationshipId: UUID, body: ReviewParqRequest): ParqEnvelope {
        val rel = relationships.requireActiveForParty(me, relationshipId)
        if (rel.trainerId != me.id) throw forbidden("Sağlık formunu sadece hoca onaylayabilir")
        val latest = get(me, relationshipId).latest ?: throw notFound("Sağlık formu yok")
        if (body.responseId != latest.id) throw conflict("parq_changed", "Öğrenci formu yeniden doldurdu. Yeni halini inceleyin.")
        dsl.update(RELATIONSHIPS).set(RELATIONSHIPS.PARQ_REVIEWED_ID, latest.id).where(RELATIONSHIPS.ID.eq(rel.id)).execute()
        return get(me, relationshipId)
    }

    fun submit(me: User, relationshipId: UUID, body: SubmitParqRequest): ParqView {
        val rel = relationships.requireParty(me, relationshipId)
        if (rel.studentId != me.id) throw forbidden("Sağlık formunu sadece öğrenci doldurabilir")
        val student = dsl.selectFrom(USERS).where(USERS.ID.eq(me.id)).fetchSingle()
        if (student.healthConsentAt == null) {
            throw conflict("health_consent_required", "Formu doldurmak için Profil'den sağlık verilerin için açık rıza vermelisin.")
        }
        if (body.declared != true) throw badRequest("declaration_required", "Katılımcı beyanını onaylamalısın")

        val given = body.answers.orEmpty()
        val answers = LinkedHashMap<String, Boolean>()
        fun take(key: String): Boolean {
            val value = given[key] ?: throw badRequest("missing_answer", "Tüm soruları yanıtlamalısın")
            answers[key] = value
            return value
        }
        val general = GENERAL.map { take(it) }
        var followUpYes = false
        if (general.any { it }) {
            for ((group, subs) in FOLLOW_UPS) {
                if (take(group)) subs.map { take(it) }.forEach { followUpYes = followUpYes || it }
            }
        }

        val details = body.details.orEmpty()
            .filterKeys { it in DETAIL_KEYS }
            .mapValues { it.value?.trim().orEmpty() }
            .filterValues { it.isNotEmpty() }
        if (details.values.any { it.length > 500 }) throw badRequest("invalid_detail", "Açıklamalar en fazla 500 karakter olabilir")
        val today = clock.instant().atZone(SessionRules.ZONE).toLocalDate()
        val minor = student.birthDate?.isAfter(today.minusYears(18)) == true
        if (minor && details["guardian"] == null) {
            throw badRequest("guardian_required", "18 yaşından küçükler için veli ya da yasal temsilci adı gerekli")
        }

        val record = dsl.newRecord(PARQ_RESPONSES).apply {
            id = UUID.randomUUID()
            userId = me.id
            this.answers = mapper.writeValueAsString(answers)
            this.details = mapper.writeValueAsString(details)
            cleared = !general.any { it } || !followUpYes
            createdAt = OffsetDateTime.now(clock)
        }
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            val previous = tx.selectFrom(PARQ_RESPONSES)
                .where(PARQ_RESPONSES.USER_ID.eq(me.id))
                .orderBy(PARQ_RESPONSES.CREATED_AT.desc())
                .limit(1)
                .fetchOne()
                ?.toView()
            tx.executeInsert(record)
            notifyTrainers(tx, me, previous, record.toView())
        }
        return record.toView()
    }

    /** Aktif hocalara haber verir; "engel yok"tan "danışılmalı"ya dönüş bildirimde ayrıca söylenir. */
    private fun notifyTrainers(tx: DSLContext, student: User, previous: ParqView?, next: ParqView) {
        val title = when {
            previous == null -> "Sağlık formu dolduruldu"
            previous.answers == next.answers && previous.details == next.details -> "Sağlık formu yenilendi"
            else -> "Sağlık formu değişti"
        }
        val result = when {
            next.cleared -> "Fiziksel aktiviteye engel yok."
            previous?.cleared == true -> "Dikkat: artık uzmana danışılması gerekiyor."
            else -> "Uzmana danışılmalı."
        }
        tx.selectFrom(RELATIONSHIPS)
            .where(RELATIONSHIPS.STUDENT_ID.eq(student.id)).and(RELATIONSHIPS.STATUS.eq(RelationshipStatus.ACTIVE))
            .fetch()
            .forEach {
                NotificationService.enqueue(tx, it.trainerId, "$title: ${student.displayName}", result, relationshipId = it.id)
            }
    }

    private fun ParqResponsesRecord.toView() = ParqView(
        id = id,
        answers = mapper.readValue(answers, object : TypeReference<Map<String, Boolean>>() {}),
        details = mapper.readValue(details, object : TypeReference<Map<String, String>>() {}),
        cleared = cleared,
        createdAt = createdAt.atZoneSameInstant(SessionRules.ZONE).toOffsetDateTime(),
        expired = createdAt.plusYears(1).toInstant().isBefore(clock.instant()),
    )

    private companion object {
        val GENERAL = (1..7).map { "g$it" }
        val FOLLOW_UPS = listOf(3, 2, 4, 2, 5, 2, 4, 3, 3, 3).mapIndexed { i, count ->
            "f${i + 1}" to (0 until count).map { "${i + 1}${'a' + it}" }
        }
        val DETAIL_KEYS = setOf("g4", "g5", "g6", "medical", "guardian")
    }
}
