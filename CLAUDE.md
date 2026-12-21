# pt-server

Personal trainer (PT) uygulamasının backend'i. Mobil uygulama ayrı depoda: `pt-mobile` (genelde bu klasörün yanında).
Kurulum, çalıştırma ve API tablosu için README.md'ye bakın; bu dosya kararları ve kuralları özetler.

Kullanıcı Türkçe yazıyor: cevaplar, API hata mesajları ve commit mesajları Türkçe.

## Ürün kararları (değiştirmeden önce kullanıcıya sorun)

- Roller: kurum (zincir) → salon (şube) → hoca → öğrenci. Hoca birden fazla salonda çalışabilir, bağımsız hoca olabilir,
  öğrencinin birden fazla hocası olabilir. Rol kullanıcıya değil ilişkiye bağlı: aynı kişi bir ilişkide hoca, başkasında öğrenci olabilir.
- Hoca özelliği (`users.is_trainer`): kayıtta "Hoca mısın?" diye sorulur, Profil'den değişir. Yetki DEĞİL, sadece mobilde hoca
  ekranlarının görünürlüğü; yetki her zaman ilişkiden (`relationships.trainer_id`) kontrol edilir.
- Kurum (onaylandı, henüz yazılmadı): e-posta alan adıyla otomatik üyelik yok. Kurumu ve ilk yöneticisini platform sahibi oluşturur;
  yönetici ayrı bir web panelinden hocaları davet linkiyle ekler, paket ve kuralları yönetir. Üyelik rolleri yönetici ve hoca (ikisi birden olabilir).
- E-postayla bağlantı isteği: `users.accepts_email_requests` ayarı, varsayılan kapalı. `POST /api/relationships` her durumda aynı
  202 yanıtını döner (hesap yok, ayar kapalı, bağlantı zaten var, iletildi); günde 10 deneme (`relationship_request_attempts`, hedef ne olursa olsun sayılır).
  Gönderenin bekleyen/reddedilen istekleri kendi listesinde görünmez. Hesabın varlığını sızdıran bir yanıt eklemeyin. Ana yol davet linki/kodu.
