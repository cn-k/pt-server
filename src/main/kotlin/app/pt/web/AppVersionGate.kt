package app.pt.web

import app.pt.api.ApiException

/**
 * Çok eski uygulama sürümlerini API'den ayırır. Uygulama her istekte `X-App-Version` başlığını gönderir; başlık
 * en düşük desteklenen sürümden eskiyse 426 döner ve uygulama "Güncelleme gerekli" ekranını gösterir.
 * Başlığı hiç göndermeyen (sürüm bilgisi olmayan) istemciler engellenmez. `minVersion` boşsa kontrol kapalıdır.
 */
class AppVersionGate(private val minVersion: String?) {
    private val min = minVersion?.let { parse(it) }

    fun check(header: String?) {
        val min = min ?: return
        val version = header?.let { parse(it) } ?: return
        if (compare(version, min) < 0) {
            throw ApiException(426, "upgrade_required", "Uygulamanın yeni sürümünü kullanmanız gerekiyor")
        }
    }

    private fun parse(text: String): List<Int>? =
        text.trim().split('.').map { it.toIntOrNull() ?: return null }.takeIf { it.isNotEmpty() }

    private fun compare(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = (a.getOrElse(i) { 0 }).compareTo(b.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }
}
