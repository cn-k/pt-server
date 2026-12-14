-- Egzersiz kütüphanesi, program şablonları, derse bağlanan antrenman ve set kayıtları.
-- Planlanan (hocanın hedefi) ile yapılan (girilen setler) ayrı tablolardadır.

-- measure_type: weight_reps = kg × tekrar, reps = sadece tekrar (vücut ağırlığı), time = süre (sn).
-- owner_id boşsa herkesin gördüğü genel egzersizdir; doluysa sadece o hocanın.
CREATE TABLE exercises (
    id            UUID PRIMARY KEY,
    owner_id      UUID REFERENCES users (id),
    name          VARCHAR(200) NOT NULL,
    muscle_group  VARCHAR(100),
    measure_type  VARCHAR(20) NOT NULL CHECK (measure_type IN ('weight_reps', 'reps', 'time')),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE programs (
    id          UUID PRIMARY KEY,
    trainer_id  UUID NOT NULL REFERENCES users (id),
    name        VARCHAR(200) NOT NULL,
    notes       VARCHAR(2000),
    archived    BOOLEAN NOT NULL DEFAULT FALSE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX programs_trainer_idx ON programs (trainer_id);

-- Antrenman günü (ör. "Pull Day").
CREATE TABLE program_days (
    id          UUID PRIMARY KEY,
    program_id  UUID NOT NULL REFERENCES programs (id) ON DELETE CASCADE,
    name        VARCHAR(200) NOT NULL,
    position    INT NOT NULL
);

-- Günün egzersizleri ve hedefleri (ör. 3 set × 10 tekrar, 20 kg).
CREATE TABLE program_day_exercises (
    id                UUID PRIMARY KEY,
    program_day_id    UUID NOT NULL REFERENCES program_days (id) ON DELETE CASCADE,
    exercise_id       UUID NOT NULL REFERENCES exercises (id),
    position          INT NOT NULL,
    sets_count        INT NOT NULL CHECK (sets_count BETWEEN 1 AND 20),
    target_reps       INT,
    target_weight_kg  NUMERIC(6, 2),
    target_seconds    INT,
    notes             VARCHAR(500)
);

-- Derse bağlanan antrenman: program gününün o anki kopyasıdır, şablon sonradan değişse de bozulmaz.
CREATE TABLE session_workouts (
    id              UUID PRIMARY KEY,
    session_id      UUID NOT NULL UNIQUE REFERENCES sessions (id),
    program_day_id  UUID REFERENCES program_days (id) ON DELETE SET NULL,
    name            VARCHAR(200) NOT NULL,
    created_by      UUID NOT NULL REFERENCES users (id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE session_workout_exercises (
    id                  UUID PRIMARY KEY,
    session_workout_id  UUID NOT NULL REFERENCES session_workouts (id) ON DELETE CASCADE,
    exercise_id         UUID NOT NULL REFERENCES exercises (id),
    position            INT NOT NULL,
    sets_count          INT NOT NULL,
    target_reps         INT,
    target_weight_kg    NUMERIC(6, 2),
    target_seconds      INT,
    notes               VARCHAR(500)
);

-- Gerçekleşen setler. Her set tek tek girilir; aynı set tekrar girilirse üzerine yazılır.
CREATE TABLE logged_sets (
    id                   UUID PRIMARY KEY,
    workout_exercise_id  UUID NOT NULL REFERENCES session_workout_exercises (id) ON DELETE CASCADE,
    set_index            INT NOT NULL CHECK (set_index BETWEEN 1 AND 30),
    weight_kg            NUMERIC(6, 2),
    reps                 INT,
    seconds              INT,
    logged_by            UUID NOT NULL REFERENCES users (id),
    logged_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (workout_exercise_id, set_index)
);

CREATE INDEX session_workout_exercises_exercise_idx ON session_workout_exercises (exercise_id);

-- [jooq ignore start]
-- Başlangıç egzersiz kütüphanesi (genel, herkes görür).
INSERT INTO exercises (id, name, muscle_group, measure_type) VALUES
    (gen_random_uuid(), 'Bench Press', 'Göğüs', 'weight_reps'),
    (gen_random_uuid(), 'Incline Dumbbell Press', 'Göğüs', 'weight_reps'),
    (gen_random_uuid(), 'Şınav', 'Göğüs', 'reps'),
    (gen_random_uuid(), 'Dips', 'Göğüs', 'reps'),
    (gen_random_uuid(), 'Squat', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Leg Press', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Lunge', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Leg Extension', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Leg Curl', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Calf Raise', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Hip Thrust', 'Kalça', 'weight_reps'),
    (gen_random_uuid(), 'Romanian Deadlift', 'Arka bacak', 'weight_reps'),
    (gen_random_uuid(), 'Deadlift', 'Sırt', 'weight_reps'),
    (gen_random_uuid(), 'Barfiks', 'Sırt', 'reps'),
    (gen_random_uuid(), 'Lat Pulldown', 'Sırt', 'weight_reps'),
    (gen_random_uuid(), 'Barbell Row', 'Sırt', 'weight_reps'),
    (gen_random_uuid(), 'Seated Cable Row', 'Sırt', 'weight_reps'),
    (gen_random_uuid(), 'Face Pull', 'Omuz', 'weight_reps'),
    (gen_random_uuid(), 'Shoulder Press', 'Omuz', 'weight_reps'),
    (gen_random_uuid(), 'Lateral Raise', 'Omuz', 'weight_reps'),
    (gen_random_uuid(), 'Biceps Curl', 'Kol', 'weight_reps'),
    (gen_random_uuid(), 'Hammer Curl', 'Kol', 'weight_reps'),
    (gen_random_uuid(), 'Triceps Pushdown', 'Kol', 'weight_reps'),
    (gen_random_uuid(), 'Plank', 'Karın', 'time'),
    (gen_random_uuid(), 'Crunch', 'Karın', 'time'),
    (gen_random_uuid(), 'Leg Raise', 'Karın', 'reps'),
    (gen_random_uuid(), 'Mountain Climber', 'Kardiyo', 'time'),
    (gen_random_uuid(), 'Koşu Bandı', 'Kardiyo', 'time'),
    (gen_random_uuid(), 'Bisiklet', 'Kardiyo', 'time');
-- [jooq ignore stop]
