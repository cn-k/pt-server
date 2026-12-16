-- Gizlilik politikası / aydınlatma metni onayı: hangi sürüm, ne zaman.
ALTER TABLE users ADD COLUMN privacy_accepted_version VARCHAR(40);
ALTER TABLE users ADD COLUMN privacy_accepted_at TIMESTAMPTZ;
-- Vücut ölçümleri (sağlık verisi) için açık rıza. Yoksa ölçüm kaydedilemez; geri alınırsa ölçümler silinir.
ALTER TABLE users ADD COLUMN health_consent_at TIMESTAMPTZ;

-- Uygulama içi geri bildirim. Hesap silinince kişiyle bağı kopar (user_id null), metin kalır.
CREATE TABLE feedback (
    id           UUID PRIMARY KEY,
    user_id      UUID REFERENCES users (id),
    message      VARCHAR(2000) NOT NULL,
    app_version  VARCHAR(40),
    platform     VARCHAR(20),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX feedback_created_idx ON feedback (created_at DESC);
