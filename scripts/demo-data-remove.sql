-- SADECE TEST: scripts/demo-data.sql ile eklenen "Moda (örnek)" şubesini, örnek kişileri ve kayıtlarını siler.
-- Şubeye sonradan eklenen grup dersleri de silinir. Örnek kişilerden başka kimsenin hesabına dokunulmaz.
-- Kullanım: psql "$DATABASE_URL" -f scripts/demo-data-remove.sql
\set ON_ERROR_STOP on
BEGIN;
DO $$ BEGIN
    IF current_database() NOT IN ('pt_db', 'demo') THEN RAISE EXCEPTION 'Test veritabanı değil: %', current_database(); END IF;
END $$;
CREATE TEMP TABLE demo_users ON COMMIT DROP AS SELECT id FROM users WHERE firebase_uid LIKE 'ornek-%';
CREATE TEMP TABLE demo_gyms ON COMMIT DROP AS
    SELECT DISTINCT g.id FROM gyms g JOIN gym_members m ON m.gym_id = g.id JOIN demo_users u ON u.id = m.user_id WHERE g.name = 'Moda (örnek)';
CREATE TEMP TABLE demo_sessions ON COMMIT DROP AS
    SELECT id FROM sessions WHERE trainer_id IN (SELECT id FROM demo_users) OR gym_id IN (SELECT id FROM demo_gyms);
CREATE TEMP TABLE demo_rels ON COMMIT DROP AS
    SELECT id FROM relationships WHERE trainer_id IN (SELECT id FROM demo_users) OR student_id IN (SELECT id FROM demo_users);
DELETE FROM notification_outbox WHERE user_id IN (SELECT id FROM demo_users) OR session_id IN (SELECT id FROM demo_sessions);
DELETE FROM package_ledger WHERE package_id IN (SELECT id FROM packages WHERE relationship_id IN (SELECT id FROM demo_rels));
DELETE FROM session_participants WHERE session_id IN (SELECT id FROM demo_sessions) OR student_id IN (SELECT id FROM demo_users);
DELETE FROM sessions WHERE id IN (SELECT id FROM demo_sessions);
DELETE FROM class_series WHERE gym_id IN (SELECT id FROM demo_gyms);
DELETE FROM packages WHERE relationship_id IN (SELECT id FROM demo_rels);
DELETE FROM relationships WHERE id IN (SELECT id FROM demo_rels);
DELETE FROM gym_invite_branches WHERE gym_id IN (SELECT id FROM demo_gyms);
DELETE FROM gym_invites WHERE gym_id IN (SELECT id FROM demo_gyms);
DELETE FROM gym_students WHERE gym_id IN (SELECT id FROM demo_gyms) OR student_id IN (SELECT id FROM demo_users);
DELETE FROM gym_members WHERE gym_id IN (SELECT id FROM demo_gyms) OR user_id IN (SELECT id FROM demo_users);
DELETE FROM gyms WHERE id IN (SELECT id FROM demo_gyms);
DELETE FROM users WHERE id IN (SELECT id FROM demo_users);
COMMIT;
