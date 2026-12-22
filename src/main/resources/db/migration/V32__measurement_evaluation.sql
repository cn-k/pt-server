-- Hoca, ölçüm ekranındaki renkli değerlendirmeyi (BMI, bel/boy oranı vb. aralık göstergeleri) öğrencinin de görmesine izin verebilir.
-- Varsayılan kapalı: öğrenci ham değerleri ve değişimi görür, yorumlu aralıkları görmez.
ALTER TABLE relationships ADD COLUMN measurement_eval_shared BOOLEAN NOT NULL DEFAULT false;
