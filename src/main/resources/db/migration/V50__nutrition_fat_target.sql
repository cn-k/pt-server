-- Yağ hedefi. Karbonhidrat saklanmaz: kalori, protein ve yağdan kalan kaloridir.
ALTER TABLE nutrition_targets ADD COLUMN fat_g INT;

-- [jooq ignore start]
-- Eski hedeflerde kalorinin %30'u; protein yer bırakmıyorsa kalanı kadar.
UPDATE nutrition_targets SET fat_g = GREATEST(0, LEAST(ROUND(kcal * 0.30 / 9), FLOOR((kcal - 4 * protein_g) / 9.0)))::int;
-- [jooq ignore stop]

ALTER TABLE nutrition_targets ALTER COLUMN fat_g SET NOT NULL;
ALTER TABLE nutrition_targets ADD CONSTRAINT nutrition_targets_fat_check CHECK (fat_g >= 0);
