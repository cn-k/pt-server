-- Vücut ölçümleri: öğrencinin kendisi ya da aktif bağlantıdaki hocası girer.
-- Ölçüm öğrenciye aittir; hoca sadece bağlantı aktifken görür.
-- Kullanıcı silinirse ölçümleri de silinir.
CREATE TABLE body_measurements (
    id            UUID PRIMARY KEY,
    user_id       UUID NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    recorded_by   UUID REFERENCES users (id) ON DELETE SET NULL,
    measured_on   DATE NOT NULL,
    weight_kg     NUMERIC(5, 2) CHECK (weight_kg > 0 AND weight_kg < 500),
    body_fat_pct  NUMERIC(4, 1) CHECK (body_fat_pct >= 0 AND body_fat_pct <= 80),
    waist_cm      NUMERIC(5, 1) CHECK (waist_cm > 0 AND waist_cm < 400),
    hip_cm        NUMERIC(5, 1) CHECK (hip_cm > 0 AND hip_cm < 400),
    chest_cm      NUMERIC(5, 1) CHECK (chest_cm > 0 AND chest_cm < 400),
    arm_cm        NUMERIC(5, 1) CHECK (arm_cm > 0 AND arm_cm < 200),
    thigh_cm      NUMERIC(5, 1) CHECK (thigh_cm > 0 AND thigh_cm < 200),
    note          VARCHAR(500),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (num_nonnulls(weight_kg, body_fat_pct, waist_cm, hip_cm, chest_cm, arm_cm, thigh_cm) > 0)
);

CREATE INDEX body_measurements_user_idx ON body_measurements (user_id, measured_on DESC);
