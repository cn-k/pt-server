-- Otomatik antrenman ayarı öğrenci bazlı değil, hoca bazlı: açıksa atanmış programı olan tüm öğrencilerin derslerine uygulanır.
ALTER TABLE users ADD COLUMN auto_workout BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE relationships DROP COLUMN auto_workout;

-- Hoca otomatik eklenen antrenmanı kaldırdığında o derste (öğrenci için) tekrar eklenmez.
ALTER TABLE session_participants ADD COLUMN workout_auto_skipped BOOLEAN NOT NULL DEFAULT false;
