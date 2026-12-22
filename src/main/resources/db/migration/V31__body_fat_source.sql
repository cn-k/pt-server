-- Yağ oranının nereden geldiği: device = elle girilen (tartı, cihaz), skinfold = 4 bölge deri kıvrımından hesaplanan.
-- Boşsa ölçümde yağ oranı yoktur. Arayüz kaynağı etiket olarak gösterir.
ALTER TABLE body_measurements ADD COLUMN body_fat_source VARCHAR(20) CHECK (body_fat_source IN ('device', 'skinfold'));

-- [jooq ignore start]
-- Eski kayıtlarda kaynak tutulmuyordu: dört bölgenin hepsi doluysa deri kıvrımı, yoksa elle girilmiş sayılır.
UPDATE body_measurements SET body_fat_source = CASE
    WHEN biceps_mm IS NOT NULL AND triceps_mm IS NOT NULL AND subscapular_mm IS NOT NULL AND suprailiac_mm IS NOT NULL THEN 'skinfold'
    ELSE 'device'
END
WHERE body_fat_pct IS NOT NULL;
-- [jooq ignore stop]
