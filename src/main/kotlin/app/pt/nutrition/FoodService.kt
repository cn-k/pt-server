package app.pt.nutrition

import app.pt.api.badRequest
import app.pt.api.conflict
import app.pt.api.notFound
import app.pt.db.generated.Tables.FOODS
import app.pt.db.generated.Tables.FOOD_PORTIONS
import app.pt.db.generated.tables.records.FoodsRecord
import app.pt.users.User
import org.jooq.DSLContext
import java.math.BigDecimal
import java.text.Collator
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID

data class PortionView(val id: UUID, val label: String, val grams: BigDecimal)

/** Değerler 100 gram içindir. `mine`: kişinin kendi yemeği ya da hazır yemekte yaptığı düzeltme (`correctionOf`). */
data class FoodView(
    val id: UUID,
    val name: String,
    val category: String?,
    val kcal: BigDecimal,
    val proteinG: BigDecimal?,
    val carbG: BigDecimal?,
    val fatG: BigDecimal?,
    val portions: List<PortionView>,
    val mine: Boolean,
    val correctionOf: UUID?,
    /** "usda", "usda_similar", "recipe", "turkomp", "user" */
    val source: String,
)

data class PortionInput(val label: String?, val grams: BigDecimal?)

data class FoodInput(
    val name: String? = null,
    val kcal: BigDecimal? = null,
    val proteinG: BigDecimal? = null,
    val carbG: BigDecimal? = null,
    val fatG: BigDecimal? = null,
    /** Verilmezse güncellemede porsiyonlar olduğu gibi kalır. */
    val portions: List<PortionInput>? = null,
)

/** Hazır yemekler ve kişinin kendi yemekleri. Hazır yemek değiştirilemez; düzeltme kişiye özel kopya oluşturur. */
class FoodService(private val dsl: DSLContext, private val clock: Clock) {
    fun list(me: User): List<FoodView> {
        val rows = dsl.selectFrom(FOODS).where(FOODS.OWNER_ID.isNull.or(FOODS.OWNER_ID.eq(me.id))).fetch()
        val corrected = rows.mapNotNull { it.baseFoodId }.toSet()
        // Harf koduna göre sıralanırsa Ç, Ş, Ü ile başlayanlar Z'den sonra kalır.
        val alphabetical = Collator.getInstance(TR)
        return views(rows.filter { it.id !in corrected }.sortedWith { a, b -> alphabetical.compare(a.name, b.name) })
    }

    fun create(me: User, body: FoodInput): FoodView {
        val name = validName(body.name)
        validate(body)
        if (dsl.fetchCount(FOODS, FOODS.OWNER_ID.eq(me.id)) >= MAX_OWN) {
            throw conflict("too_many_foods", "En fazla $MAX_OWN yemek ekleyebilirsin")
        }
        return save(me, body, name, category = null, baseId = null, defaults = emptyList())
    }

    /** Kendi yemeğini değiştirir; hazır yemekte kişiye özel düzeltme oluşturur. Geçmiş kayıtlar etkilenmez. */
    fun update(me: User, id: UUID, body: FoodInput): FoodView {
        val food = visible(dsl, me.id, id)
        validate(body)
        if (food.ownerId == null) {
            val existing = dsl.selectFrom(FOODS).where(FOODS.OWNER_ID.eq(me.id)).and(FOODS.BASE_FOOD_ID.eq(id)).fetchOne()
            if (existing != null) return update(me, existing.id, body)
            val portions = portionsOf(listOf(id))[id].orEmpty().map { PortionInput(it.label, it.grams) }
            return save(me, body, body.name?.let(::validName) ?: food.name, food.category, id, portions)
        }
        body.name?.let { food.name = validName(it) }
        apply(food, body)
        dsl.transaction { cfg ->
            val tx = cfg.dsl()
            tx.executeUpdate(food)
            if (body.portions != null) {
                tx.deleteFrom(FOOD_PORTIONS).where(FOOD_PORTIONS.FOOD_ID.eq(id)).execute()
                insertPortions(tx, id, body.portions)
            }
        }
        return views(listOf(food)).single()
    }

    /** Kendi yemeğini siler; düzeltme silinince hazır yemek geri gelir. Geçmiş kayıtlar kalır. */
    fun delete(me: User, id: UUID) {
        val deleted = dsl.deleteFrom(FOODS).where(FOODS.ID.eq(id)).and(FOODS.OWNER_ID.eq(me.id)).execute()
        if (deleted == 0) throw notFound("Yemek bulunamadı")
    }

