-- Program atama geçmişi. ended_at boş olan kayıt güncel programdır; biten kayıtta programın o günkü hali saklanır.
CREATE TABLE program_assignments (
    id               UUID PRIMARY KEY,
    relationship_id  UUID NOT NULL REFERENCES relationships (id) ON DELETE CASCADE,
    program_id       UUID NOT NULL REFERENCES programs (id) ON DELETE CASCADE,
    assigned_at      TIMESTAMPTZ NOT NULL,
    ended_at         TIMESTAMPTZ,
    name             VARCHAR(200),
    snapshot         TEXT
);
CREATE INDEX program_assignments_relationship ON program_assignments (relationship_id);

-- [jooq ignore start]
CREATE UNIQUE INDEX program_assignments_open ON program_assignments (relationship_id) WHERE ended_at IS NULL;

-- Gerçek atanma tarihi bilinmiyor: güncellemenin yapıldığı gün yazılır.
INSERT INTO program_assignments (id, relationship_id, program_id, assigned_at)
SELECT gen_random_uuid(), r.id, p.id, now()
FROM relationships r JOIN programs p ON p.id = r.assigned_program_id
WHERE r.status = 'active' AND NOT p.archived;
-- [jooq ignore stop]
