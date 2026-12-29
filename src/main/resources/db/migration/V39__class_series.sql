-- Her hafta tekrarlayan grup dersi. Haftada birden fazla gün için her güne ayrı seri açılır.
-- Alanlar ileride üretilecek derslerin şablonudur; üretilmiş ders tek başına değişebilir (sessions.original_starts_at serideki yeridir).
CREATE TABLE class_series (
    id                UUID PRIMARY KEY,
    gym_id            UUID NOT NULL REFERENCES gyms (id),
    trainer_id        UUID NOT NULL REFERENCES users (id),
    title             VARCHAR(80) NOT NULL,
    description       VARCHAR(1000),
    capacity          INT NOT NULL CHECK (capacity > 0),
    local_start_time  TIME NOT NULL,
    duration_minutes  INT NOT NULL CHECK (duration_minutes > 0),
    starts_on         DATE NOT NULL,
    ends_on           DATE,
    generated_until   DATE NOT NULL,
    status            VARCHAR(20) NOT NULL CHECK (status IN ('active', 'ended')),
    created_by        UUID NOT NULL REFERENCES users (id),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

ALTER TABLE sessions ADD COLUMN class_series_id UUID REFERENCES class_series (id);
CREATE INDEX sessions_class_series_idx ON sessions (class_series_id);
