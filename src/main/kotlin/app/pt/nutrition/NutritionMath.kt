package app.pt.nutrition

import java.math.BigDecimal
import kotlin.math.roundToInt

data class Suggestion(
    /** Dinlenirken yakılan (Mifflin-St Jeor). */
    val restingKcal: Int,
    /** Hareketle birlikte günlük ihtiyaç. */
    val maintenanceKcal: Int,
    val kcal: Int,
    val proteinG: Int,
    /** Hedef bunun altına inemez. */
    val minKcal: Int,
)

/** Günlük kalori ve protein önerisi. Yalnızca tahmindir. */
object NutritionMath {
    val ACTIVITY = mapOf("low" to 1.2, "light" to 1.375, "medium" to 1.55, "high" to 1.725)
    val GOAL = mapOf("lose" to 0.85, "keep" to 1.0, "gain" to 1.10)
    const val PROTEIN_PER_KG = 1.6
    const val MAX_KCAL = 6000
    const val MAX_PROTEIN = 400

    /** Alt sınırlar geçici: yayından önce uzmana doğrulatılacak. Cinsiyeti "diğer" olanda iki değerin ortası. */
    fun minKcal(gender: String): Int = when (gender) {
        "male" -> 1500
        "female" -> 1200
        else -> 1350
    }

    fun suggest(gender: String, age: Int, heightCm: BigDecimal, weightKg: BigDecimal, goal: String, activity: String): Suggestion {
        val offset = when (gender) {
            "male" -> 5
            "female" -> -161
            else -> -78
        }
        val resting = 10 * weightKg.toDouble() + 6.25 * heightCm.toDouble() - 5 * age + offset
        val maintenance = resting * ACTIVITY.getValue(activity)
        val min = minKcal(gender)
        return Suggestion(
            restingKcal = roundTo10(resting),
            maintenanceKcal = roundTo10(maintenance),
            kcal = roundTo10(maintenance * GOAL.getValue(goal)).coerceIn(min, MAX_KCAL),
            proteinG = (weightKg.toDouble() * PROTEIN_PER_KG).roundToInt().coerceAtMost(MAX_PROTEIN),
            minKcal = min,
        )
    }

    /** Beden kitle indeksi zayıf sınırının (18,5) altında mı; bu durumda kilo verme hedefi önerilmez. */
    fun underweight(heightCm: BigDecimal, weightKg: BigDecimal): Boolean {
        val m = heightCm.toDouble() / 100
        return weightKg.toDouble() / (m * m) < 18.5
    }

    private fun roundTo10(value: Double): Int = (value / 10).roundToInt() * 10
}
