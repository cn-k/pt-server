-- Öğrencinin set girme yetkisi (hoca öğrenci bazında seçer) ve "Gördüm" bekleyen antrenmanlar.
ALTER TABLE relationships ADD COLUMN set_permission VARCHAR(10) NOT NULL DEFAULT 'allow'
    CHECK (set_permission IN ('allow', 'notify', 'deny'));
ALTER TABLE session_workouts ADD COLUMN student_changed_at TIMESTAMPTZ;
