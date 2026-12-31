package app.pt.nutrition

import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.forbidden
import app.pt.api.notFound
import app.pt.db.generated.Tables.BODY_MEASUREMENTS
import app.pt.db.generated.Tables.FOODS
import app.pt.db.generated.Tables.FOOD_LOG
import app.pt.db.generated.Tables.FOOD_PORTIONS
import app.pt.db.generated.Tables.NUTRITION_PROFILES
import app.pt.db.generated.Tables.NUTRITION_TARGETS
import app.pt.db.generated.Tables.RELATIONSHIPS
import app.pt.db.generated.Tables.USERS
import app.pt.db.generated.tables.records.FoodLogRecord
import app.pt.db.generated.tables.records.NutritionProfilesRecord
import app.pt.db.generated.tables.records.NutritionTargetsRecord
import app.pt.db.generated.tables.records.RelationshipsRecord
import app.pt.db.generated.tables.records.UsersRecord
import app.pt.notifications.NotificationService
import app.pt.relationships.RelationshipService
import app.pt.relationships.RelationshipStatus
import app.pt.sessions.SessionRules
import app.pt.users.User
import org.jooq.DSLContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.Period
import java.util.UUID

/** Sihirbazın yanıtları. `kcal`, `proteinG` ve `fatG` verilmezse öneri kaydedilir. */
data class NutritionSetupRequest(
    val goal: String? = null,
    val activity: String? = null,
    /** Sağlık sorularından en az birine evet (hamilelik, emzirme, yeme bozukluğu, ilgili hastalık). */
    val healthRisk: Boolean? = null,
    val heightCm: BigDecimal? = null,
    val weightKg: BigDecimal? = null,
    /** Kilo öncekinden çok farklıysa kişi doğruladı mı. */
    val confirmWeight: Boolean = false,
    val kcal: Int? = null,
    val proteinG: Int? = null,
    val fatG: Int? = null,
    /** Beslenmeyi takip edecek hoca; tek hocası olan için gerekmez. */
    val relationshipId: UUID? = null,
    val shareLog: Boolean = false,
)

data class NutritionSharingRequest(val relationshipId: UUID? = null, val shareLog: Boolean? = null)
data class NutritionWeightRequest(val weightKg: BigDecimal? = null, val confirm: Boolean = false)
data class CopyDayRequest(val from: LocalDate? = null, val meal: String? = null)
/** Elle girilen hedef (öğrenci ya da hoca). Yağ verilmezse kalorinin %30'u; karbonhidrat hep kalan kaloridir. */
data class TargetRequest(val kcal: Int? = null, val proteinG: Int? = null, val fatG: Int? = null)
data class ApproveTargetRequest(val targetId: UUID? = null)

/** Miktar gram ya da porsiyon (`portionId` × `count`) olarak verilir. Güncellemede yalnızca miktar ve öğün değişir. */
data class FoodLogRequest(
    val date: LocalDate? = null,
    val meal: String? = null,
    val foodId: UUID? = null,
    val grams: BigDecimal? = null,
    val portionId: UUID? = null,
    val count: BigDecimal? = null,
)

data class WeightView(val weightKg: BigDecimal, val measuredOn: LocalDate, val enteredByStudent: Boolean)

data class TargetView(
    val id: UUID,
    val kcal: Int,
    val proteinG: Int,
    val fatG: Int,
    val carbG: Int,
    /** "student" ya da "trainer" */
    val setBy: String,
    /** "none", "pending", "approved" */
    val approval: String,
    val createdAt: OffsetDateTime,
    /** Hedef konduğundan beri kilo belirgin değiştiyse farkı (kg), yoksa null. */
    val weightChangeKg: BigDecimal?,
)

data class NutritionTrainerView(val relationshipId: UUID, val name: String)

data class NutritionOverview(
    val active: Boolean,
    /** Bilgiler sihirbazda dolu gelsin diye. */
    val gender: String?,
    val birthDate: LocalDate?,
    val heightCm: BigDecimal?,
    val weight: WeightView?,
    val goal: String?,
    val activity: String?,
    /** "minor", "health" ya da null: hedef verilmeme nedeni. */
    val targetBlocked: String?,
    val target: TargetView?,
    /** Güncel kiloyla sihirbazın önerisi; takip ya da hedef yoksa null. */
    val suggestion: Suggestion?,
    val trainers: List<NutritionTrainerView>,
    val relationshipId: UUID?,
    val shareLog: Boolean,
)

data class FoodLogView(
    val id: UUID,
    val meal: String,
    val foodId: UUID?,
    val name: String,
    val grams: BigDecimal,
    val portionLabel: String?,
    val portionCount: BigDecimal?,
    val kcal: BigDecimal,
    val proteinG: BigDecimal?,
    val carbG: BigDecimal?,
    val fatG: BigDecimal?,
)

/** Makrosu bilinmeyen yemek toplama katılmaz. */
data class DayTotals(val date: LocalDate, val kcal: Int, val proteinG: Int, val carbG: Int, val fatG: Int, val entries: Int)
data class DayView(val totals: DayTotals, val entries: List<FoodLogView>)

