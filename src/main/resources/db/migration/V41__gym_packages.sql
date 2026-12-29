-- Paketi kim satar ve yönetir: hoca ('trainer') ya da salon ('gym').
-- Şube ayarı bütün hocaları kapsar; gym_members.packages_by dolu olan hoca istisnadır.
ALTER TABLE gyms ADD COLUMN packages_by VARCHAR(10) NOT NULL DEFAULT 'trainer'
    CHECK (packages_by IN ('trainer', 'gym'));
ALTER TABLE gym_members ADD COLUMN packages_by VARCHAR(10)
    CHECK (packages_by IS NULL OR (packages_by IN ('trainer', 'gym') AND role = 'trainer'));

-- Paketin sahibi satıldığı anda yazılır; ayar sonradan değişse de değişmez. gym_id boşsa paketi hoca satmıştır.
ALTER TABLE packages ADD COLUMN gym_id UUID REFERENCES gyms (id);
ALTER TABLE packages ADD COLUMN created_by UUID REFERENCES users (id);
-- Kalan hakları başka hocaya aktarılan paketin ilk satıldığı hali; ücret ve ödeme yalnızca orada durur.
ALTER TABLE packages ADD COLUMN origin_id UUID REFERENCES packages (id);
ALTER TABLE packages ADD CONSTRAINT packages_origin CHECK (origin_id IS NULL OR (gym_id IS NOT NULL AND price IS NULL AND paid_at IS NULL));
-- Aktarma ile kapanan paketin haklarının geçtiği yeni paket.
ALTER TABLE packages ADD COLUMN moved_to UUID REFERENCES packages (id);
CREATE INDEX packages_gym_idx ON packages (gym_id) WHERE gym_id IS NOT NULL;
