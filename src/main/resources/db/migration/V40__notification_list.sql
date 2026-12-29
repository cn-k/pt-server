-- Uygulamadaki bildirim listesi: kuyruk aynı zamanda kişinin bildirim geçmişidir.
ALTER TABLE notification_outbox
    ADD COLUMN read_at     TIMESTAMPTZ,
    -- Yönetici hesabında salon işleri yönetici profilinde, diğerleri hoca profilinde listelenir.
    ADD COLUMN for_manager BOOLEAN NOT NULL DEFAULT false;

-- Liste gelmeden önceki bildirimler okunmuş sayılır.
UPDATE notification_outbox SET read_at = created_at;

CREATE INDEX notification_outbox_user_idx ON notification_outbox (user_id, created_at DESC);

-- Üye olunan salonların yeni ders duyuruları telefona bildirim olarak gelsin mi; kapalıyken de listede görünür.
ALTER TABLE users ADD COLUMN gym_announcements BOOLEAN NOT NULL DEFAULT true;
