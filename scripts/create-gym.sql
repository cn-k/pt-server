-- Kurum, şube ve ilk yöneticiyi oluşturur. Yöneticinin uygulamada hesabı olmalı; bir hocanın öğrencisi ya da
-- bir salonun üyesi olan hesap yönetici olamaz (yönetici hesabı öğrenci olamaz).
-- Kullanım (canlıda önce yedeği kontrol edin):
--   psql "$DATABASE_URL" -v org="Örnek Spor" -v gym="Kadıköy" -v manager="yonetici@ornek.com" -f scripts/create-gym.sql
-- Aynı kuruma ikinci şube için aynı org adıyla yeniden çalıştırın.
\set ON_ERROR_STOP on
BEGIN;
INSERT INTO organizations (id, name)
SELECT gen_random_uuid(), :'org' WHERE NOT EXISTS (SELECT 1 FROM organizations WHERE name = :'org');

INSERT INTO gyms (id, organization_id, name)
SELECT gen_random_uuid(), o.id, :'gym' FROM organizations o
WHERE o.name = :'org' AND NOT EXISTS (SELECT 1 FROM gyms g WHERE g.organization_id = o.id AND g.name = :'gym');

INSERT INTO gym_members (gym_id, user_id, role)
SELECT g.id, u.id, 'manager'
FROM gyms g JOIN organizations o ON o.id = g.organization_id, users u
WHERE o.name = :'org' AND g.name = :'gym' AND lower(u.email) = lower(:'manager') AND u.deleted_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM relationships r WHERE r.student_id = u.id AND r.status IN ('pending', 'active'))
  AND NOT EXISTS (SELECT 1 FROM gym_students s WHERE s.student_id = u.id)
ON CONFLICT DO NOTHING;

-- Kurum yöneticisi olur ve kurumun bütün şubelerini yönetir; yeni şubeyi diğer kurum yöneticileri de yönetir.
INSERT INTO organization_admins (organization_id, user_id)
SELECT g.organization_id, m.user_id FROM gym_members m
JOIN gyms g ON g.id = m.gym_id JOIN organizations o ON o.id = g.organization_id JOIN users u ON u.id = m.user_id
WHERE o.name = :'org' AND g.name = :'gym' AND lower(u.email) = lower(:'manager') AND m.role = 'manager'
ON CONFLICT DO NOTHING;
INSERT INTO gym_members (gym_id, user_id, role)
SELECT g.id, a.user_id, 'manager' FROM organization_admins a
JOIN organizations o ON o.id = a.organization_id JOIN gyms g ON g.organization_id = o.id
WHERE o.name = :'org'
ON CONFLICT DO NOTHING;

-- Boş dönerse yöneticinin hesabı yoktur ya da öğrenci olarak kullanılıyordur: hiçbir şey kaydedilmez.
SELECT count(*) > 0 AS ok FROM gym_members m
JOIN gyms g ON g.id = m.gym_id JOIN organizations o ON o.id = g.organization_id JOIN users u ON u.id = m.user_id
WHERE o.name = :'org' AND g.name = :'gym' AND lower(u.email) = lower(:'manager') AND m.role = 'manager' \gset
\if :ok
COMMIT;
\echo Tamam: :gym
\else
ROLLBACK;
\echo HATA: yönetici hesabı bulunamadı ya da öğrenci olarak kullanılıyor, kayıt yapılmadı
\endif
