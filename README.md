# pt-server

Personal trainer uygulamasının backend'i: Kotlin, Javalin 7, PostgreSQL (jOOQ + Flyway), Firebase Auth.

## Bu sürümde olanlar

- Kullanıcı: Firebase token'ı ile ilk istekte otomatik kayıt, isim güncelleme
- Hoca ↔ öğrenci bağlantısı: davet kodu/link (öğrenci kabul edince aktif), e-posta ile istek (karşı taraf onaylar), bağlantıyı bitirme
- Dersler: tek ders veya haftalık tekrar, iki yönlü istek ve onay, "sadece bu" / "bu ve sonrası" iptal
- Kurallar: 30 dakikalık adım, 30-240 dk süre, hoca ve öğrenci çakışma kontrolü (hoca için veritabanı kısıtı da var)
- Zamanlanmış iş (saatte bir): tekrarlayan dersleri 12 hafta ileriye üretir, geçmiş dersleri "tamamlandı" yapar
- Bağlantı bitince gelecekteki dersler iptal olur, geçmiş dersler eski hoca adıyla kalır

Henüz olmayanlar: program ve set girişi, paket/kredi işlemleri (tablolar hazır), bildirimler, salon kapasitesi ve müsaitlik kontrolü.

## Gereksinimler

- JDK 21
- Bir PostgreSQL (Railway'deki geliştirme veritabanı olabilir). Docker gerekmez.

Gradle ayrıca kurulmaz, depodaki `./gradlew` kendini indirir.

## Kurulum

1. `.env.example` dosyasını `.env` adıyla kopyalayın ve değerleri doldurun.
2. Railway'de geliştirme için bir PostgreSQL açın (`DATABASE_URL`). Bilgisayarınızdan bağlanmak için Railway'in verdiği `DATABASE_PUBLIC_URL` değerini kullanın.

> **Uyarı:** Testler veritabanındaki her şeyi silip baştan kurar. `TEST_DATABASE_URL` verirseniz oraya asla geliştirme veya canlı veritabanını yazmayın; vermezseniz testler kendi geçici veritabanını açar.

## Çalıştırma

```bash
./gradlew run
```

Sunucu varsayılan olarak `http://localhost:7070` adresinde açılır, açılışta migrasyonları kendisi uygular. Kontrol:

```bash
curl http://localhost:7070/health
```

### Firebase olmadan denemek (AUTH_MODE=dev)

`.env` içinde `AUTH_MODE=dev` iken token olarak `dev:eposta@ornek.com` gönderilir, Firebase'e gidilmez:

```bash
curl -H "Authorization: Bearer dev:hoca@ornek.com" http://localhost:7070/api/me
```

Bu mod `APP_ENV=production` iken açılmaz.

### Firebase ile (AUTH_MODE=firebase)

Firebase konsolunda: Proje ayarları → Hizmet hesapları → "Yeni özel anahtar oluştur". İnen JSON dosyasını depo dışında bir yere koyun ve `FIREBASE_CREDENTIALS` değişkenine dosya yolunu yazın. Railway'de ise JSON'un içeriğinin tamamını bu değişkene yapıştırın.

## Testler

```bash
./gradlew test
```

Testler gerçek HTTP istekleriyle sunucuyu ve gerçek bir PostgreSQL'i kullanır. `TEST_DATABASE_URL` tanımlı değilse Testcontainers geçici bir PostgreSQL 17 açar ve testler bitince siler; bunun için Docker (ör. Docker Desktop) açık olmalı. İlk çalıştırmada `postgres:17-alpine` imajı indirilir.

## API özeti

Tüm `/api` istekleri `Authorization: Bearer <token>` başlığı ister. Zamanlar ISO-8601'dir; yanıtlar Türkiye saatiyle (`+03:00`) döner.

| Metot | Yol | Açıklama |
| --- | --- | --- |
| GET | `/api/me` | Giriş yapan kullanıcı |
| PATCH | `/api/me` | `{ "displayName": "..." }` |
| GET | `/api/relationships` | Bağlantılarım (hoca veya öğrenci olarak) |
| POST | `/api/relationships` | `{ "email": "...", "counterpartRole": "student" \| "trainer" }` istek gönder |
| POST | `/api/relationships/{id}/respond` | `{ "accept": true }` |
| POST | `/api/relationships/{id}/end` | Bağlantıyı bitir |
| POST | `/api/invites` | Hoca davet kodu/link üretir (7 gün geçerli, tek kullanımlık) |
| POST | `/api/invites/accept` | `{ "code": "ABC123" }` öğrenci kabul eder |
| GET | `/api/sessions?from=...&to=...` | Takvim (en fazla 62 gün) |
| GET | `/api/sessions/{id}` | Tek ders |
| POST | `/api/sessions` | Ders isteği (aşağıya bakın) |
| POST | `/api/sessions/{id}/respond` | `{ "accept": true }`; seri isteğiyse tüm seriye uygulanır |
| POST | `/api/sessions/{id}/cancel` | `{ "scope": "this" \| "following", "reason": "..." }` |
| POST | `/api/sessions/{id}/attendance` | Hoca yoklama: `{ "attended": false }` gelmedi, `true` geldi (ders başladıktan sonra) |
| GET / PUT | `/api/me/policy` | Hocanın iptal ve gelmeme kuralı: `{ "cancelWindowHours": 12, "lateCancelBurns": true, "noShowBurns": true }` |
| GET | `/api/relationships/{id}/credits` | Paketler, kalan hak, paketsiz dersler, kurallar ve hak geçmişi |
| POST | `/api/relationships/{id}/packages` | Hoca paket ekler: `{ "credits": 10, "expiresOn": "2027-03-01", "price": 5000, "note": "..." }` |
| POST | `/api/packages/{id}/adjust` | Elle düzeltme: `{ "amount": 1, "note": "Hediye ders" }` (eksi de olabilir) |
| POST | `/api/packages/{id}/close` | Paketi kapatır; yapılmamış derslere ayrılan haklar geri alınır |
| GET | `/api/exercises` | Egzersiz kütüphanesi (genel + kendi eklediklerim) |
| POST | `/api/exercises` | `{ "name": "...", "measureType": "weight_reps" \| "reps" \| "time" }` |
| GET | `/api/programs` | Programlarım (gün ve egzersiz sayılarıyla) |
| POST | `/api/programs` | Program oluştur: `{ "name", "notes", "days": [{ "name", "exercises": [{ "exerciseId", "sets", "targetReps", "targetWeightKg", "targetSeconds", "notes" }] }] }` |
| GET / PUT / DELETE | `/api/programs/{id}` | Program detayı, güncelleme (günler baştan yazılır), arşivleme |
| GET | `/api/sessions/{id}/workout` | Dersin antrenmanı, girilen setler ve önceki performans |
| PUT | `/api/sessions/{id}/workout` | `{ "programDayId": "..." }`; hoca program gününü derse kopyalar |
| DELETE | `/api/sessions/{id}/workout` | Hoca antrenmanı kaldırır (set girilmişse olmaz) |
| PUT | `/api/sessions/{id}/workout/exercises/{exerciseId}/sets/{setIndex}` | Seti kaydet: `{ "weightKg", "reps", "seconds" }` |
| DELETE | `/api/sessions/{id}/workout/exercises/{exerciseId}/sets/{setIndex}` | Seti sil |

Ders isteği örneği:

```json
{
  "relationshipId": "…",
  "startsAt": "2027-01-04T18:00:00+03:00",
  "durationMinutes": 60,
  "location": { "type": "gym", "text": "Kadıköy şube" },
  "repeatWeekly": true,
  "repeatUntil": "2027-03-29"
}
```

`repeatUntil` boşsa seri süresiz devam eder.

## Railway'e deploy

Canlı ortam geliştirme veritabanından ayrı bir Railway projesindedir.

1. Railway'de yeni proje → GitHub deposu olarak `pt-server` seçin. Kökteki `Dockerfile` ile derlenir; `railway.json` sağlık kontrolünü (`/health`), yeniden başlatmayı ve tek kopyayı ayarlar.
2. Projeye PostgreSQL ekleyin. Servisin değişkenlerinde `DATABASE_URL=${{Postgres.DATABASE_URL}}` (internal adres).
3. Değişkenler: `APP_ENV=production`, `AUTH_MODE=firebase`, `FIREBASE_CREDENTIALS` (JSON içeriği; panelden yapıştırılır), isteğe bağlı `EXPO_ACCESS_TOKEN`. `PORT`'u Railway kendisi verir.
4. Servis için genel bir alan adı oluşturun (Settings → Networking); mobil uygulamanın canlı sürümü bu `https://` adresini kullanır.
5. Veritabanı yedeklemesini açın.
6. Tek kopya çalıştırın: zamanlanmış işler (ders tamamlama, bildirimler) birden fazla kopyada iki kez çalışır.

Migrasyonlar sunucu açılırken uygulanır. Uygulanmış bir migrasyonu asla değiştirmeyin.

## Yapı

```
src/main/kotlin/app/pt/
  Main.kt, Modules.kt, App.kt, Jobs.kt   başlangıç, bağımlılıklar, rotalar, zamanlanmış işler
  config/        ortam değişkenleri, DATABASE_URL çevirisi
  auth/          Firebase ve geliştirme token doğrulama
  users/ relationships/ sessions/   iş mantığı
src/main/resources/db/migration/   Flyway SQL dosyaları (jOOQ sınıfları da bunlardan üretilir)
```

Yeni tablo veya kolon için `V2__aciklama.sql` gibi yeni bir migrasyon dosyası ekleyin; mevcut dosyaları değiştirmeyin.

## Paket ve ders hakkı kuralları

- Paket hoca ile öğrenci arasındaki bağlantıya aittir. Hoca ekler, öğrenci görür.
- Ders onaylanınca paketten 1 hak **ayrılır**, ders yapılınca **kullanılır**. Ders süresi ne olursa olsun 1 ders = 1 hak.
- Birden fazla paket varsa önce son kullanma tarihi en yakın olan kullanılır. Paket, eklendiği günden ve son kullanma tarihine kadar olan dersleri karşılar.
- Hak yetmezse ders "paketsiz" kalır. Yeni paket eklenince ya da bir hak iade edilince sıradaki paketsiz derse otomatik geçer.
- İptal: hocanın iptali ve süresi içindeki öğrenci iptali hakkı iade eder. Öğrencinin geç iptali, hoca öyle ayarladıysa hakkı yakar.
- Gelmedi: hoca yoklamada işaretler; kurala göre hak yanar veya iade edilir. Yanlış işaretleme "geldi" ile düzeltilir.
- Bağlantı bitince gelecekteki derslerin hakları her durumda iade edilir. Kalan haklar eski bağlantının paketinde kalır; hoca isterse paketi kapatır.
