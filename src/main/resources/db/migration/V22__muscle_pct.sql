-- Hocanın elle girdiği kas oranı (%).
ALTER TABLE body_measurements ADD COLUMN muscle_pct NUMERIC(4, 1);

-- [jooq ignore start]
ALTER TABLE body_measurements ADD CONSTRAINT body_measurements_muscle_pct_check CHECK (muscle_pct >= 0 AND muscle_pct <= 80);
-- "En az bir değer" kuralı yeni sütunu da kapsamalı.
ALTER TABLE body_measurements DROP CONSTRAINT body_measurements_check;
ALTER TABLE body_measurements ADD CONSTRAINT body_measurements_check CHECK (num_nonnulls(
    weight_kg, body_fat_pct, muscle_pct, waist_cm, hip_cm, chest_cm, arm_cm, thigh_cm,
    height_cm, neck_cm, calf_cm, biceps_mm, triceps_mm, subscapular_mm, suprailiac_mm) > 0);
-- [jooq ignore stop]
