package app.pt.web

import com.fasterxml.jackson.databind.ObjectMapper
import io.javalin.config.RoutesConfig
import io.javalin.http.ContentType

/**
 * Mağazaların istediği herkese açık sayfalar: gizlilik politikası, hesap silme ve davet bağlantısı.
 * Gizlilik metni uygulamadakiyle aynıdır (`privacy.json`, pt-mobile `src/lib/privacy.ts`'ten üretilir; metin
 * değişince yeniden dışa aktarılmalı). Köşeli parantezli yerler ortam değişkenleriyle doldurulur.
 */
data class PublicInfo(
    val controllerName: String? = null,
    val controllerAddress: String? = null,
    val contactEmail: String? = null,
    val hostingProvider: String? = null,
    val playStoreUrl: String? = null,
    val appStoreUrl: String? = null,
)

class PublicPages(private val info: PublicInfo) {
    private data class Section(val title: String, val body: String)

    private val privacy: Pair<String, List<Section>> by lazy {
        val tree = ObjectMapper().readTree(javaClass.getResourceAsStream("/privacy.json")!!)
        tree["version"].asText() to tree["sections"].map { Section(it["title"].asText(), it["body"].asText()) }
    }

    fun register(app: RoutesConfig) {
        app.get("/") { ctx -> ctx.contentType(ContentType.HTML).result(homePage()) }
        app.get("/privacy") { ctx -> ctx.contentType(ContentType.HTML).result(privacyPage()) }
        app.get("/delete-account") { ctx -> ctx.contentType(ContentType.HTML).result(deletePage()) }
        app.get("/invite/{code}") { ctx -> ctx.contentType(ContentType.HTML).result(invitePage(ctx.pathParam("code"))) }
    }

    private fun fill(text: String): String = text
        .replace("[VERİ SORUMLUSU ADI / UNVANI]", info.controllerName ?: "[VERİ SORUMLUSU ADI / UNVANI]")
        .replace("[ADRES]", info.controllerAddress ?: "[ADRES]")
        .replace("[İLETİŞİM E-POSTASI]", info.contactEmail ?: "[İLETİŞİM E-POSTASI]")
        .replace("[SUNUCU SAĞLAYICISI, ÜLKE]", info.hostingProvider ?: "[SUNUCU SAĞLAYICISI, ÜLKE]")

    /** Ana sayfa; mağazalardaki "web sitesi" ve "destek" adresi olarak kullanılır. */
    private fun homePage(): String {
        val mail = info.contactEmail?.let { "<a href=\"mailto:${esc(it)}\">${esc(it)}</a>" }
        val stores = listOfNotNull(
            info.playStoreUrl?.let { "<a class=\"btn\" href=\"${esc(it)}\">Google Play'den indir</a>" },
            info.appStoreUrl?.let { "<a class=\"btn\" href=\"${esc(it)}\">App Store'dan indir</a>" },
        ).joinToString("")
        return page(
            "Fitle",
            """
            <h1>Fitle</h1>
            <p>Fitle, personal trainer'lar ve öğrencileri için ders takvimi, ders paketi, antrenman ve ölçüm takip uygulamasıdır.
            Hoca öğrencisini davet eder; ders istekleri, paketler, antrenman setleri ve gelişim tek yerde tutulur.</p>
            ${if (stores.isNotEmpty()) "<p>$stores</p>" else ""}
            <h2>Destek</h2>
            <p>Sorularınız, önerileriniz ve veri talepleriniz için ${mail ?: "uygulamadaki <b>Profil → Geri bildirim</b> bölümünü"} kullanabilirsiniz.</p>
            <h2>Bağlantılar</h2>
            <p><a href="/privacy">Gizlilik politikası ve KVKK aydınlatma metni</a><br>
            <a href="/delete-account">Hesabı ve verileri silme</a></p>
            """.trimIndent(),
        )
    }

