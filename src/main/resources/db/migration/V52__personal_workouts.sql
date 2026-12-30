-- Kişinin takvimine kendisinin eklediği antrenman (ör. koşu). Dersten bağımsızdır: hak, onay, yoklama ve hocanın takvimiyle ilgisi yok.
CREATE TABLE personal_workouts (
    id              UUID PRIMARY KEY,
    user_id         UUID NOT NULL REFERENCES users (id),
    name            VARCHAR(200) NOT NULL,
    starts_at       TIMESTAMPTZ NOT NULL,
    program_day_id  UUID REFERENCES program_days (id) ON DELETE SET NULL,
    done_at         TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX personal_workouts_user_idx ON personal_workouts (user_id, starts_at);

-- Program gününün ya da seçilen egzersizlerin o anki kopyası.
CREATE TABLE personal_workout_exercises (
    id                UUID PRIMARY KEY,
    workout_id        UUID NOT NULL REFERENCES personal_workouts (id) ON DELETE CASCADE,
    exercise_id       UUID NOT NULL REFERENCES exercises (id),
    position          INT NOT NULL,
    measure_type      VARCHAR(20) CHECK (measure_type IN ('weight_reps', 'reps', 'time')),
    sets_count        INT NOT NULL CHECK (sets_count BETWEEN 1 AND 20),
    target_reps       INT,
    target_weight_kg  NUMERIC(6, 2),
    target_seconds    INT,
    notes             VARCHAR(500)
);

CREATE INDEX personal_workout_exercises_workout_idx ON personal_workout_exercises (workout_id);

CREATE TABLE personal_workout_sets (
    workout_exercise_id  UUID NOT NULL REFERENCES personal_workout_exercises (id) ON DELETE CASCADE,
    set_index            INT NOT NULL CHECK (set_index BETWEEN 1 AND 30),
    weight_kg            NUMERIC(6, 2),
    reps                 INT,
    seconds              INT,
    logged_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workout_exercise_id, set_index)
);

-- Öğrenci kendi antrenmanlarını bu hocaya gösteriyor mu; yalnızca öğrenci değiştirir.
ALTER TABLE relationships ADD COLUMN personal_shared BOOLEAN NOT NULL DEFAULT false;

-- [jooq ignore start]
-- Açık havada koşu; "Koşu Bandı" gibi süreyle, ağırlıksız.
WITH e AS (
    INSERT INTO exercises (id, name, muscle_group, measure_type, takes_weight)
    VALUES (gen_random_uuid(), 'Koşu', 'Kardiyo', 'time', FALSE) RETURNING id
)
INSERT INTO exercise_tags (exercise_id, tag_id)
SELECT e.id, t.id FROM e, tags t WHERE t.owner_id IS NULL AND t.name = 'Kardiyo';
-- [jooq ignore stop]
