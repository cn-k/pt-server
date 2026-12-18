-- Egzersiz etiketleri. owner_id boş olan etiket ve bağlar herkese görünür (hazır), dolu olanlar sadece o hocaya.
CREATE TABLE tags (
    id          UUID PRIMARY KEY,
    owner_id    UUID REFERENCES users (id) ON DELETE CASCADE,
    name        VARCHAR(50) NOT NULL,
    category    VARCHAR(20) CHECK (category IN ('movement', 'region', 'chain')),
    position    INT NOT NULL DEFAULT 0,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE exercise_tags (
    exercise_id  UUID NOT NULL REFERENCES exercises (id) ON DELETE CASCADE,
    tag_id       UUID NOT NULL REFERENCES tags (id) ON DELETE CASCADE,
    owner_id     UUID REFERENCES users (id) ON DELETE CASCADE
);

CREATE INDEX exercise_tags_exercise_idx ON exercise_tags (exercise_id);

-- [jooq ignore start]
INSERT INTO tags (id, name, category, position)
SELECT gen_random_uuid(), name, category, position FROM (VALUES
    ('Push', 'movement', 1), ('Pull', 'movement', 2), ('Squat', 'movement', 3), ('Hinge', 'movement', 4),
    ('Lunge', 'movement', 5), ('Carry', 'movement', 6), ('Rotation', 'movement', 7),
    ('Göğüs', 'region', 11), ('Sırt', 'region', 12), ('Omuz', 'region', 13), ('Kol', 'region', 14),
    ('Bacak', 'region', 15), ('Kalça', 'region', 16), ('Core', 'region', 17), ('Kardiyo', 'region', 18),
    ('Anterior', 'chain', 21), ('Posterior', 'chain', 22)
) AS t(name, category, position);

-- Kütüphane 100 egzersize tamamlanır.
INSERT INTO exercises (id, name, muscle_group, measure_type) VALUES
    (gen_random_uuid(), 'Incline Bench Press', 'Göğüs', 'weight_reps'),
    (gen_random_uuid(), 'Decline Bench Press', 'Göğüs', 'weight_reps'),
    (gen_random_uuid(), 'Dumbbell Bench Press', 'Göğüs', 'weight_reps'),
    (gen_random_uuid(), 'Dumbbell Fly', 'Göğüs', 'weight_reps'),
    (gen_random_uuid(), 'Cable Crossover', 'Göğüs', 'weight_reps'),
    (gen_random_uuid(), 'Pec Deck', 'Göğüs', 'weight_reps'),
    (gen_random_uuid(), 'Chest Press Machine', 'Göğüs', 'weight_reps'),
    (gen_random_uuid(), 'Chin Up', 'Sırt', 'reps'),
    (gen_random_uuid(), 'Assisted Pull Up', 'Sırt', 'weight_reps'),
    (gen_random_uuid(), 'Dumbbell Row', 'Sırt', 'weight_reps'),
    (gen_random_uuid(), 'T-Bar Row', 'Sırt', 'weight_reps'),
    (gen_random_uuid(), 'Chest Supported Row', 'Sırt', 'weight_reps'),
    (gen_random_uuid(), 'Inverted Row', 'Sırt', 'reps'),
    (gen_random_uuid(), 'Straight Arm Pulldown', 'Sırt', 'weight_reps'),
    (gen_random_uuid(), 'Back Extension', 'Sırt', 'reps'),
    (gen_random_uuid(), 'Superman', 'Sırt', 'reps'),
    (gen_random_uuid(), 'Overhead Press', 'Omuz', 'weight_reps'),
    (gen_random_uuid(), 'Arnold Press', 'Omuz', 'weight_reps'),
    (gen_random_uuid(), 'Front Raise', 'Omuz', 'weight_reps'),
    (gen_random_uuid(), 'Reverse Fly', 'Omuz', 'weight_reps'),
    (gen_random_uuid(), 'Upright Row', 'Omuz', 'weight_reps'),
    (gen_random_uuid(), 'Shrug', 'Sırt', 'weight_reps'),
    (gen_random_uuid(), 'Cable External Rotation', 'Omuz', 'weight_reps'),
    (gen_random_uuid(), 'Barbell Curl', 'Kol', 'weight_reps'),
    (gen_random_uuid(), 'Preacher Curl', 'Kol', 'weight_reps'),
    (gen_random_uuid(), 'Incline Dumbbell Curl', 'Kol', 'weight_reps'),
    (gen_random_uuid(), 'Cable Curl', 'Kol', 'weight_reps'),
    (gen_random_uuid(), 'Skull Crusher', 'Kol', 'weight_reps'),
    (gen_random_uuid(), 'Overhead Triceps Extension', 'Kol', 'weight_reps'),
    (gen_random_uuid(), 'Close Grip Bench Press', 'Kol', 'weight_reps'),
    (gen_random_uuid(), 'Wrist Curl', 'Kol', 'weight_reps'),
    (gen_random_uuid(), 'Front Squat', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Goblet Squat', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Hack Squat', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Bodyweight Squat', 'Bacak', 'reps'),
    (gen_random_uuid(), 'Bulgarian Split Squat', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Walking Lunge', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Reverse Lunge', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Step Up', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Sumo Deadlift', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Trap Bar Deadlift', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Good Morning', 'Arka bacak', 'weight_reps'),
    (gen_random_uuid(), 'Nordic Curl', 'Arka bacak', 'reps'),
    (gen_random_uuid(), 'Seated Calf Raise', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Hip Abduction', 'Kalça', 'weight_reps'),
    (gen_random_uuid(), 'Hip Adduction', 'Bacak', 'weight_reps'),
    (gen_random_uuid(), 'Glute Bridge', 'Kalça', 'reps'),
    (gen_random_uuid(), 'Cable Glute Kickback', 'Kalça', 'weight_reps'),
    (gen_random_uuid(), 'Kettlebell Swing', 'Kalça', 'weight_reps'),
    (gen_random_uuid(), 'Side Plank', 'Karın', 'time'),
    (gen_random_uuid(), 'Hollow Hold', 'Karın', 'time'),
    (gen_random_uuid(), 'Dead Bug', 'Karın', 'reps'),
    (gen_random_uuid(), 'Bird Dog', 'Karın', 'reps'),
    (gen_random_uuid(), 'Hanging Leg Raise', 'Karın', 'reps'),
    (gen_random_uuid(), 'Russian Twist', 'Karın', 'reps'),
    (gen_random_uuid(), 'Cable Woodchopper', 'Karın', 'weight_reps'),
    (gen_random_uuid(), 'Pallof Press', 'Karın', 'weight_reps'),
    (gen_random_uuid(), 'Ab Wheel Rollout', 'Karın', 'reps'),
    (gen_random_uuid(), 'Sit Up', 'Karın', 'reps'),
    (gen_random_uuid(), 'Bicycle Crunch', 'Karın', 'reps'),
    (gen_random_uuid(), 'Farmer''s Walk', 'Karın', 'time'),
    (gen_random_uuid(), 'Suitcase Carry', 'Karın', 'time'),
    (gen_random_uuid(), 'Burpee', 'Kardiyo', 'reps'),
    (gen_random_uuid(), 'Jumping Jack', 'Kardiyo', 'time'),
    (gen_random_uuid(), 'İp Atlama', 'Kardiyo', 'time'),
    (gen_random_uuid(), 'Box Jump', 'Bacak', 'reps'),
    (gen_random_uuid(), 'Battle Rope', 'Kardiyo', 'time'),
    (gen_random_uuid(), 'Kürek Makinesi', 'Kardiyo', 'time'),
    (gen_random_uuid(), 'Eliptik', 'Kardiyo', 'time'),
    (gen_random_uuid(), 'Stair Climber', 'Kardiyo', 'time'),
    (gen_random_uuid(), 'Medicine Ball Slam', 'Karın', 'reps');

INSERT INTO exercise_tags (exercise_id, tag_id)
SELECT e.id, t.id
FROM (VALUES
    ('Bench Press', 'Push,Göğüs,Anterior'),
    ('Incline Dumbbell Press', 'Push,Göğüs,Anterior'),
    ('Şınav', 'Push,Göğüs,Anterior'),
    ('Dips', 'Push,Göğüs,Kol,Anterior'),
    ('Squat', 'Squat,Bacak,Kalça,Anterior'),
    ('Leg Press', 'Squat,Bacak,Anterior'),
    ('Lunge', 'Lunge,Bacak,Kalça,Anterior'),
    ('Leg Extension', 'Bacak,Anterior'),
    ('Leg Curl', 'Bacak,Posterior'),
    ('Calf Raise', 'Bacak,Posterior'),
    ('Hip Thrust', 'Hinge,Kalça,Posterior'),
    ('Romanian Deadlift', 'Hinge,Bacak,Kalça,Posterior'),
    ('Deadlift', 'Hinge,Sırt,Bacak,Posterior'),
    ('Barfiks', 'Pull,Sırt,Posterior'),
    ('Lat Pulldown', 'Pull,Sırt,Posterior'),
    ('Barbell Row', 'Pull,Sırt,Posterior'),
    ('Seated Cable Row', 'Pull,Sırt,Posterior'),
    ('Face Pull', 'Pull,Omuz,Posterior'),
    ('Shoulder Press', 'Push,Omuz,Anterior'),
    ('Lateral Raise', 'Omuz'),
    ('Biceps Curl', 'Pull,Kol,Anterior'),
    ('Hammer Curl', 'Pull,Kol,Anterior'),
    ('Triceps Pushdown', 'Push,Kol,Posterior'),
    ('Plank', 'Core,Anterior'),
    ('Crunch', 'Core,Anterior'),
    ('Leg Raise', 'Core,Anterior'),
    ('Mountain Climber', 'Kardiyo,Core'),
    ('Koşu Bandı', 'Kardiyo'),
    ('Bisiklet', 'Kardiyo'),
    ('Incline Bench Press', 'Push,Göğüs,Anterior'),
    ('Decline Bench Press', 'Push,Göğüs,Anterior'),
    ('Dumbbell Bench Press', 'Push,Göğüs,Anterior'),
    ('Dumbbell Fly', 'Göğüs,Anterior'),
    ('Cable Crossover', 'Göğüs,Anterior'),
    ('Pec Deck', 'Göğüs,Anterior'),
    ('Chest Press Machine', 'Push,Göğüs,Anterior'),
    ('Chin Up', 'Pull,Sırt,Kol,Posterior'),
    ('Assisted Pull Up', 'Pull,Sırt,Posterior'),
    ('Dumbbell Row', 'Pull,Sırt,Posterior'),
    ('T-Bar Row', 'Pull,Sırt,Posterior'),
    ('Chest Supported Row', 'Pull,Sırt,Posterior'),
    ('Inverted Row', 'Pull,Sırt,Posterior'),
    ('Straight Arm Pulldown', 'Pull,Sırt,Posterior'),
    ('Back Extension', 'Hinge,Sırt,Posterior'),
    ('Superman', 'Sırt,Core,Posterior'),
    ('Overhead Press', 'Push,Omuz,Anterior'),
    ('Arnold Press', 'Push,Omuz,Anterior'),
    ('Front Raise', 'Omuz,Anterior'),
    ('Reverse Fly', 'Pull,Omuz,Posterior'),
    ('Upright Row', 'Pull,Omuz'),
    ('Shrug', 'Pull,Sırt,Posterior'),
    ('Cable External Rotation', 'Rotation,Omuz,Posterior'),
    ('Barbell Curl', 'Pull,Kol,Anterior'),
    ('Preacher Curl', 'Pull,Kol,Anterior'),
    ('Incline Dumbbell Curl', 'Pull,Kol,Anterior'),
    ('Cable Curl', 'Pull,Kol,Anterior'),
    ('Skull Crusher', 'Push,Kol,Posterior'),
    ('Overhead Triceps Extension', 'Push,Kol,Posterior'),
    ('Close Grip Bench Press', 'Push,Kol,Göğüs,Anterior'),
    ('Wrist Curl', 'Kol'),
    ('Front Squat', 'Squat,Bacak,Core,Anterior'),
    ('Goblet Squat', 'Squat,Bacak,Kalça,Anterior'),
    ('Hack Squat', 'Squat,Bacak,Anterior'),
    ('Bodyweight Squat', 'Squat,Bacak,Kalça,Anterior'),
    ('Bulgarian Split Squat', 'Lunge,Bacak,Kalça,Anterior'),
    ('Walking Lunge', 'Lunge,Bacak,Kalça,Anterior'),
    ('Reverse Lunge', 'Lunge,Bacak,Kalça,Anterior'),
    ('Step Up', 'Lunge,Bacak,Kalça,Anterior'),
    ('Sumo Deadlift', 'Hinge,Bacak,Kalça,Posterior'),
    ('Trap Bar Deadlift', 'Hinge,Bacak,Sırt,Posterior'),
    ('Good Morning', 'Hinge,Bacak,Sırt,Posterior'),
    ('Nordic Curl', 'Bacak,Posterior'),
    ('Seated Calf Raise', 'Bacak,Posterior'),
    ('Hip Abduction', 'Kalça'),
    ('Hip Adduction', 'Bacak'),
    ('Glute Bridge', 'Hinge,Kalça,Posterior'),
    ('Cable Glute Kickback', 'Kalça,Posterior'),
    ('Kettlebell Swing', 'Hinge,Kalça,Sırt,Posterior'),
    ('Side Plank', 'Core'),
    ('Hollow Hold', 'Core,Anterior'),
    ('Dead Bug', 'Core,Anterior'),
    ('Bird Dog', 'Core,Posterior'),
    ('Hanging Leg Raise', 'Core,Anterior'),
    ('Russian Twist', 'Rotation,Core'),
    ('Cable Woodchopper', 'Rotation,Core'),
    ('Pallof Press', 'Core'),
    ('Ab Wheel Rollout', 'Core,Anterior'),
    ('Sit Up', 'Core,Anterior'),
    ('Bicycle Crunch', 'Rotation,Core,Anterior'),
    ('Farmer''s Walk', 'Carry,Core,Kol'),
    ('Suitcase Carry', 'Carry,Core'),
    ('Burpee', 'Kardiyo,Core'),
    ('Jumping Jack', 'Kardiyo'),
    ('İp Atlama', 'Kardiyo'),
    ('Box Jump', 'Squat,Bacak,Kardiyo'),
    ('Battle Rope', 'Kardiyo,Omuz'),
    ('Kürek Makinesi', 'Pull,Kardiyo,Sırt'),
    ('Eliptik', 'Kardiyo'),
    ('Stair Climber', 'Kardiyo,Bacak'),
    ('Medicine Ball Slam', 'Core,Kardiyo')
) AS m(exercise, names)
JOIN exercises e ON e.name = m.exercise AND e.owner_id IS NULL
JOIN tags t ON t.owner_id IS NULL AND t.name = ANY (string_to_array(m.names, ','));

-- Hocaların yazdığı kas grupları kaybolmasın: hazır etiketle aynı ada sahip değilse kendi etiketi olur.
INSERT INTO tags (id, owner_id, name)
SELECT gen_random_uuid(), g.owner_id, g.name
FROM (
    SELECT owner_id, min(left(muscle_group, 50)) AS name FROM exercises
    WHERE owner_id IS NOT NULL AND muscle_group IS NOT NULL
    GROUP BY owner_id, lower(left(muscle_group, 50))
) g
WHERE NOT EXISTS (SELECT 1 FROM tags d WHERE d.owner_id IS NULL AND lower(d.name) = lower(g.name));

INSERT INTO exercise_tags (exercise_id, tag_id, owner_id)
SELECT e.id, t.id, e.owner_id
FROM exercises e
JOIN tags t ON (t.owner_id IS NULL OR t.owner_id = e.owner_id) AND lower(t.name) = lower(left(e.muscle_group, 50))
WHERE e.owner_id IS NOT NULL;
-- [jooq ignore stop]
