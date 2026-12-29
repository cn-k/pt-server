-- Hoca ve öğrenci aynı şubedeyse çalışmaları o şubenin yöneticisine görünür (dersler, paket, ücret).
-- gym_shared_from: bu andan önceki dersler görünmez. gym_private: hoca "Özel öğrencim" dedi, hiçbir şubeye bağlanmaz.
ALTER TABLE relationships ADD COLUMN gym_id UUID REFERENCES gyms (id);
ALTER TABLE relationships ADD COLUMN gym_shared_from TIMESTAMPTZ;
ALTER TABLE relationships ADD COLUMN gym_private BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE relationships ADD CONSTRAINT relationships_gym_fields
    CHECK ((gym_id IS NULL) = (gym_shared_from IS NULL) AND NOT (gym_private AND gym_id IS NOT NULL));
CREATE INDEX relationships_gym_idx ON relationships (gym_id);

-- [jooq ignore start]
UPDATE relationships r SET gym_id = x.gym_id, gym_shared_from = now()
FROM (
    SELECT DISTINCT ON (r2.id) r2.id, g.id AS gym_id
    FROM relationships r2
    JOIN gym_members m ON m.user_id = r2.trainer_id AND m.role = 'trainer'
    JOIN gym_students s ON s.student_id = r2.student_id AND s.gym_id = m.gym_id
    JOIN gyms g ON g.id = m.gym_id
    WHERE r2.status = 'active'
    ORDER BY r2.id, g.name, g.id
) x
WHERE x.id = r.id;
-- [jooq ignore stop]
