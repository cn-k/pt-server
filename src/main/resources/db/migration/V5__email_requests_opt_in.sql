-- E-postayla bağlantı isteği isteğe bağlıdır ve varsayılan kapalıdır.
ALTER TABLE users ADD COLUMN accepts_email_requests BOOLEAN NOT NULL DEFAULT false;

-- E-postayla istek denemeleri: hedef adres kayıtlı olsun olmasın her deneme sayılır,
-- böylece günlük sınır hesabından hesabın varlığı anlaşılmaz.
CREATE TABLE relationship_request_attempts (
    id            UUID PRIMARY KEY,
    requester_id  UUID NOT NULL REFERENCES users (id),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX relationship_request_attempts_requester_idx ON relationship_request_attempts (requester_id, created_at);