- Salon ve franchise tasarımı (2026-12-16'da konuşuldu; tablo değişikliği ilk salon müşterisi netleşince yapılacak):
  - Öğrenci (müşteri), paket ve fiyat kuruma ait; ders, çalışma saati ve kapasite salona ait. İptal ve gelmeme kuralı kurumda, istenirse salon bazında farklı. Program ve ölçüm hoca ve öğrencide kalır.
  - Roller: kurum yöneticisi (tüm salonlar) ve salon yöneticisi (sadece kendi şubesi). Küçük salon sahibi için arka planda tek kurum ve tek salon açılır, kurum görünmez.
  - Salon ilişkisinde öğrenci bağlama, paket ve kurallar salonda; ders planlama, yoklama, program ve ölçüm hocada. Özel ilişki bugünkü gibi. Kurum bilgisi hocaya değil hoca-öğrenci ilişkisine yazılır (aynı hocanın özel öğrencisi de olabilir).
  - Paket tanımında iki ayar: nerede geçerli (tek salon / seçili salonlar / tüm kurum) ve kiminle (belirli hoca / kurumdaki her hoca). Her pakette satan salon yazılır (franchise'da gelir kimin). Hoca değiştirilebilen paket ilişkiye değil öğrenciye ait olur.
  - Kural: paket ve ders koduna dokunurken "paket her zaman tek bir hocaya aittir" varsayımını yeni yerlere yayma.
- Gelir modeli: karar dokümanında. Öğrenci ücretsiz; hoca aktif öğrenci sayısına göre kademeli abonelik; kurum hoca başına.
- Bağlantı tek yönlü: sadece hoca öğrenci ekler. Hoca davet kodu/linki üretir (6 karakter, 7 gün, tek kullanım) ya da e-postayla istek atar; öğrenci kodu girer veya isteği kabul eder. Öğrencinin hocaya istek atması (`counterpartRole: "trainer"`) 400 `trainer_request_not_allowed` döner.
- Kişisel bilgiler (V7): `users.birth_date`, `gender` (female/male/other), `phone`; hepsi isteğe bağlı, `PATCH /api/me` ile (boş metin temizler). Karşı taraf `GET /api/relationships/{id}/profile` ile sadece bağlantı aktifken görür (değilse 409).
- `GET /api/relationships/{id}/metrics`: ders metrikleri (bu ay/toplam yapılan, gelmeme, geç iptal, gelme oranı, son 8 haftanın haftalık ortalaması).
- `GET /api/me/summary?from&to`: hoca özeti. Satılan paket, tutar (fiyatı girilenler), yapılan ders ve kullanılan hak döneme göre; aktif öğrenci, kalan toplam hak ve en fazla 1 hakkı kalanlar bugünün durumu.
- Vücut ölçümleri (V8, `body_measurements`, `measurements/MeasurementService`): kilo, yağ oranı, bel, kalça, göğüs, kol, bacak; en az biri zorunlu, tarih gelecekte olamaz. Ölçüm bağlantının öğrencisine aittir (`user_id`). Ölçümü şimdilik sadece aktif bağlantıdaki hoca girer (öğrenciye 403); öğrenciye açmak için `MeasurementPolicy.STUDENT_CAN_ADD` (mobil `canAddMeasurement` alanını okur). Öğrenci kendi ölçümlerini her zaman görür; hoca sadece bağlantı aktifken (değilse 409). Silmeyi sadece giren kişi ya da öğrencinin kendisi yapar. Kullanıcı silinince ölçümleri de silinir (CASCADE). `GET/POST /api/relationships/{id}/measurements`, `DELETE /api/measurements/{id}`.
- Antrenman gelişimi (`programs/ProgressService`, `GET /api/relationships/{id}/progress?window=N`, varsayılan 4, en fazla 20): yapılmış (completed) ve setleri girilmiş derslerden. Hacim = ağırlık × tekrar (sadece weight_reps). Son N antrenmanın hacmi önceki N ile karşılaştırılır (önceki N dolmazsa null). Egzersiz başına pencerede yapıldığı ilk ve son antrenmandaki en iyi set (weight_reps: en ağır kg, reps: en çok tekrar, time: en uzun sn) ve Epley tahmini 1RM. Bağlantı bitince hoca göremez (403), öğrenci görür.
- KVKK: ölçümler sağlık verisi sayılabilir; kullanıcı KVKK incelemesini sonraya bıraktı (açık rıza metni, saklama süresi, hesap silme akışı). Mağazaya çıkmadan önce ele alınmalı.
- `GET /api/relationships/{id}/history`: bağlantının geçmiş dersleri (yapılan ve gelinmeyen), en yeni 50.
- Bağlantı listesinde karşı tarafın e-postası (`UserRef.email`) sadece bağlantı aktifken veya bekliyorken gösterilir; bitince null.
  İlişki durumları: pending → active → ended (veya rejected). Bitince geçmiş dersler eski hoca adıyla iki tarafta da kalır.
- Dersler: 30 dk ızgara, süre 30'un katı (30–240, varsayılan 60). 1 ders = 1 hak (süreden bağımsız). Saatler UTC saklanır, Europe/Istanbul gösterilir.
  Tek seferlik veya haftalık seri. Seri + istisna modeli: "sadece bu" / "bu ve sonrası" iptali. Seriler 12 hafta ileriye üretilir (Jobs, 10 dakikada bir; biten dersleri de bu iş "yapıldı" yapar).
  Hoca ve öğrenci aynı saatte iki derse giremez (DB'de EXCLUDE kısıtı + servis kontrolü).
- Saat değiştirme (V15, `POST /api/sessions/{id}/reschedule { startsAt }`; süre değişmez): onaylanmamış istek doğrudan taşınır, onay taşıyanın karşı tarafına geçer (seri isteği bütün olarak taşınır). Onaylı derste yeni saat önerilir (`proposed_starts_at/by`), karşı taraf `.../reschedule/respond { accept, startsAt }` ile yanıtlar, gönderen `DELETE .../reschedule` ile geri çeker (karşı tarafa bildirim gider); onaya kadar eski saat geçerli, eski ya da yeni saat geçince teklif düşer. Ayrılan hak aynen kalır. İptal süresi saat değişikliğini kısıtlamaz: ders başlayana kadar istenebilir, karar onaylayanda. Seride sadece o ders değişir.
- Paket/hak: paket hoca↔öğrenci ilişkisine ait. Onayda hak ayrılır (reserved), ders yapılınca kullanılır (consumed).
  İptal/gelmemede hocanın kuralına göre iade veya yanar (burned). Paket yalnızca tanımlandığı andan sonra başlayan dersleri karşılar
  (öncesinde paketsiz yapılmış derse düşülmez; hoca isterse manuel hak eksiltir). Birden fazla pakette hak eski paketten düşer. Hak devri yok, kapatma var. Fiyat sadece kayıt. Paketin tüm hareketleri `GET /api/packages/{id}/history` (iki taraf da görür). Ödeme alındı bilgisi (V16 `packages.paid_at`; paket eklerken `paid`, sonra `PUT /api/packages/{id}/payment { paid }`, sadece hoca, kapalı pakette de) hak hesabını etkilemez. Kalan hak paketin ders sayısını geçemez: elle ekleme (+) sadece daha önce düşülen dersleri geri verir (409 `exceeds_package`); fazladan ders için yeni paket.
- Ölçümler: kilo, yağ oranı, boy, çevreler ve NASM 4 bölge deri kıvrımı (V17). Yağ oranı girilmezse Durnin-Womersley + Siri ile sunucuda hesaplanır (cinsiyet ve doğum tarihi gerekir). Yağ oranının kaynağı `body_fat_source` ('device' elle girilen, 'skinfold' hesaplanan; V31) ölçümle birlikte döner. BMI, bel/boy, bel/kalça ve çevreyle (ABD Donanması) yağ tahmini mobilde hesaplanır, saklanmaz. `relationships.measurement_eval_shared` (V32, varsayılan kapalı, `PUT /api/relationships/{id}/measurement-evaluation { shared }`, sadece hoca): açıksa öğrenci bu hesaplanan değerleri ve renkli aralıkları da görür.
- PAR-Q+ 2020 (`health/ParqService`, `GET/POST /api/relationships/{id}/parq`): yalnızca öğrenci doldurur, hoca aktif bağlantıda görür, 12 ay geçerli, sağlık verisi rızası gerekir (rıza geri alınınca ve hesap silinince silinir). Sorular mobilde (`lib/parq.ts`), sunucuda sadece anahtarlar. `RelationshipView.studentHealthConsent`: aktif bağlantıda hocaya öğrencinin açık rızası (diğer durumlarda null); mobil, rıza yoksa formu baştan göstermez.
- Egzersiz etiketleri (V18, `tags`, `exercise_tags`; `ProgramService`): hazır etiketler (hareket/bölge/zincir) 100 hazır egzersize takılı gelir ve kaldırılamaz. Hoca kendi etiketini ekler/siler (`GET/POST /api/tags`, `DELETE /api/tags/{id}`) ve herhangi bir egzersize takar (`PUT /api/exercises/{id}/tags { tagIds }`); kendi etiketleri ve taktıkları sadece ona görünür. `exercises.muscle_group` eski istemciler için duruyor, yeni uygulama kullanmıyor.
- Program: hoca şablon yazar (günler, egzersizler, hedef set/tekrar/kg/süre). Program günü derse KOPYALANIR (şablon sonradan değişse ders değişmez). Program düzenlenirken günlerin kimliği korunur (`PUT /api/programs/{id}`, günde isteğe bağlı `id`; hiçbir gün `id` göndermezse eski istemci gibi sıraya göre eşleşir): antrenmanın `program_day_id` bağlantısı ve "sıradaki antrenman" sürer. Gün silinirse bağlantı boşalır ama derse kopyalanmış antrenman (ad, egzersiz, setler) aynen kalır.
- Çalışma saatleri (`trainer_availability`, `sessions/AvailabilityService`; `GET/PUT /api/me/availability`, `GET /api/relationships/{id}/availability`): saat girilmemişse her saat açık; girilmişse öğrencinin ders isteği bir aralığa tamamen sığmalı (400 `outside_working_hours`). Hoca kendisi her saate ders koyabilir. Mobilde gün başına tek aralık. Öğrencinin seri isteğinde ve bekleyen seriyi taşımasında her hafta ayrı kontrol edilir (haftaya özel düzen yüzünden); hata mesajı sığmayan dersin tarihiyle başlar.
- Çalışma saatleri günün tamamını kapsayabilir (00:00-24:00): bitiş `24:00` olabilir (`LocalTime` taşıyamadığı için `23:59` olarak saklanır, yanıtta `24:00` döner); başlangıç `24:00` olamaz; gece yarısını aşan ders hiçbir aralığa sığmaz.
- Haftaya özel çalışma düzeni (V19): `availability_weeks` kaydı olan haftada (pazartesi) kalıcı düzen yerine o haftanın aralıkları geçerli; `PUT /api/me/availability { slots, week?, restricted? }`, `GET ...?week=`, `DELETE /api/me/availability/weeks/{week}`. `users.availability_restricted` açıkken aralık yoksa her saat kapalı.
- Program geçmişi (V20 `program_assignments`, `programs/ProgramHistory`): atama değişince, kaldırılınca, program silinince ya da bağlantı bitince kayıt kapanır ve programın o günkü hali (JSON) saklanır. `GET /api/relationships/{id}/programs[/{assignmentId}]`; öğrenci içeriği sadece paylaşım açıkken, hiçbirini bağlantı bitince görmez.
- Sağlık formu (V21): formlar değiştirilmez, her gönderim yeni kayıt; aktif hocalara bildirim (`data.parqRelationshipId`). Hoca `POST /api/relationships/{id}/parq/review { responseId }` diyene kadar `parqReviewNeeded` true.
- Antrenman gelişimi: `GET /api/relationships/{id}/progress/history?weeks=` (1..104 ya da `all`: ilk antrenmandan bugüne) egzersiz başına antrenman antrenman tüm ölçüleri döner (yeni yöntem = `ExerciseSessionPoint`'e alan) ve etiketlerini (grup görünümü; hocanın kendi etiketleri sadece hocaya); eski `/progress?window=` özet satırı ve eski uygulama sürümü için duruyor.
- `exercises.takes_weight` (V23): tekrar/süre ölçülü harekete isteğe bağlı ek ağırlık girilebilir; kardiyo ve Bodyweight Squat hariç hazırların hepsi ve hocanın kendi egzersizleri açık. Sunucu set kaydında ağırlığı her türde kabul eder.
- Set yetkisi (V25): `relationships.set_permission` `allow` (varsayılan) / `notify` (öğrencinin ilk değişikliği hocaya bildirilir, `POST /api/sessions/{id}/workout/review` ile "Gördüm") / `deny`. Öğrenci yetkisi ne olursa olsun ders gününden sonraki günün sonuna kadar değiştirebilir; hoca her zaman.
- Geri dönen öğrenci: aynı hoca-öğrenci çiftinin biten (`ended`) bağlantısı varsa davet kodu veya e-posta isteğinin kabulü yeni kayıt açmaz, eskisini yeniden aktif eder (kalan haklar, dersler, ölçümler, atanmış program geri gelir; e-posta isteğinin bekleyen kaydı silinir).
- Hesap silme (`DELETE /api/me`, `users/AccountService`, V10 `users.deleted_at`): kayıt silinmez, anonimleştirilir. Ad soyad "(hesap silindi)" ekiyle kalır (hocanın geçmiş dersleri/paketleri/geliri bozulmasın); e-posta, telefon, doğum tarihi, cinsiyet, ölçümler, çalışma saatleri ve kullanılmamış davetler silinir; aktif bağlantılar biter, bekleyenler silinir; `firebase_uid` değiştirilir, Firebase hesabı silinir. Aynı e-postayla giren kişi yeni, boş hesapla başlar. KVKK açısından hukukçuya teyit ettirilecek.
- E-posta doğrulaması (V14 `users.email_verified`): her istekte Firebase token'ındaki `email_verified` ile güncellenir (dev modunda hep true). E-postayla davet sadece doğrulanmış adrese oluşur; yanıt yine aynıdır. Davet kodu oluşturmak ve e-postayla davet göndermek için gönderenin e-postası doğrulanmış ve adı en az iki kelime olmalı (`requireCanInvite`, 403 `email_not_verified` / `name_incomplete`). Diğer işlemler (programlar, dersler, paketler) doğrulamasız da açık: hepsi zaten kurulmuş bir bağlantının içinde. Mobilde kayıtta doğrulama e-postası gider, doğrulanana kadar Takvim ve Profil'de uyarı (engellemez).
- Firebase'e geçiş: geliştirmede (`AUTH_MODE=firebase`, `APP_ENV` production değilken) aynı e-postalı `dev-` hesabı ilk Firebase girişinde yeni Firebase kimliğine bağlanır, deneme verisi korunur (`UserService.linkDevAccounts`). Canlıda kapalı.
- Gizlilik onayı (V11): `POST /api/me/privacy-consent { version }` metin sürümünü ve tarihini kaydeder (mobil `PRIVACY_VERSION` ile karşılaştırır). Ölçümler için açık rıza `PATCH /api/me { healthDataConsent }`; rıza yoksa ölçüm kaydedilemez (409 `health_consent_required`), geri alınınca ölçümler silinir. Metin taslak, hukukçu onayı bekliyor.
- Geri bildirim (V11 `feedback`): `POST /api/feedback { message, appVersion, platform }`, kişi başına günde 20; şimdilik veritabanından okunur. Hesap silinince `user_id` boşaltılır.
- Push bildirimleri (V12, `notifications/`): cihaz adresi `PUT/DELETE /api/me/push-token { token, platform }` (Expo token; aynı cihaz başka hesaba geçince adres de geçer). Olaylar bildirimi işlem içinde `notification_outbox`'a yazar (`NotificationService.enqueue`): yeni ders isteği (karşı tarafa), kabul/ret (isteyene), iptal (karşı tarafa, nedeniyle), kabulden sonra kalan hak hocanın eşiğine düşünce ya da bitince (öğrenci ve hoca), ders hatırlatması (iki tarafa, `sessions.reminder_sent_at` ile bir kez). Hocanın ayarı (V13, `trainer_settings`, `GET/PUT /api/me/notification-settings`): hatırlatma `evening` (önceki akşam, varsayılan 22:00) / `hours` (N saat önce) / `off`; paket eşiği varsayılan 1 (0 = bitince). `Jobs` 30 sn'de bir hatırlatmaları yazar ve kuyruğu Expo'ya gönderir (`ExpoPushSender`, isteğe bağlı `EXPO_ACCESS_TOKEN`); `DeviceNotRegistered` adresi silinir, ulaşılamazsa 5 kez denenir. Testlerde `FakePushSender`.
- Hoca aktif bağlantıdaki öğrenciye bir program atayabilir (`relationships.assigned_program_id`, bağlantı başına en fazla bir; arşivlenen program atanmış görünmez). Derse antrenman eklerken önce atanmış program gösterilir, istenirse başka program seçilir.
- Program paylaşımı (`relationships.program_shared`, V9, varsayılan kapalı, sadece hoca değiştirir: `PUT /api/relationships/{id}/program-sharing`). Kapalıyken öğrenci atanmış programın sadece adını ve gün adlarını görür (`assignedProgram.dayNames`); açıkken `GET /api/relationships/{id}/program` ile tamamını, salt okunur. Çalışma bitince öğrenci izin açık olsa bile programı da adını da görmez (program çalınmasın diye). Derse eklenen antrenman öğrenciye her zaman görünür; izin sadece programın tamamı için.
- Pasif öğrenci = bağlantısı biten (`ended`). Yeniden başlamak için yeni davet; yeni bağlantı yeni bir kayıttır, eski paketlerin kalan hakları ona taşınmaz.
  Setleri hoca ve öğrenci tek tek girer. Set girilmiş antrenman değiştirilemez/kaldırılamaz.
  Hoca dersin kopyasını derse özel düzenleyebilir, set girilmiş olsa bile (`canEditExercises`; iptal/red edilmiş derste değil): egzersiz ekle (`POST /api/sessions/{id}/workout/exercises`), hedef/not değiştir (`PUT .../exercises/{exerciseId}`), çıkar (`DELETE`, seti girilmişse 409 `has_logged_sets`), sırala (`POST .../move`, `up`/`down`). Programın kendisi değişmez.
  Sıradaki antrenman önerisi (`WorkoutEnvelope.suggestion`, `GET /api/sessions/{id}/workout`, sadece hocaya ve antrenmanı olmayan derste): öğrenciye atanmış programın günleri eklenme sırasıyla döner (Push → Pull → Legs → Push); öğrencinin bu dersten ÖNCEKİ son antrenmanının gününden sonraki gün, hiç yoksa ilk gün. Sıraya yalnızca yapılanlar (tamamlanmış ve öğrencinin geldiği dersler; set girilmesi gerekmez) ve planlanmış (onaylı) derslere eklenenler girer; iptal edilen ve öğrencinin gelmediği (`no_show`) ders ilerletmez. Sayaç saklanmaz, `session_workouts.program_day_id` geçmişinden hesaplanır. Program atanmamışsa ya da arşivliyse öneri yok.
  Set girişi ders başlamadan en fazla 15 dakika önce açılır (`logLock: "not_started"`, 409 `not_started`), hoca için de; bu yüzden gelecekteki dersin antrenmanında hiç set yoktur. Otomatik antrenman: hoca düzeyinde ayar `PATCH /api/me` `{autoWorkout}` (`users.auto_workout`, varsayılan kapalı; öğrenci bazlı değil); `Jobs.runOnce` (10 dk) `WorkoutService.attachUpcoming()` ile, ayarı açık ve program atanmış ilişkilerde 24 saat içinde başlayacak, onaylı, antrenmanı olmayan derslere sıradaki günü ekler (`session_workouts.auto_assigned`, `WorkoutView.autoAssigned`); iptal edilen ders eklenmediği için sırayı ilerletmez, sıra değişirse (araya ders eklendi, önceki ders gelinmedi) otomatik eklenmiş, seti olmayan ve hocanın değiştirmediği antrenmanlar bir sonraki turda yeni sıraya göre yenilenir; hoca antrenmanı kaldırırsa (`DELETE .../workout`) `session_participants.workout_auto_skipped` ile o derse tekrar eklenmez. Programdan toplu güncelleme: `GET /api/programs/{id}/upcoming` (bu programdan eklenmiş, başlamamış derslerdeki antrenman ve öğrenci sayısı), `POST /api/programs/{id}/refresh-upcoming` (hepsinin adı ve egzersizleri programın güncel gününden yenilenir, derse özel değişiklikler dahil; başlamış, programsız ve silinmiş günden gelenlere dokunulmaz); sadece program sahibi hoca.
  Programsız antrenman: `PUT /api/sessions/{id}/workout` gövdesi `{ "empty": true, "name"? }` boş antrenman açar (varsayılan ad "Serbest antrenman").
- Grup dersi (V26, `POST /api/sessions { relationshipIds }`, en fazla 12): sadece hoca oluşturur, tekrarlanmaz; ders `scheduled` (hocanın saati hemen dolu), katılımcılar `invited` ve her biri `respond` ile ayrı yanıtlar; hak sadece kabul edenin paketinden. Ret cezasız. Yanıtsız kalan katılmamış sayılır (hoca "Geldi" işaretlerse hak düşer). Kabul eden sonradan ayrılırsa iptal kuralı ona uygulanır, ders sürer; kimse kalmazsa iptal olur. Hoca sonradan öğrenci ekleyebilir / yeniden davet edebilir (`POST /api/sessions/{id}/participants`, bitişe kadar) ve başlamadan çıkarabilir (`DELETE .../{studentId}`, hak cezasız döner). Saati sadece hoca değiştirir, hemen geçerli; davetler `invited`'a döner, ayrılan haklar iade edilir. Yoklama `studentId` ile tek tek. Bağlantı biterse sadece o öğrenci dersten çıkar. Öğrenci diğer katılımcıları görmez. `SessionView.isGroup/participants`. Antrenman ders + öğrenciye aittir (`session_workouts.student_id`); hoca antrenman uçlarında `?studentId=` ile seçer, `allStudents` ile herkese verir. Hareket ekleme, çıkarma, sıralama ve hedef değiştirme `?allStudents=true` ile herkese uygulanır (aynı hareket eşlenir; seti girilmişse o öğrencide çıkarılmaz).
- Kapatılabilir hatırlatmalar (V30, `NOTICE_DAYS` = 30 gün): `CreditSummary.uncoveredPastLessons` (sadece hocaya, kullanılabilir hak varken; paketsiz yapılmış, kapatılmamış dersler); `POST /api/relationships/{id}/uncovered/{sessionId}/charge` bu paketten 1 hak düşer (eski paketten, ders tarihi kuralı aranmaz, defter notu "Paketten önce yapılan ders"), `.../dismiss` kapatır (`session_participants.credit_notice_dismissed_at`). `GET /api/sessions/unanswered` hocanın yanıtlamadığı, saati geçmiş birebir istekleri verir, `POST /api/sessions/{id}/dismiss-unanswered` listeden kaldırır (`sessions.unanswered_dismissed_at`; ders takvimde "Süresi doldu" kalır, "Ders yapıldı" yine işaretlenebilir).
- Sürüm kapısı (`web/AppVersionGate.kt`, ortam değişkeni `MIN_APP_VERSION`, boşsa kapalı): uygulama `X-App-Version` başlığı gönderir; en düşük sürümden eskiyse `/api/*` 426 `upgrade_required` döner. Başlıksız istemci geçer. Mağazadaki eski sürümleri bırakmak için değişkeni yükseltin.
- Dolu saatler (V29 `relationships.calendar_shared`, varsayılan kapalı): `GET /api/relationships/{id}/busy?from&to[&ignore=dersId]` hocanın dolu aralıklarını (REQUESTED + SCHEDULED, ders ayrıntısı yok) verir; hoca her zaman, öğrenci sadece hoca `PUT /api/relationships/{id}/calendar-sharing { shared }` ile açtıysa (aksi 403). Ders oluşturma ve taşımada çakışma kontrolü (`trainer_busy`) ayrıca sunucuda sürer.
- Onaylı ders paketin son kullanma tarihinden sonraya taşınırsa ayrılan hak iade edilip yeni tarihe göre yeniden ayrılır.
- Yanıtlanmadan biten birebir isteği hoca `attendance` ile "yapıldı" işleyebilir (hak düşer, öğrenciye bildirim; "gelmedi" yok).
- Bitiş saati geçen ders isteği ya da grup daveti yanıtlanamaz (409 `expired`, `canRespond` false); seride yalnızca gelecek tekrarlar kabul edilir.
- Herkese açık sayfalar (`web/PublicPages.kt`, oturum gerekmez): `/privacy` (metin `src/main/resources/privacy.json`, pt-mobile `src/lib/privacy.ts`'ten dışa aktarılır; metin değişince yeniden alınmalı), `/delete-account`, `/invite/{kod}` (uygulamayı `fitle://invite/KOD` ile açar). Köşeli parantezli yerler `CONTROLLER_NAME`, `CONTROLLER_ADDRESS`, `CONTACT_EMAIL`, `HOSTING_PROVIDER` ortam değişkenleriyle dolar; mağaza düğmeleri `PLAY_STORE_URL`, `APP_STORE_URL` ile.
- Hak şartı: hoca herhangi bir öğrencisine paket girmişse (`trainerUsesPackages`), ders tarihi için boşta hakkı olmayan öğrenci ders isteyemez (409 `no_credit`; onay bekleyen istekler de sayılır, 409 `pending_requests`). Hocanın eklediği dersi ya da grup davetini kabul edebilir (hocaya uygulamada uyarı); hoca kısıtlanmaz; hoca hiç paket girmemişse kısıt yok.
- Sonraki aşama (yazılmadı): öğrencinin kendisinin katıldığı kontenjanlı açık ders ve duyurusu, haftalık grup dersi, salonun açtığı ders, ayrı grup paketi.
- Deneme dersi: veri modeli destekler (relationship_id null olabilir), arayüzde yok.
- Sadece Türkçe, sadece Türkiye.

## Teknoloji

Kotlin 2.4, JDK 21, Javalin 7, jOOQ 3.21 (DDLDatabase ile Flyway SQL'den kod üretimi), Flyway 13, HikariCP, Koin, Firebase Admin, PostgreSQL 17 (Railway).

- `App.kt`: rotalar (Javalin 7: rotalar `cfg.routes` içinde), kimlik doğrulama `before("/api/*")`, hata eşleme.
- `Modules.kt`: Koin bağlantıları. Servis yapıcısı değişirse buradaki `get()` sayısını ve `src/test/.../TestApp.kt`'yi güncelleyin.
- Servisler: `users`, `relationships` (ilişki + davet), `sessions`, `programs` (program + antrenman/set), `credits` (paket, hak, iptal kuralı).
- `CreditService` diğer servislerin işlemlerinin (transaction) içinden çağrılır: `allocate`, `onCompleted`, `onCancelled`, `onNoShow`.
- Hata: `ApiException` yardımcıları (`badRequest`, `conflict`, `forbidden`, `notFound`); gövde `{error:{code,message}}`, mesaj Türkçe ve kullanıcıya gösterilebilir.
- Başkasının kaydına erişim 404 döner (varlığını sızdırmamak için), rol yetkisizliği 403.
- Kimlik: `AUTH_MODE=dev` (token `dev:eposta`) veya `firebase`. `APP_ENV=production` iken dev modu reddedilir.

## Kurallar

- **Uygulanmış bir migrasyon dosyasını asla değiştirmeyin.** Flyway checksum hatası verir. Değişiklik için yeni `V<n>__aciklama.sql` ekleyin.
  `repair` önermeyin. Checksum hatası tüm dosyalarda birden çıkıyorsa yanlış veritabanına bağlanılmış olabilir (bir kez başka projenin DB'sine bağlanıldı).
- Eklenti, EXCLUDE kısıtı, seed INSERT gibi jOOQ'un DDL ayrıştırıcısının anlamadığı SQL'i `-- [jooq ignore start]` / `-- [jooq ignore stop]` arasına alın.
- Migrasyon değişince `./gradlew jooqCodegen` (derleme zaten tetikler).
- Her yeni davranışa `src/test` altında API testi ekleyin (gerçek PostgreSQL ile, HTTP üzerinden). Testlerde zaman `MutableClock` ile ilerletilir.

## Komutlar

```bash
./gradlew run          # .env okunur (DATABASE_URL, AUTH_MODE, FIREBASE_CREDENTIALS ...)
./gradlew test         # Docker açık olmalı: Testcontainers geçici PostgreSQL 17 açar. TEST_DATABASE_URL verilirse o kullanılır ve HER çalıştırmada silinir, asla dev/canlı DB vermeyin
./gradlew installDist  # build/install/pt-server/bin/pt-server
```

Gizli bilgiler `.env`'de (git'e girmez) veya Railway değişkenlerinde. Değerleri sohbete veya commit'e yazmayın.

## Durum (2026-12-18)

Bitti: kimlik, hoca özelliği (V4), e-postayla isteğin isteğe bağlı olması (V5), öğrenciye program atama (V6), kişisel bilgiler ve antrenman geçmişi (V7), öğrenci metrikleri ve hoca özeti, bağlantı/davet, ders isteği/onay/iptal, haftalık seri, program ve set girişi, paket/hak, iptal ve gelmeme kuralı, yoklama. Program paylaşma izni (V9), derse özel egzersiz düzenleme ve programsız antrenman da bitti. Çalışma saatleri, geri dönen öğrenci, hesap silme (V10), gizlilik onayı ve geri bildirim (V11), push bildirimlerinin sunucu tarafı (V12) da bitti. 2026-12-16: 62 test Testcontainers ile yerelde geçiyor. E-posta doğrulaması ve davet şartları (V14) da bitti.
Yerelde derlemek için JDK 21 gerekir (`JAVA_HOME=~/.sdkman/candidates/java/21.0.5-tem`); varsayılan Java 11 ile Gradle çalışmaz.
Yerelde dev modunda `pt_db` kullanılır. Canlı Firebase modunda çalışır.

## Canlı ortam (Railway, proje `modest-transformation`)

Postgres servisi başka projelerle ortaktır; başka veritabanlarına dokunmayın.

- `pt-server`: GitHub `cn-k/pt-server` `main`'e push ile kendiliğinden deploy olur (`railway.json`, `/health`).
  Adres `https://pt-server-production-a01f05b0.up.railway.app`. `APP_ENV=production`, `AUTH_MODE=firebase`, `DATABASE_URL` → `pt_prod`.
- Veritabanı `pt_prod`, kendi kullanıcısıyla (`pt_db`'ye erişemez). Şifresi sadece Railway değişkenlerinde.
- `backup`: her gün 02:00 UTC'de `pt_prod`'un şifreli yedeğini Google Drive'a yükler, 30 gün saklar.
- `restore`: elle çalıştırılır (`RESTORE_CONFIRM=yes`), yedeği **yeni** bir veritabanına yükler. 2026-12-18'de prova edildi.
  İkisi de ayrı depoda: `cn-k/backup` (yerelde `~/Desktop/projects/backup`). Acil durum adımları o deponun README'sinde.

Sırada / açık:
- `ExpoPushSender` Expo'nun hata biletlerini yok sayıyor: reddedilen bildirim "gönderildi" sayılıyor.
- Mağazadan önce ayrı canlı Firebase projesi.
- Google + Apple ile giriş (development build gerekir; iOS'ta Google varsa Apple da zorunlu).
- Yedek gelmediğinde uyarı (`backup` servisinde `HEALTHCHECK_URL`).
- Kullanılmayan tablolar: `organizations`, `gyms`, `gym_members` (kurum/salon mantığı henüz yazılmadı).
