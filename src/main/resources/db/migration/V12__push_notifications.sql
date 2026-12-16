-- Push bildirimleri: cihazın Expo bildirim adresi (ExponentPushToken[...]). Bir cihaz bir kullanıcıya bağlıdır;
-- aynı cihazda başka hesapla girilince adres yeni kullanıcıya geçer.
CREATE TABLE push_tokens (
    token         VARCHAR(255) PRIMARY KEY,
    user_id       UUID NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    platform      VARCHAR(20),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX push_tokens_user_idx ON push_tokens (user_id);

-- Gönderilecek bildirimler. İşlem içinde yazılır, arka plandaki iş gönderir; Expo'ya ulaşılamazsa sonra tekrar denenir.
CREATE TABLE notification_outbox (
    id          UUID PRIMARY KEY,
    user_id     UUID NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    title       VARCHAR(200) NOT NULL,
    body        VARCHAR(500) NOT NULL,
    session_id  UUID,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    sent_at     TIMESTAMPTZ,
    attempts    INT NOT NULL DEFAULT 0,
    last_error  VARCHAR(500)
);
CREATE INDEX notification_outbox_pending_idx ON notification_outbox (created_at) WHERE sent_at IS NULL;

-- "Dersin 1 saat sonra" hatırlatması bir kez gönderilsin.
ALTER TABLE sessions ADD COLUMN reminder_sent_at TIMESTAMPTZ;
