-- Grup dersi: antrenman artık derse değil, derse katılan öğrenciye aittir.
ALTER TABLE session_workouts ADD COLUMN student_id UUID REFERENCES users (id);

-- Grup dersinde öğrencilere bu saatin ne zaman bildirildiği; iptal süresinden sonra bildirilen derste hak yanmaz.
ALTER TABLE sessions ADD COLUMN group_notice_at TIMESTAMPTZ;

-- [jooq ignore start]
UPDATE session_workouts w SET student_id = p.student_id FROM session_participants p WHERE p.session_id = w.session_id;
ALTER TABLE session_workouts ALTER COLUMN student_id SET NOT NULL;
ALTER TABLE session_workouts DROP CONSTRAINT session_workouts_session_id_key;
-- [jooq ignore stop]

CREATE UNIQUE INDEX session_workouts_session_student_key ON session_workouts (session_id, student_id);
