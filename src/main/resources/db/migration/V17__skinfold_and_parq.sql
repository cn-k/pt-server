-- Boy, boyun ve baldır çevresi, 4 bölge deri kıvrımı (NASM / Durnin-Womersley).
ALTER TABLE body_measurements ADD COLUMN height_cm NUMERIC(5, 1) CHECK (height_cm > 0 AND height_cm < 280);
ALTER TABLE body_measurements ADD COLUMN neck_cm NUMERIC(5, 1) CHECK (neck_cm > 0 AND neck_cm < 100);
ALTER TABLE body_measurements ADD COLUMN calf_cm NUMERIC(5, 1) CHECK (calf_cm > 0 AND calf_cm < 150);
ALTER TABLE body_measurements ADD COLUMN biceps_mm NUMERIC(5, 1) CHECK (biceps_mm > 0 AND biceps_mm < 100);
ALTER TABLE body_measurements ADD COLUMN triceps_mm NUMERIC(5, 1) CHECK (triceps_mm > 0 AND triceps_mm < 100);
ALTER TABLE body_measurements ADD COLUMN subscapular_mm NUMERIC(5, 1) CHECK (subscapular_mm > 0 AND subscapular_mm < 100);
ALTER TABLE body_measurements ADD COLUMN suprailiac_mm NUMERIC(5, 1) CHECK (suprailiac_mm > 0 AND suprailiac_mm < 100);

-- [jooq ignore start]
-- "En az bir değer" kuralı yeni sütunları da kapsamalı.
ALTER TABLE body_measurements DROP CONSTRAINT body_measurements_check;
ALTER TABLE body_measurements ADD CONSTRAINT body_measurements_check CHECK (num_nonnulls(
    weight_kg, body_fat_pct, waist_cm, hip_cm, chest_cm, arm_cm, thigh_cm,
    height_cm, neck_cm, calf_cm, biceps_mm, triceps_mm, subscapular_mm, suprailiac_mm) > 0);
-- [jooq ignore stop]

-- PAR-Q+ 2020 yanıtları: öğrenci doldurur, eski kayıtlar saklanır. answers/details JSON metnidir.
CREATE TABLE parq_responses (
    id          UUID PRIMARY KEY,
    user_id     UUID NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    answers     TEXT NOT NULL,
    details     TEXT NOT NULL,
    cleared     BOOLEAN NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX parq_responses_user_idx ON parq_responses (user_id, created_at DESC);
