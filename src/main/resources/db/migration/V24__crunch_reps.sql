-- Hazır "Crunch" yanlışlıkla süreli eklenmişti; tekrarla ölçülür.
-- [jooq ignore start]
UPDATE exercises SET measure_type = 'reps' WHERE owner_id IS NULL AND name = 'Crunch';
-- [jooq ignore stop]
