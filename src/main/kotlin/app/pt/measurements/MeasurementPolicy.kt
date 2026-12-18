package app.pt.measurements

/**
 * Ölçümü kimin girebileceği. Öğrenciye açmak için [STUDENT_CAN_ADD] true yapılır: uygulama izni
 * `canAddMeasurement` alanından okuduğu için mobilde değişiklik gerekmez.
 */
object MeasurementPolicy {
    const val STUDENT_CAN_ADD = false

    fun canAdd(isTrainer: Boolean): Boolean = isTrainer || STUDENT_CAN_ADD
}
