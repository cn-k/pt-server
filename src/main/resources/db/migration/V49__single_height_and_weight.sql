-- Boy tek yerde (profil), kilo tek geçmişte (body_measurements) tutulur.
-- users.height_cm sağlık verisidir: rıza geri alınınca ve hesap silinince temizlenir.
-- body_measurements.height_cm kalır: eski kayıtlar ve 18 yaş altında o günkü boy.
ALTER TABLE users ADD COLUMN height_cm NUMERIC(5, 1) CHECK (height_cm >= 50 AND height_cm <= 250);

-- [jooq ignore start]
-- En son girilen boy profile taşınır.
UPDATE users u SET height_cm = h.height_cm
FROM (
    SELECT DISTINCT ON (user_id) user_id, height_cm
    FROM (
        SELECT user_id, height_cm, measured_on AS day, created_at AS at FROM body_measurements WHERE height_cm IS NOT NULL
        UNION ALL
        SELECT user_id, height_cm, (updated_at AT TIME ZONE 'Europe/Istanbul')::date, updated_at FROM nutrition_profiles
    ) entered
    WHERE height_cm BETWEEN 50 AND 250
    ORDER BY user_id, day DESC, at DESC
) h
WHERE u.id = h.user_id AND u.health_consent_at IS NOT NULL;

-- Öğrencinin beslenmede girdiği kilolar ölçüm geçmişine taşınır; recorded_by = kendisi.
INSERT INTO body_measurements (id, user_id, recorded_by, measured_on, weight_kg, created_at)
SELECT id, user_id, user_id, measured_on, weight_kg, created_at FROM nutrition_weights;
-- [jooq ignore stop]

DROP TABLE nutrition_weights;
ALTER TABLE nutrition_profiles DROP COLUMN height_cm;
