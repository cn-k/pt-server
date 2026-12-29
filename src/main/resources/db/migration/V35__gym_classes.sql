-- Salon (şube) üyeliği ve kontenjanlı açık ders.

-- Şubeye üye öğrenci. Hocası olması gerekmez; hoca-öğrenci ilişkisinden (relationships) ayrıdır.
CREATE TABLE gym_students (
    gym_id      UUID NOT NULL REFERENCES gyms (id),
    student_id  UUID NOT NULL REFERENCES users (id),
    joined_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (gym_id, student_id)
);
CREATE INDEX gym_students_student_idx ON gym_students (student_id);
CREATE INDEX gym_members_user_idx ON gym_members (user_id);

-- Salon davet kodları. trainer: tek kullanımlık ve süreli. student: çok kullanımlık, yenilenince eskisi silinir.
CREATE TABLE gym_invites (
    id          UUID PRIMARY KEY,
    gym_id      UUID NOT NULL REFERENCES gyms (id),
    role        VARCHAR(20) NOT NULL CHECK (role IN ('trainer', 'student')),
    code        VARCHAR(12) NOT NULL UNIQUE,
    created_by  UUID NOT NULL REFERENCES users (id),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at  TIMESTAMPTZ,
    used_by     UUID REFERENCES users (id),
    used_at     TIMESTAMPTZ
);
CREATE INDEX gym_invites_gym_idx ON gym_invites (gym_id);

-- Açık ders: kontenjanı (capacity) dolu olan ders satırı. Diğer derslerde bu alanlar boştur.
-- credit_mode: included = üyeliğe dahil (hak düşmez); package = paketten düşer (henüz kullanılmıyor).
ALTER TABLE sessions ADD COLUMN title VARCHAR(80);
ALTER TABLE sessions ADD COLUMN capacity INT CHECK (capacity > 0);
ALTER TABLE sessions ADD COLUMN credit_mode VARCHAR(20) CHECK (credit_mode IN ('included', 'package'));
ALTER TABLE sessions ADD CONSTRAINT sessions_class_fields
    CHECK (capacity IS NULL OR (title IS NOT NULL AND gym_id IS NOT NULL AND credit_mode IS NOT NULL));

-- [jooq ignore start]
CREATE UNIQUE INDEX gym_invites_student_code_key ON gym_invites (gym_id) WHERE role = 'student';
CREATE INDEX sessions_gym_class_idx ON sessions (gym_id, starts_at) WHERE capacity IS NOT NULL;
-- [jooq ignore stop]
