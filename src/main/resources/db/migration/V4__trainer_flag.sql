-- Hoca özelliği: yetki değil, hoca ekranlarının ilk günden açılması için kullanıcının tercihi.
-- Yetki yine ilişkiden (relationships.trainer_id) belirlenir.
ALTER TABLE users ADD COLUMN is_trainer BOOLEAN NOT NULL DEFAULT false;

-- Mevcut hocalar özelliği açık başlasın.
-- [jooq ignore start]
UPDATE users SET is_trainer = true
WHERE id IN (SELECT trainer_id FROM relationships WHERE status <> 'rejected');
-- [jooq ignore stop]
