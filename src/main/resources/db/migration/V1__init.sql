-- İlk şema: kullanıcılar, kurum/salon, hoca-öğrenci ilişkisi, davetler, paketler ve dersler.
-- "[jooq ignore start/stop]" arasındaki satırlar sadece PostgreSQL'de çalışır, jOOQ kod üretimi bunları atlar.

-- [jooq ignore start]
CREATE EXTENSION IF NOT EXISTS btree_gist;
-- [jooq ignore stop]

CREATE TABLE users (
    id            UUID PRIMARY KEY,
    firebase_uid  VARCHAR(128) NOT NULL UNIQUE,
    email         VARCHAR(320),
    display_name  VARCHAR(200) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- [jooq ignore start]
CREATE UNIQUE INDEX users_email_lower_key ON users (lower(email));
-- [jooq ignore stop]

CREATE TABLE organizations (
    id          UUID PRIMARY KEY,
    name        VARCHAR(200) NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE gyms (
    id               UUID PRIMARY KEY,
    organization_id  UUID REFERENCES organizations (id),
    name             VARCHAR(200) NOT NULL,
    address          VARCHAR(500),
    capacity         INT NOT NULL DEFAULT 1 CHECK (capacity > 0),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE gym_members (
    gym_id      UUID NOT NULL REFERENCES gyms (id),
    user_id     UUID NOT NULL REFERENCES users (id),
    role        VARCHAR(20) NOT NULL CHECK (role IN ('manager', 'trainer')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (gym_id, user_id, role)
);

-- Hocanın iptal ve no-show politikası.
CREATE TABLE trainer_settings (
    trainer_id           UUID PRIMARY KEY REFERENCES users (id),
    cancel_window_hours  INT NOT NULL DEFAULT 12 CHECK (cancel_window_hours >= 0),
    late_cancel_burns    BOOLEAN NOT NULL DEFAULT TRUE,
    no_show_burns        BOOLEAN NOT NULL DEFAULT TRUE
);

-- Hocanın haftalık çalışma saatleri (yerel saat, Europe/Istanbul). weekday: 1 = Pazartesi ... 7 = Pazar.
CREATE TABLE trainer_availability (
    id          UUID PRIMARY KEY,
    trainer_id  UUID NOT NULL REFERENCES users (id),
    gym_id      UUID REFERENCES gyms (id),
    weekday     SMALLINT NOT NULL CHECK (weekday BETWEEN 1 AND 7),
    start_time  TIME NOT NULL,
    end_time    TIME NOT NULL,
    CHECK (end_time > start_time)
);

CREATE TABLE relationships (
    id            UUID PRIMARY KEY,
    trainer_id    UUID NOT NULL REFERENCES users (id),
    student_id    UUID NOT NULL REFERENCES users (id),
    status        VARCHAR(20) NOT NULL CHECK (status IN ('pending', 'active', 'rejected', 'ended')),
    initiated_by  UUID NOT NULL REFERENCES users (id),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at    TIMESTAMPTZ,
    ended_at      TIMESTAMPTZ,
    CHECK (trainer_id <> student_id)
);

-- [jooq ignore start]
-- Aynı hoca-öğrenci çifti için aynı anda yalnızca bir bekleyen veya aktif ilişki olabilir.
CREATE UNIQUE INDEX relationships_open_pair_key
    ON relationships (trainer_id, student_id)
    WHERE status IN ('pending', 'active');
-- [jooq ignore stop]

CREATE TABLE invites (
    id          UUID PRIMARY KEY,
    code        VARCHAR(12) NOT NULL UNIQUE,
    trainer_id  UUID NOT NULL REFERENCES users (id),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at  TIMESTAMPTZ NOT NULL,
    used_by     UUID REFERENCES users (id),
    used_at     TIMESTAMPTZ
);

CREATE TABLE packages (
    id               UUID PRIMARY KEY,
    relationship_id  UUID NOT NULL REFERENCES relationships (id),
    total_credits    INT NOT NULL CHECK (total_credits > 0),
    expires_on       DATE,
    status           VARCHAR(20) NOT NULL CHECK (status IN ('active', 'closed')),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Tekrarlayan ders kuralı. Saat ve gün yerel saate göre tutulur (Europe/Istanbul).
CREATE TABLE session_series (
    id                UUID PRIMARY KEY,
    trainer_id        UUID NOT NULL REFERENCES users (id),
    relationship_id   UUID REFERENCES relationships (id),
    gym_id            UUID REFERENCES gyms (id),
    location_type     VARCHAR(20) NOT NULL CHECK (location_type IN ('gym', 'online', 'other')),
    location_text     VARCHAR(500),
    weekday           SMALLINT NOT NULL CHECK (weekday BETWEEN 1 AND 7),
    local_start_time  TIME NOT NULL,
    duration_minutes  INT NOT NULL CHECK (duration_minutes > 0),
    starts_on         DATE NOT NULL,
    ends_on           DATE,
    generated_until   DATE NOT NULL,
    status            VARCHAR(20) NOT NULL CHECK (status IN ('requested', 'active', 'rejected', 'ended')),
    requested_by      UUID NOT NULL REFERENCES users (id),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE sessions (
    id                  UUID PRIMARY KEY,
    series_id           UUID REFERENCES session_series (id),
    original_starts_at  TIMESTAMPTZ,
    trainer_id          UUID NOT NULL REFERENCES users (id),
    gym_id              UUID REFERENCES gyms (id),
    starts_at           TIMESTAMPTZ NOT NULL,
    ends_at             TIMESTAMPTZ NOT NULL,
    status              VARCHAR(20) NOT NULL CHECK (status IN ('requested', 'scheduled', 'completed', 'cancelled', 'rejected', 'no_show')),
    location_type       VARCHAR(20) NOT NULL CHECK (location_type IN ('gym', 'online', 'other')),
    location_text       VARCHAR(500),
    requested_by        UUID NOT NULL REFERENCES users (id),
    is_exception        BOOLEAN NOT NULL DEFAULT FALSE,
    cancelled_by        UUID REFERENCES users (id),
    cancel_reason       VARCHAR(500),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (ends_at > starts_at),
    UNIQUE (series_id, original_starts_at)
);

-- [jooq ignore start]
-- Bir hoca aynı saatte iki derse giremez (bekleyen istekler de saati tutar).
ALTER TABLE sessions ADD CONSTRAINT sessions_trainer_no_overlap
    EXCLUDE USING gist (trainer_id WITH =, tstzrange(starts_at, ends_at) WITH &&)
    WHERE (status IN ('requested', 'scheduled'));
-- [jooq ignore stop]

CREATE INDEX sessions_trainer_time_idx ON sessions (trainer_id, starts_at);
CREATE INDEX sessions_series_idx ON sessions (series_id);

-- Derse katılanlar. Grup dersi için bir derse birden fazla satır eklenebilir; MVP'de tek katılımcı.
CREATE TABLE session_participants (
    session_id       UUID NOT NULL REFERENCES sessions (id),
    student_id       UUID NOT NULL REFERENCES users (id),
    relationship_id  UUID REFERENCES relationships (id),
    status           VARCHAR(20) NOT NULL CHECK (status IN ('invited', 'confirmed', 'attended', 'no_show', 'cancelled')),
    PRIMARY KEY (session_id, student_id)
);

CREATE INDEX session_participants_student_idx ON session_participants (student_id);

-- Paket hak hareketleri. Kalan hak bu kayıtlardan hesaplanır.
CREATE TABLE package_ledger (
    id          UUID PRIMARY KEY,
    package_id  UUID NOT NULL REFERENCES packages (id),
    session_id  UUID REFERENCES sessions (id),
    kind        VARCHAR(20) NOT NULL CHECK (kind IN ('reserve', 'consume', 'release', 'burn', 'adjust')),
    amount      INT NOT NULL,
    note        VARCHAR(500),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
