-- Saat sınırı açık mı: hiç ayar yapmayan hocada her saat açık, sınır açıkken aralık yoksa her saat kapalı.
ALTER TABLE users ADD COLUMN availability_restricted BOOLEAN NOT NULL DEFAULT FALSE;

-- Tek bir haftaya özel düzen (week_start = pazartesi). Kaydı olan haftada kalıcı düzen geçerli değildir.
CREATE TABLE availability_weeks (
    trainer_id  UUID NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    week_start  DATE NOT NULL,
    PRIMARY KEY (trainer_id, week_start)
);

CREATE TABLE availability_week_slots (
    trainer_id  UUID NOT NULL,
    week_start  DATE NOT NULL,
    weekday     SMALLINT NOT NULL CHECK (weekday BETWEEN 1 AND 7),
    start_time  TIME NOT NULL,
    end_time    TIME NOT NULL,
    CHECK (end_time > start_time),
    PRIMARY KEY (trainer_id, week_start, weekday, start_time),
    FOREIGN KEY (trainer_id, week_start) REFERENCES availability_weeks (trainer_id, week_start) ON DELETE CASCADE
);

-- [jooq ignore start]
UPDATE users SET availability_restricted = TRUE WHERE id IN (SELECT trainer_id FROM trainer_availability);
-- [jooq ignore stop]
