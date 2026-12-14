-- Paket ve ders hakkı (kredi).
--
-- Bir dersin hak durumu katılımcı satırında tutulur (grup dersinde her öğrenci kendi hakkını kullanır):
--   none      : bu ders henüz bir paketten karşılanmıyor (paketsiz)
--   reserved  : ders onaylandı, paketten 1 hak ayrıldı
--   consumed  : ders yapıldı, hak kullanıldı
--   burned    : geç iptal veya gelmeme nedeniyle hak yandı
-- İptal edilen veya hakkı iade edilen dersler tekrar "none" olur.
-- Kalan hak = toplam + düzeltmeler - (reserved + consumed + burned). package_ledger tüm hareketlerin geçmişidir.

ALTER TABLE packages ADD COLUMN note VARCHAR(500);
ALTER TABLE packages ADD COLUMN price NUMERIC(10, 2) CHECK (price >= 0);
ALTER TABLE packages ADD COLUMN closed_at TIMESTAMPTZ;
CREATE INDEX packages_relationship_idx ON packages (relationship_id);

ALTER TABLE session_participants ADD COLUMN package_id UUID REFERENCES packages (id);
ALTER TABLE session_participants ADD COLUMN credit_state VARCHAR(20) NOT NULL DEFAULT 'none'
    CHECK (credit_state IN ('none', 'reserved', 'consumed', 'burned'));
ALTER TABLE session_participants ADD CONSTRAINT session_participants_credit_package
    CHECK ((credit_state = 'none') = (package_id IS NULL));
CREATE INDEX session_participants_package_idx ON session_participants (package_id);
CREATE INDEX session_participants_relationship_idx ON session_participants (relationship_id);

ALTER TABLE package_ledger ADD COLUMN created_by UUID REFERENCES users (id);
CREATE INDEX package_ledger_package_idx ON package_ledger (package_id, created_at);