    private fun privacyPage(): String {
        val body = privacy.second.joinToString("") { "<h2>${esc(it.title)}</h2>${paragraphs(fill(it.body))}" }
        return page("Gizlilik Politikası", "<h1>Fitle Gizlilik Politikası ve KVKK Aydınlatma Metni</h1>$body")
    }

    private fun deletePage(): String {
        val mail = info.contactEmail?.let { "<a href=\"mailto:${esc(it)}\">${esc(it)}</a>" } ?: "[İLETİŞİM E-POSTASI]"
        return page(
            "Hesabı ve verileri silme",
            """
            <h1>Fitle hesabını silme</h1>
            <h2>Uygulamadan</h2>
            <p>1. Fitle'ı açın ve <b>Profil</b> sekmesine gidin.<br>2. En alttaki <b>Hesabımı sil</b>'e dokunun ve onaylayın.</p>
            <h2>Uygulamaya erişemiyorsanız</h2>
            <p>Hesabınızla kayıtlı e-posta adresinden $mail adresine "Hesabımı sil" yazan bir e-posta gönderin.</p>
            <h2>Ne silinir, ne kalır?</h2>
            <p>E-posta, telefon, doğum tarihi, cinsiyet, boy, vücut ölçümleriniz, sağlık formunuz (PAR-Q+), beslenme bilgileriniz,
            kendi antrenmanlarınız ve hocalarınızın sizin için tuttuğu notlar silinir; aktif çalışmalarınız sona erer.
            Birlikte çalıştığınız kişinin geçmiş ders ve paket kayıtlarının bozulmaması için adınız bu kayıtlarda "(hesap silindi)" ekiyle kalır.
            Aynı e-postayla yeniden kayıt olursanız boş, yeni bir hesapla başlarsınız.</p>
            <p>Ayrıntılar için <a href="/privacy">gizlilik politikasına</a> bakın.</p>
            """.trimIndent(),
        )
    }

    private fun invitePage(rawCode: String): String {
        val code = rawCode.uppercase().takeIf { it.matches(Regex("[A-Z0-9]{4,12}")) }
            ?: return page("Davet", "<h1>Davet bulunamadı</h1><p>Bu bağlantı geçersiz. Hocanızdan yeni bir davet isteyin.</p>")
        val open = "fitle://invite/$code"
        val stores = listOfNotNull(
            info.playStoreUrl?.let { "<a class=\"btn alt\" href=\"${esc(it)}\">Google Play'den indir</a>" },
            info.appStoreUrl?.let { "<a class=\"btn alt\" href=\"${esc(it)}\">App Store'dan indir</a>" },
        ).joinToString("")
        return page(
            "Fitle daveti",
            """
            <h1>Fitle'a davet edildiniz</h1>
            <p>Hocanız sizi Fitle'a ekledi. Uygulama kuruluysa aşağıdaki düğmeyle açın.</p>
            <p><a class="btn" href="${esc(open)}">Fitle'da aç</a></p>
            <p>Uygulama kurulu değilse önce indirin, sonra bu bağlantıya yeniden dokunun:</p>
            <p>$stores</p>
            <p>Ya da uygulamada davet kodunu elle girin:</p>
            <p class="code">$code</p>
            """.trimIndent(),
        )
    }

    private fun paragraphs(text: String) = text.split("\n").joinToString("") { "<p>${esc(it)}</p>" }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun page(title: String, body: String) = """
        <!doctype html><html lang="tr"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <title>${esc(title)} · Fitle</title>
        <style>
        body{font-family:-apple-system,system-ui,sans-serif;max-width:680px;margin:0 auto;padding:24px;line-height:1.55;color:#1c1c1e}
        h1{font-size:24px}h2{font-size:18px;margin-top:28px}a{color:#208AEF}
        .btn{display:inline-block;background:#208AEF;color:#fff;padding:12px 20px;border-radius:12px;text-decoration:none;font-weight:600;margin:4px 8px 4px 0}
        .btn.alt{background:#e6f4fe;color:#208AEF}
        .code{font-size:32px;letter-spacing:6px;font-weight:700}
        </style></head><body>$body</body></html>
    """.trimIndent()
}
