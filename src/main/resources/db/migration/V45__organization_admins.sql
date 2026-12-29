-- Kurum yöneticisi: kurumun bütün şubelerini yönetir, şube açar/kapatır, yönetici ekler. Her şubede ayrıca gym_members
-- 'manager' kaydı vardır; yalnızca gym_members kaydı olan yönetici şube yöneticisidir.
CREATE TABLE organization_admins (
    organization_id  UUID NOT NULL REFERENCES organizations (id),
    user_id          UUID NOT NULL REFERENCES users (id),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (organization_id, user_id)
);
CREATE INDEX organization_admins_user_idx ON organization_admins (user_id);

-- Dolu ise şube kapalıdır: raporlar dışında görünmez, geri açılabilir.
ALTER TABLE gyms ADD COLUMN closed_at TIMESTAMPTZ;

-- [jooq ignore start]
-- Davet kodu artık şube yöneticisi (manager) ve kurum yöneticisi (admin) için de olur.
ALTER TABLE gym_invites DROP CONSTRAINT gym_invites_role_check;
ALTER TABLE gym_invites ADD CONSTRAINT gym_invites_role_check CHECK (role IN ('trainer', 'student', 'manager', 'admin'));

-- Bugüne kadarki yöneticileri platform sahibi ekledi ve hepsi kurumun yöneticisiydi.
INSERT INTO organization_admins (organization_id, user_id)
SELECT DISTINCT g.organization_id, m.user_id FROM gym_members m JOIN gyms g ON g.id = m.gym_id
WHERE m.role = 'manager' AND g.organization_id IS NOT NULL;
INSERT INTO gym_members (gym_id, user_id, role)
SELECT g.id, a.user_id, 'manager' FROM organization_admins a JOIN gyms g ON g.organization_id = a.organization_id
ON CONFLICT DO NOTHING;
-- [jooq ignore stop]