    private fun save(me: User, body: FoodInput, name: String, category: String?, baseId: UUID?, defaults: List<PortionInput>): FoodView {
        val record = dsl.newRecord(FOODS).apply {
            id = UUID.randomUUID()
            ownerId = me.id
            baseFoodId = baseId
            this.name = name
            this.category = category
            source = "user"
            createdAt = OffsetDateTime.now(clock)
        }
        apply(record, body)
        dsl.transaction { cfg ->
            cfg.dsl().executeInsert(record)
            insertPortions(cfg.dsl(), record.id, body.portions ?: defaults)
        }
        return views(listOf(record)).single()
    }

    private fun apply(record: FoodsRecord, body: FoodInput) {
        record.kcal = body.kcal
        record.proteinG = body.proteinG
        record.carbG = body.carbG
        record.fatG = body.fatG
    }

    private fun insertPortions(tx: DSLContext, foodId: UUID, portions: List<PortionInput>) =
        portions.forEachIndexed { i, p ->
            tx.insertInto(FOOD_PORTIONS)
                .set(FOOD_PORTIONS.ID, UUID.randomUUID())
                .set(FOOD_PORTIONS.FOOD_ID, foodId)
                .set(FOOD_PORTIONS.LABEL, p.label!!.trim())
                .set(FOOD_PORTIONS.GRAMS, p.grams)
                .set(FOOD_PORTIONS.POSITION, i)
                .execute()
        }

    private fun validName(name: String?): String {
        val n = name?.trim().orEmpty()
        if (n.isEmpty() || n.length > 120) throw badRequest("invalid_name", "Yemek adı 1 ile 120 karakter arasında olmalı")
        return n
    }

    private fun validate(body: FoodInput) {
        val kcal = body.kcal ?: throw badRequest("invalid_kcal", "100 gramın kalorisini gir")
        if (kcal.signum() < 0 || kcal > MAX_KCAL) throw badRequest("invalid_kcal", "100 gramın kalorisi 0 ile 900 arasında olmalı")
        val macros = listOfNotNull(body.proteinG, body.carbG, body.fatG)
        if (macros.any { it.signum() < 0 } || macros.fold(BigDecimal.ZERO, BigDecimal::add) > BigDecimal("100")) {
            throw badRequest("invalid_macros", "100 gramdaki protein, karbonhidrat ve yağın toplamı 100 gramı geçemez")
        }
        val portions = body.portions.orEmpty()
        val valid = portions.size <= 10 && portions.all {
            val label = it.label?.trim().orEmpty()
            label.isNotEmpty() && label.length <= 40 && it.grams != null && it.grams >= MIN_GRAMS && it.grams <= MAX_GRAMS
        }
        if (!valid) throw badRequest("invalid_portion", "Porsiyonun adı ve gramı geçerli olmalı")
    }

    private fun portionsOf(ids: List<UUID>): Map<UUID, List<PortionView>> =
        dsl.selectFrom(FOOD_PORTIONS).where(FOOD_PORTIONS.FOOD_ID.`in`(ids)).orderBy(FOOD_PORTIONS.POSITION).fetch()
            .groupBy({ it.foodId }, { PortionView(it.id, it.label, it.grams) })

    private fun views(rows: List<FoodsRecord>): List<FoodView> {
        val portions = portionsOf(rows.map { it.id })
        return rows.map {
            FoodView(it.id, it.name, it.category, it.kcal, it.proteinG, it.carbG, it.fatG, portions[it.id].orEmpty(), it.ownerId != null, it.baseFoodId, it.source)
        }
    }

    companion object {
        private const val MAX_OWN = 500
        private val MAX_KCAL = BigDecimal("900")
        val MIN_GRAMS = BigDecimal("0.1")
        val MAX_GRAMS = BigDecimal("5000")
        private val TR = java.util.Locale.forLanguageTag("tr-TR")

        /** Hazır ya da kişinin kendi yemeği; başkasınınki 404. */
        fun visible(dsl: DSLContext, userId: UUID, id: UUID): FoodsRecord =
            dsl.selectFrom(FOODS).where(FOODS.ID.eq(id)).and(FOODS.OWNER_ID.isNull.or(FOODS.OWNER_ID.eq(userId))).fetchOne()
                ?: throw notFound("Yemek bulunamadı")
    }
}
