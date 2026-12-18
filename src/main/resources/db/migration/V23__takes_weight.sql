-- Tekrar ya da süreyle ölçülen hareketlere de isteğe bağlı ek ağırlık girilebilir (ağırlıklı barfiks, plank...).
ALTER TABLE exercises ADD COLUMN takes_weight BOOLEAN NOT NULL DEFAULT TRUE;

-- [jooq ignore start]
-- Kardiyo ve adı "vücut ağırlığı" olan hazır hareketlerde ağırlık alanı yok.
UPDATE exercises SET takes_weight = FALSE
WHERE owner_id IS NULL AND name IN ('Koşu Bandı', 'Bisiklet', 'Mountain Climber', 'Jumping Jack', 'İp Atlama',
    'Battle Rope', 'Kürek Makinesi', 'Eliptik', 'Stair Climber', 'Bodyweight Squat');
-- [jooq ignore stop]