data class TrainerNutritionView(
    /** Öğrenci takip yapıyor ve takip eden hoca olarak bu hocayı seçti mi. */
    val following: Boolean,
    /** Uygulama bu öğrenciye hedef vermiyor (neden söylenmez). */
    val targetBlocked: Boolean,
    val target: TargetView?,
    val canSetTarget: Boolean,
    val minKcal: Int?,
    val shareLog: Boolean,
    /** Kayıt girilen günler, en yeni üstte; öğrenci izin vermediyse boş. */
    val days: List<DayTotals>,
)

/**
 * Beslenme takibi. Kişi hedefini sihirbazla koyar, takip eden hocası onaylar ya da kendisi hedef koyar.
 * Bütün veriler sağlık verisi rızasına bağlıdır; rıza geri alınınca silinir.
 * [trainerTargets] kapalıysa hoca hedefi yalnızca görür ve onay istenmez.
 */
class NutritionService(
    private val dsl: DSLContext,
    private val relationships: RelationshipService,
    private val clock: Clock,
    private val trainerTargets: Boolean,
) {
    // --- Öğrenci ---

    fun overview(me: User): NutritionOverview {
        val user = userOf(dsl, me.id)
        val profile = profileOf(dsl, me.id)
        val active = profile?.active == true
        return NutritionOverview(
            active = active,
            gender = user.gender,
            birthDate = user.birthDate,
            heightCm = user.heightCm,
            weight = latestWeight(dsl, me.id),
            goal = profile?.goal,
            activity = profile?.activity,
            targetBlocked = when {
                isMinor(user) -> "minor"
                active && profile.healthRisk -> "health"
                else -> null
            },
            target = if (active) targetView(user, profile)?.let { if (trainerDecides(dsl, profile, it.setBy == "trainer")) it.copy(weightChangeKg = null) else it } else null,
            suggestion = if (active) currentSuggestion(user, profile) else null,
            trainers = trainersOf(me.id),
            relationshipId = profile?.takeIf { active }?.let { followingRelationship(dsl, it)?.id },
            shareLog = active && profile.shareLog,
        )
    }

    /** Kaydetmeden öneri. */
    fun calculate(me: User, body: NutritionSetupRequest): Suggestion {
        val user = requireConsent(me)
        val input = validInput(user, body)
        if (isMinor(user) || input.healthRisk) throw noTarget()
        return suggest(user, input)
    }

    fun setup(me: User, body: NutritionSetupRequest): NutritionOverview {
        val user = requireConsent(me)
        val input = validInput(user, body)
        val blocked = isMinor(user) || input.healthRisk
        val amounts = if (blocked) null else {
            val suggestion = suggest(user, input)
            validTarget(user, TargetRequest(body.kcal ?: suggestion.kcal, body.proteinG ?: suggestion.proteinG, body.fatG))
        }
        val rel = chooseTrainer(me.id, body.relationshipId)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUser(tx, me.id)
            val current = userOf(tx, me.id)
            if (current.heightCm == null || current.heightCm.compareTo(input.heightCm) != 0) {
                current.heightCm = input.heightCm.setScale(1, RoundingMode.HALF_UP)
                current.store()
            }
            if (body.weightKg != null) saveWeight(tx, current, input.weightKg, body.confirmWeight)
            val previous = profileOf(tx, me.id)
            val profile = previous ?: tx.newRecord(NUTRITION_PROFILES).apply { userId = me.id }
            val sameTrainer = previous?.active == true && previous.relationshipId == rel?.id
            profile.active = true
            profile.goal = input.goal
            profile.activity = input.activity
            profile.healthRisk = input.healthRisk
            profile.relationshipId = rel?.id
            profile.shareLog = rel != null && body.shareLog
            profile.updatedAt = now()
            profile.store()
            if (amounts == null) endTargets(tx, me.id) else setOwnTarget(tx, me, amounts, input.weightKg, rel, sameTrainer)
        }
        return overview(me)
    }

    /** Sihirbazı yeniden açmadan hedefi elle değiştirir; sınırlar ve hoca onayı aynıdır. */
    fun setTarget(me: User, body: TargetRequest): NutritionOverview {
        requireConsent(me)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUser(tx, me.id)
            val profile = requireActive(tx, me.id)
            val user = userOf(tx, me.id)
            if (isMinor(user) || profile.healthRisk) throw noTarget()
            val weight = latestWeight(tx, me.id)?.weightKg ?: throw missingWeight()
            setOwnTarget(tx, me, validTarget(user, body), weight, followingRelationship(tx, profile), sameTrainer = true)
        }
        return overview(me)
    }

    private fun setOwnTarget(tx: DSLContext, me: User, amounts: Amounts, weight: BigDecimal, rel: RelationshipsRecord?, sameTrainer: Boolean) {
        val open = openTarget(tx, me.id)
        if (sameTrainer && open != null && Amounts(open.kcal, open.proteinG, open.fatG) == amounts) {
            // Aynı hedef yeniden onaya gitmez.
            open.weightKg = weight
            open.store()
        } else {
            putTarget(tx, me, amounts, weight, me.id, pendingFor(rel))
            askApproval(tx, me, rel)
        }
    }

    /** Takibi bırakır: hedef kapanır, hoca artık görmez; geçmiş kayıtlar kalır. */
    fun stop(me: User): NutritionOverview {
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUser(tx, me.id)
            endTargets(tx, me.id)
            tx.update(NUTRITION_PROFILES)
                .set(NUTRITION_PROFILES.ACTIVE, false)
                .set(NUTRITION_PROFILES.SHARE_LOG, false)
                .set(NUTRITION_PROFILES.UPDATED_AT, now())
                .where(NUTRITION_PROFILES.USER_ID.eq(me.id))
                .execute()
        }
        return overview(me)
    }

    /** Takip eden hocayı ve günlük kayıt iznini değiştirir. Hoca değişince izin baştan sorulur, öğrencinin hedefi yeni hocanın onayına gider. */
    fun updateSharing(me: User, body: NutritionSharingRequest): NutritionOverview {
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUser(tx, me.id)
            val profile = requireActive(tx, me.id)
            val current = followingRelationship(tx, profile)
            val next = if (body.relationshipId != null) chooseTrainer(me.id, body.relationshipId) else current
            val changed = next != null && next.id != current?.id
            profile.relationshipId = next?.id
            profile.shareLog = next != null && (body.shareLog ?: (!changed && profile.shareLog))
            profile.updatedAt = now()
            profile.store()
            val target = openTarget(tx, me.id)
            if (changed && target != null && target.setBy == me.id) {
                target.approval = pendingFor(next)
                target.approvedBy = null
                target.approvedAt = null
                target.store()
                askApproval(tx, me, next)
            }
        }
        return overview(me)
    }

    /** Takip başlatmayan öğrenci de Ölçümler ekranından girebilir. */
    fun addWeight(me: User, body: NutritionWeightRequest): NutritionOverview {
        requireConsent(me)
        val weight = validWeight(body.weightKg)
        dsl.transaction { cfg ->
            lockUser(cfg.dsl(), me.id)
            saveWeight(cfg.dsl(), userOf(cfg.dsl(), me.id), weight, body.confirm)
        }
        return overview(me)
    }

    /** Kilo değişse de hedefi aynı bırakır; soru yeni bir değişikliğe kadar çıkmaz. Hocanın hedefini, takip eden hoca varken yalnızca hoca bırakır. */
    fun keepTarget(me: User): NutritionOverview {
        keep(me.id) { tx, target -> profileOf(tx, me.id)?.let { !trainerDecides(tx, it, target.setBy != me.id) } == true }
        return overview(me)
    }

    fun day(me: User, date: LocalDate): DayView = dayOf(me.id, date)

    /** Son yenen farklı yemekler, en yeni üstte. */
    fun recent(me: User): List<FoodLogView> =
        dsl.selectFrom(FOOD_LOG).where(FOOD_LOG.USER_ID.eq(me.id)).orderBy(FOOD_LOG.CREATED_AT.desc()).limit(200).fetch()
            .filter { it.foodId != null }
            .distinctBy { it.foodId }
            .take(20)
            .map { it.toView() }

    fun log(me: User, body: FoodLogRequest): FoodLogView {
        requireConsent(me)
        requireActive(dsl, me.id)
        val date = validDate(body.date)
        val meal = validMeal(body.meal)
        val food = FoodService.visible(dsl, me.id, body.foodId ?: throw badRequest("invalid_food", "Yemek seç"))
        if (dsl.fetchCount(FOOD_LOG, FOOD_LOG.USER_ID.eq(me.id).and(FOOD_LOG.EATEN_ON.eq(date))) >= MAX_PER_DAY) throw dayFull()
        val record = dsl.newRecord(FOOD_LOG).apply {
            id = UUID.randomUUID()
            userId = me.id
            eatenOn = date
            this.meal = meal
            foodId = food.id
            name = food.name
            kcal = food.kcal
            proteinG = food.proteinG
            carbG = food.carbG
            fatG = food.fatG
            createdAt = now()
        }
        setAmount(record, body, food.id)
        dsl.executeInsert(record)
        return record.toView()
    }

    fun updateLog(me: User, id: UUID, body: FoodLogRequest): FoodLogView {
        val record = dsl.selectFrom(FOOD_LOG).where(FOOD_LOG.ID.eq(id)).and(FOOD_LOG.USER_ID.eq(me.id)).fetchOne()
            ?: throw notFound("Kayıt bulunamadı")
        if (body.meal != null) record.meal = validMeal(body.meal)
        if (body.grams != null || body.portionId != null) setAmount(record, body, record.foodId)
        dsl.executeUpdate(record)
        return record.toView()
    }

    fun deleteLog(me: User, id: UUID) {
        if (dsl.deleteFrom(FOOD_LOG).where(FOOD_LOG.ID.eq(id)).and(FOOD_LOG.USER_ID.eq(me.id)).execute() == 0) {
            throw notFound("Kayıt bulunamadı")
        }
    }

    /** Başka bir günün kayıtlarını (ya da tek öğününü) bu güne ekler; var olanlar silinmez. */
    fun copyDay(me: User, date: LocalDate, body: CopyDayRequest): DayView {
        requireConsent(me)
        val to = validDate(date)
        val from = body.from ?: to.minusDays(1)
        if (from == to) throw badRequest("invalid_date", "Başka bir gün seç")
        val meal = body.meal?.let(::validMeal)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUser(tx, me.id)
            requireActive(tx, me.id)
            val rows = entries(tx, me.id, from).filter { meal == null || it.meal == meal }
            if (rows.isEmpty()) throw conflict("nothing_to_copy", "O gün için kayıt yok")
            if (rows.size + entries(tx, me.id, to).size > MAX_PER_DAY) throw dayFull()
            rows.forEach { row ->
                val copy = tx.newRecord(FOOD_LOG)
                copy.from(row)
                copy.id = UUID.randomUUID()
                copy.eatenOn = to
                copy.createdAt = now()
                tx.executeInsert(copy)
            }
        }
        return dayOf(me.id, to)
    }

    // --- Hoca ---

    fun forTrainer(me: User, relationshipId: UUID, days: Int): TrainerNutritionView {
        val rel = requireTrainer(me, relationshipId)
        val profile = followedProfile(dsl, rel) ?: return TrainerNutritionView(false, false, null, false, null, false, emptyList())
        val student = userOf(dsl, rel.studentId)
        val blocked = isMinor(student) || profile.healthRisk
        val since = today().minusDays(days.coerceIn(1, 90) - 1L)
        val totals = if (!profile.shareLog) emptyList() else {
            dsl.selectFrom(FOOD_LOG)
                .where(FOOD_LOG.USER_ID.eq(rel.studentId)).and(FOOD_LOG.EATEN_ON.ge(since))
                .fetch()
                .groupBy { it.eatenOn }
                .map { (date, rows) -> totalsOf(date, rows) }
                .sortedByDescending { it.date }
        }
        return TrainerNutritionView(
            following = true,
            targetBlocked = blocked,
            target = targetView(student, profile),
            canSetTarget = trainerTargets && !blocked,
            minKcal = if (blocked) null else NutritionMath.minKcal(student.gender ?: "other"),
            shareLog = profile.shareLog,
            days = totals,
        )
    }

    fun dayForTrainer(me: User, relationshipId: UUID, date: LocalDate): DayView {
        val rel = requireTrainer(me, relationshipId)
        val profile = followedProfile(dsl, rel)
        if (profile?.shareLog != true) throw forbidden("Öğrencin günlük kayıtlarını paylaşmıyor")
        return dayOf(rel.studentId, date)
    }

    fun setByTrainer(me: User, relationshipId: UUID, body: TargetRequest): TrainerNutritionView {
        val rel = requireTrainer(me, relationshipId)
        requireTrainerTargets()
        val student = userOf(dsl, rel.studentId)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUser(tx, rel.studentId)
            val profile = followedProfile(tx, rel) ?: throw notFollowing()
            if (isMinor(student) || profile.healthRisk) throw noTarget()
            val amounts = validTarget(student, body)
            val weight = latestWeight(tx, rel.studentId)?.weightKg ?: throw missingWeight()
            putTarget(tx, me, amounts, weight, rel.studentId, "none")
            notify(tx, rel.studentId, "Hocan beslenme hedefini belirledi", me.displayName, rel.id)
        }
        return forTrainer(me, relationshipId, DEFAULT_DAYS)
    }

    /** Yalnızca ekranda görülen hedef onaylanır; öğrenci bu arada değiştirdiyse 409. */
    fun approve(me: User, relationshipId: UUID, body: ApproveTargetRequest): TrainerNutritionView {
        val rel = requireTrainer(me, relationshipId)
        requireTrainerTargets()
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUser(tx, rel.studentId)
            followedProfile(tx, rel) ?: throw notFollowing()
            val target = openTarget(tx, rel.studentId)
            if (target == null || target.id != body.targetId) {
                throw conflict("target_changed", "Öğrencin hedefini değiştirdi. Yeni halini incele.")
            }
            if (target.approval != "pending") return@transaction
            target.approval = "approved"
            target.approvedBy = me.id
            target.approvedAt = now()
            target.store()
            notify(tx, rel.studentId, "Hocan beslenme hedefini onayladı", me.displayName, rel.id)
        }
        return forTrainer(me, relationshipId, DEFAULT_DAYS)
    }

    fun keepByTrainer(me: User, relationshipId: UUID): TrainerNutritionView {
        val rel = requireTrainer(me, relationshipId)
        requireTrainerTargets()
        followedProfile(dsl, rel) ?: throw notFollowing()
        // Hedefi önceki hoca koymuş olabilir.
        keep(rel.studentId) { _, target -> target.setBy != rel.studentId }
        return forTrainer(me, relationshipId, DEFAULT_DAYS)
    }

    // --- Ortak ---

    private data class Input(
        val goal: String,
        val activity: String,
        val healthRisk: Boolean,
        val heightCm: BigDecimal,
        val weightKg: BigDecimal,
    )

    private fun validInput(user: UsersRecord, body: NutritionSetupRequest): Input {
        val goal = body.goal?.takeIf { it in NutritionMath.GOAL } ?: throw badRequest("invalid_goal", "Hedefini seç")
        val activity = body.activity?.takeIf { it in NutritionMath.ACTIVITY } ?: throw badRequest("invalid_activity", "Hareket düzeyini seç")
        val risk = body.healthRisk ?: throw badRequest("missing_health_answer", "Sağlık sorularını yanıtla")
        if (user.gender == null || user.birthDate == null) {
            throw badRequest("profile_incomplete", "Hesap için cinsiyetin ve doğum tarihin gerekli")
        }
        val height = body.heightCm ?: user.heightCm
            ?: throw badRequest("missing_height", "Boyunu gir")
        if (height < BigDecimal("100") || height > BigDecimal("250")) throw badRequest("invalid_height", "Boy 100 ile 250 cm arasında olmalı")
        val weight = body.weightKg?.let(::validWeight) ?: latestWeight(dsl, user.id)?.weightKg ?: throw missingWeight()
        return Input(goal, activity, risk, height, weight)
    }

    /** Boy ya da kilo silinmişse veya kilo verme önerilmiyorsa null. */
    private fun currentSuggestion(user: UsersRecord, profile: NutritionProfilesRecord): Suggestion? {
        if (isMinor(user) || profile.healthRisk || user.gender == null || user.birthDate == null) return null
        val height = user.heightCm?.takeIf { it >= BigDecimal("100") } ?: return null
        val weight = latestWeight(dsl, user.id)?.weightKg ?: return null
        if (profile.goal == "lose" && NutritionMath.underweight(height, weight)) return null
        return suggest(user, Input(profile.goal, profile.activity, false, height, weight))
    }

    private fun suggest(user: UsersRecord, input: Input): Suggestion {
        if (input.goal == "lose" && NutritionMath.underweight(input.heightCm, input.weightKg)) {
            throw conflict("underweight", "Boyuna göre kilon düşük olduğu için kilo verme hedefi önermiyoruz. Bir doktora ya da diyetisyene danış.")
        }
        val age = Period.between(user.birthDate, today()).years
        return NutritionMath.suggest(user.gender, age, input.heightCm, input.weightKg, input.goal, input.activity)
    }

    private data class Amounts(val kcal: Int, val protein: Int, val fat: Int)

    private fun validTarget(user: UsersRecord, body: TargetRequest): Amounts {
        val kcal = body.kcal ?: throw badRequest("invalid_kcal", "Günlük kaloriyi gir")
        val protein = body.proteinG ?: throw badRequest("invalid_protein", "Günlük proteini gir")
        val min = NutritionMath.minKcal(user.gender ?: "other")
        if (kcal < min) throw badRequest("kcal_too_low", "Günlük hedef $min kalorinin altında olamaz")
        if (kcal > NutritionMath.MAX_KCAL) throw badRequest("invalid_kcal", "Günlük hedef en fazla ${NutritionMath.MAX_KCAL} kalori olabilir")
        if (protein !in 20..NutritionMath.MAX_PROTEIN) {
            throw badRequest("invalid_protein", "Protein 20 ile ${NutritionMath.MAX_PROTEIN} gram arasında olmalı")
        }
        if (body.fatG != null && body.fatG !in NutritionMath.MIN_FAT..NutritionMath.MAX_FAT) {
            throw badRequest("invalid_fat", "Yağ ${NutritionMath.MIN_FAT} ile ${NutritionMath.MAX_FAT} gram arasında olmalı")
        }
        val fat = body.fatG ?: NutritionMath.defaultFat(kcal, protein)
        if (4 * protein + 9 * fat > kcal) throw badRequest("invalid_macros", "Protein ve yağ bu kaloriye sığmıyor")
        return Amounts(kcal, protein, fat)
    }

    private fun validWeight(weight: BigDecimal?): BigDecimal {
        if (weight == null || weight < BigDecimal("25") || weight > BigDecimal("400") || weight.stripTrailingZeros().scale() > 2) {
            throw badRequest("invalid_weight", "Kilo 25 ile 400 kg arasında olmalı")
        }
        return weight
    }

    private fun validDate(date: LocalDate?): LocalDate {
        val today = today()
        val d = date ?: today
        if (d.isAfter(today)) throw badRequest("invalid_date", "Gelecek güne kayıt girilemez")
        if (d.isBefore(today.minusDays(MAX_PAST_DAYS))) throw badRequest("invalid_date", "En fazla $MAX_PAST_DAYS gün öncesine kayıt girilebilir")
        return d
    }

    private fun validMeal(meal: String?): String =
        meal?.takeIf { it in MEALS } ?: throw badRequest("invalid_meal", "Öğün seç")

    private fun setAmount(record: FoodLogRecord, body: FoodLogRequest, foodId: UUID?) {
        val grams: BigDecimal
        if (body.portionId != null) {
            val count = body.count ?: BigDecimal.ONE
            if (count < BigDecimal("0.1") || count > BigDecimal("100")) throw badRequest("invalid_amount", "Porsiyon sayısı geçerli değil")
            val portion = foodId?.let {
                dsl.selectFrom(FOOD_PORTIONS).where(FOOD_PORTIONS.ID.eq(body.portionId)).and(FOOD_PORTIONS.FOOD_ID.eq(it)).fetchOne()
            } ?: throw badRequest("invalid_portion", "Porsiyon bulunamadı")
            grams = portion.grams * count
            record.portionLabel = portion.label
            record.portionCount = count.setScale(2, RoundingMode.HALF_UP)
        } else {
            grams = body.grams ?: throw badRequest("invalid_amount", "Miktarı gir")
            record.portionLabel = null
            record.portionCount = null
        }
        if (grams < FoodService.MIN_GRAMS || grams > FoodService.MAX_GRAMS) {
            throw badRequest("invalid_amount", "Miktar 0,1 ile 5000 gram arasında olmalı")
        }
        record.grams = grams.setScale(1, RoundingMode.HALF_UP)
    }

    /** Seçilen aktif hoca; seçim yoksa tek hoca. Hocası olmayan için null. */
    private fun chooseTrainer(studentId: UUID, relationshipId: UUID?): RelationshipsRecord? {
        val active = dsl.selectFrom(RELATIONSHIPS)
            .where(RELATIONSHIPS.STUDENT_ID.eq(studentId)).and(RELATIONSHIPS.STATUS.eq(RelationshipStatus.ACTIVE))
            .fetch()
        if (relationshipId != null) return active.firstOrNull { it.id == relationshipId } ?: throw notFound("Hoca bulunamadı")
        if (active.size > 1) throw badRequest("trainer_required", "Beslenmeni hangi hocanın takip edeceğini seç")
        return active.firstOrNull()
    }

    private fun trainersOf(studentId: UUID): List<NutritionTrainerView> =
        dsl.select(RELATIONSHIPS.ID, USERS.DISPLAY_NAME).from(RELATIONSHIPS).join(USERS).on(USERS.ID.eq(RELATIONSHIPS.TRAINER_ID))
            .where(RELATIONSHIPS.STUDENT_ID.eq(studentId)).and(RELATIONSHIPS.STATUS.eq(RelationshipStatus.ACTIVE))
            .orderBy(USERS.DISPLAY_NAME)
            .fetch { NutritionTrainerView(it.value1(), it.value2()) }

    private fun requireTrainer(me: User, relationshipId: UUID): RelationshipsRecord {
        val rel = relationships.requireActiveForParty(me, relationshipId)
        if (rel.trainerId != me.id) throw forbidden()
        return rel
    }

    /** Öğrenci takip yapıyor ve bu bağlantının hocasını seçtiyse profili. */
    private fun followedProfile(tx: DSLContext, rel: RelationshipsRecord): NutritionProfilesRecord? =
        profileOf(tx, rel.studentId)?.takeIf { it.active && it.relationshipId == rel.id }

    private fun followingRelationship(tx: DSLContext, profile: NutritionProfilesRecord): RelationshipsRecord? =
        profile.relationshipId?.let {
            tx.selectFrom(RELATIONSHIPS).where(RELATIONSHIPS.ID.eq(it)).and(RELATIONSHIPS.STATUS.eq(RelationshipStatus.ACTIVE)).fetchOne()
        }

    private fun profileOf(tx: DSLContext, userId: UUID): NutritionProfilesRecord? =
        tx.selectFrom(NUTRITION_PROFILES).where(NUTRITION_PROFILES.USER_ID.eq(userId)).fetchOne()

    private fun requireActive(tx: DSLContext, userId: UUID): NutritionProfilesRecord =
        profileOf(tx, userId)?.takeIf { it.active } ?: throw conflict("nutrition_not_started", "Önce beslenme takibini başlat")

    private fun requireConsent(me: User): UsersRecord {
        val user = userOf(dsl, me.id)
        if (user.healthConsentAt == null) {
            throw conflict("health_consent_required", "Beslenme takibi için Profil'den sağlık verilerin için açık rıza vermelisin.")
        }
        return user
    }

    private fun requireTrainerTargets() {
        if (!trainerTargets) throw forbidden("Beslenme hedefini şu an yalnızca öğrenci belirleyebilir")
    }

    private fun userOf(tx: DSLContext, id: UUID): UsersRecord = tx.selectFrom(USERS).where(USERS.ID.eq(id)).fetchSingle()

    /** Aynı kişinin hedef ve kayıt değişiklikleri sırayla çalışsın; rıza bu arada geri alındıysa yazılmaz. */
    private fun lockUser(tx: DSLContext, id: UUID) {
        val user = tx.selectFrom(USERS).where(USERS.ID.eq(id)).forUpdate().fetchSingle()
        if (user.healthConsentAt == null) throw conflict("health_consent_required", "Beslenme takibi için sağlık verisi rızası gerekli.")
    }

    private fun isMinor(user: UsersRecord): Boolean = user.birthDate?.isAfter(today().minusYears(18)) == true

    /** Hocanın ve öğrencinin girdiklerinden en yenisi; aynı günde sonradan girilen. */
    private fun latestWeight(tx: DSLContext, userId: UUID): WeightView? =
        tx.selectFrom(BODY_MEASUREMENTS)
            .where(BODY_MEASUREMENTS.USER_ID.eq(userId)).and(BODY_MEASUREMENTS.WEIGHT_KG.isNotNull)
            .orderBy(BODY_MEASUREMENTS.MEASURED_ON.desc(), BODY_MEASUREMENTS.CREATED_AT.desc()).limit(1)
            .fetchOne { WeightView(it.weightKg, it.measuredOn, it.recordedBy == userId) }

    /** Öğrencinin kilosu ölçüm geçmişine yazılır; aynı gün yeniden girerse kendi kaydı düzelir, hocanınkine dokunulmaz. */
    private fun saveWeight(tx: DSLContext, user: UsersRecord, weight: BigDecimal, confirmed: Boolean) {
        val latest = latestWeight(tx, user.id)
        if (!confirmed && latest != null && (weight - latest.weightKg).abs() >= SUSPICIOUS_KG) {
            throw conflict("confirm_weight", "Son kilon ${plain(latest.weightKg)} kg. ${plain(weight)} kg doğru mu?")
        }
        val record = tx.selectFrom(BODY_MEASUREMENTS)
            .where(BODY_MEASUREMENTS.USER_ID.eq(user.id)).and(BODY_MEASUREMENTS.RECORDED_BY.eq(user.id))
            .and(BODY_MEASUREMENTS.MEASURED_ON.eq(today()))
            .orderBy(BODY_MEASUREMENTS.CREATED_AT.desc()).limit(1).fetchOne()
            ?: tx.newRecord(BODY_MEASUREMENTS).apply {
                id = UUID.randomUUID()
                userId = user.id
                recordedBy = user.id
                measuredOn = today()
            }
        record.weightKg = weight
        // Büyüme çağında o günkü boy da saklanır (MeasurementService ile aynı).
        if (isMinor(user)) record.heightCm = user.heightCm
        record.createdAt = now()
        record.store()
    }

    private fun openTarget(tx: DSLContext, userId: UUID): NutritionTargetsRecord? =
        tx.selectFrom(NUTRITION_TARGETS).where(NUTRITION_TARGETS.USER_ID.eq(userId)).and(NUTRITION_TARGETS.ENDED_AT.isNull).fetchOne()

    private fun endTargets(tx: DSLContext, userId: UUID) =
        tx.update(NUTRITION_TARGETS).set(NUTRITION_TARGETS.ENDED_AT, now())
            .where(NUTRITION_TARGETS.USER_ID.eq(userId)).and(NUTRITION_TARGETS.ENDED_AT.isNull)
            .execute()

    private fun putTarget(tx: DSLContext, by: User, amounts: Amounts, weight: BigDecimal, userId: UUID, approval: String) {
        endTargets(tx, userId)
        val record = tx.newRecord(NUTRITION_TARGETS).apply {
            id = UUID.randomUUID()
            this.userId = userId
            kcal = amounts.kcal
            proteinG = amounts.protein
            fatG = amounts.fat
            weightKg = weight
            setBy = by.id
            this.approval = approval
            createdAt = now()
        }
        tx.executeInsert(record)
    }

    /** Kilo değişince "hedef güncellensin mi" sorusu: hocanın koyduğu hedefte takip eden hocaya, öyle bir hoca yoksa öğrenciye sorulur. */
    private fun trainerDecides(tx: DSLContext, profile: NutritionProfilesRecord, setByTrainer: Boolean): Boolean =
        setByTrainer && trainerTargets && followingRelationship(tx, profile) != null

    private fun keep(userId: UUID, allowed: (DSLContext, NutritionTargetsRecord) -> Boolean) {
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            lockUser(tx, userId)
            val target = openTarget(tx, userId)?.takeIf { allowed(tx, it) } ?: throw notFound("Hedef bulunamadı")
            latestWeight(tx, userId)?.let { target.weightKg = it.weightKg }
            target.store()
        }
    }

    private fun pendingFor(rel: RelationshipsRecord?): String = if (rel != null && trainerTargets) "pending" else "none"

    private fun askApproval(tx: DSLContext, student: User, rel: RelationshipsRecord?) {
        if (pendingFor(rel) == "pending") {
            notify(tx, rel!!.trainerId, "Beslenme hedefi onayını bekliyor", student.displayName, rel.id)
        }
    }

    /** Hedefin kendisi bildirime yazılmaz: sağlık verisi kilit ekranında görünmesin. */
    private fun notify(tx: DSLContext, userId: UUID, title: String, body: String, relationshipId: UUID) =
        NotificationService.enqueue(tx, userId, title, body, nutritionRelationshipId = relationshipId)

    /** Yaş ya da sağlık yanıtı hedefe engelse eski hedef de gösterilmez. Takip eden hoca kalmadıysa onay beklenmez. */
    private fun targetView(user: UsersRecord, profile: NutritionProfilesRecord): TargetView? {
        if (isMinor(user) || profile.healthRisk) return null
        val target = openTarget(dsl, user.id) ?: return null
        val waiting = target.approval == "pending" && trainerTargets && followingRelationship(dsl, profile) != null
        val change = latestWeight(dsl, user.id)?.let { it.weightKg - target.weightKg }
        return TargetView(
            id = target.id,
            kcal = target.kcal,
            proteinG = target.proteinG,
            fatG = target.fatG,
            carbG = NutritionMath.carbs(target.kcal, target.proteinG, target.fatG),
            setBy = if (target.setBy == user.id) "student" else "trainer",
            approval = if (target.approval == "pending" && !waiting) "none" else target.approval,
            createdAt = target.createdAt,
            weightChangeKg = change?.takeIf { it.abs() >= NOTABLE_KG },
        )
    }

    private fun entries(tx: DSLContext, userId: UUID, date: LocalDate): List<FoodLogRecord> =
        tx.selectFrom(FOOD_LOG).where(FOOD_LOG.USER_ID.eq(userId)).and(FOOD_LOG.EATEN_ON.eq(date)).orderBy(FOOD_LOG.CREATED_AT).fetch()

    private fun dayOf(userId: UUID, date: LocalDate): DayView {
        val rows = entries(dsl, userId, date)
        return DayView(totalsOf(date, rows), rows.map { it.toView() })
    }

    private fun totalsOf(date: LocalDate, rows: List<FoodLogRecord>): DayTotals {
        fun sum(value: (FoodLogRecord) -> BigDecimal?) =
            rows.sumOf { r -> value(r)?.let { it * r.grams } ?: BigDecimal.ZERO }.divide(HUNDRED, 0, RoundingMode.HALF_UP).toInt()
        return DayTotals(date, sum { it.kcal }, sum { it.proteinG }, sum { it.carbG }, sum { it.fatG }, rows.size)
    }

    private fun FoodLogRecord.toView(): FoodLogView {
        fun amount(per100: BigDecimal?) = per100?.multiply(grams)?.divide(HUNDRED, 1, RoundingMode.HALF_UP)
        return FoodLogView(id, meal, foodId, name, grams, portionLabel, portionCount, amount(kcal)!!, amount(proteinG), amount(carbG), amount(fatG))
    }

    private fun noTarget() =
        conflict("target_blocked", "Bu durumda uygulama kalori hedefi vermiyor. Bir doktora ya da diyetisyene danışılmalı.")

    private fun notFollowing() = conflict("nutrition_not_started", "Öğrencin beslenme takibini seninle başlatmadı")
    private fun missingWeight() = badRequest("missing_weight", "Kilonu gir")
    private fun dayFull() = conflict("day_full", "Bir güne en fazla $MAX_PER_DAY kayıt girilebilir")

    private fun plain(value: BigDecimal) = value.stripTrailingZeros().toPlainString().replace('.', ',')
    private fun today(): LocalDate = LocalDate.now(clock.withZone(SessionRules.ZONE))
    private fun now(): OffsetDateTime = OffsetDateTime.now(clock)

    companion object {
        private val MEALS = setOf("breakfast", "lunch", "dinner", "snack")
        private val HUNDRED = BigDecimal("100")
        private val SUSPICIOUS_KG = BigDecimal("10")
        private val NOTABLE_KG = BigDecimal("2.5")
        private const val MAX_PER_DAY = 100
        private const val MAX_PAST_DAYS = 30L
        private const val DEFAULT_DAYS = 14

        /** Rıza geri alınınca ve hesap silinince kişinin bütün beslenme verisi silinir. */
        fun deleteFor(tx: DSLContext, userId: UUID) {
            tx.deleteFrom(FOOD_LOG).where(FOOD_LOG.USER_ID.eq(userId)).execute()
            tx.deleteFrom(FOODS).where(FOODS.OWNER_ID.eq(userId)).execute()
            tx.deleteFrom(NUTRITION_TARGETS).where(NUTRITION_TARGETS.USER_ID.eq(userId)).execute()
            tx.deleteFrom(NUTRITION_PROFILES).where(NUTRITION_PROFILES.USER_ID.eq(userId)).execute()
        }
    }
}
