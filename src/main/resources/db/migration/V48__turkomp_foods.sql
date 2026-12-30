-- USDA'da birebir karşılığı olmayan Türk gıdaları. Kaynak: TürKomp, Ulusal Gıda Kompozisyon Veri Tabanı, versiyon 1.0, https://turkomp.tarimorman.gov.tr/
-- Ticari yazılımda kullanım ücretli sözleşme gerektirir. İzin netleşmeden canlıya çıkılacaksa bu dosya çıkarılır; V47 kendi başına çalışır.
-- scripts/foods/build.py turkomp ile üretildi.
-- [jooq ignore start]
UPDATE foods SET kcal = 309.0, protein_g = 16.0, carb_g = 8.2, fat_g = 23.6, source = 'turkomp', source_ref = 'TürKomp 8: Peynir, beyaz, tam yağlı (yağ, kuru maddede > % 45)' WHERE id = 'cd2c028d-6619-58f6-9533-5ba04784ec0b'; -- Beyaz peynir
UPDATE foods SET kcal = 353.0, protein_g = 27.0, carb_g = 2.6, fat_g = 26.1, source = 'turkomp', source_ref = 'TürKomp 11: Peynir, kaşar, olgunlaştırılmamış (taze)' WHERE id = 'bf2a074d-a063-5724-98a9-441e0eb1f8fe'; -- Kaşar peyniri
UPDATE foods SET kcal = 135.0, protein_g = 1.9, carb_g = 2.2, fat_g = 12.4, source = 'turkomp', source_ref = 'TürKomp 388: Zeytin, siyah, salamura' WHERE id = '4a3fe0cc-ca21-59bc-8e86-1c2c08df4ca0'; -- Siyah zeytin
UPDATE foods SET kcal = 243.0, protein_g = 1.1, carb_g = 59.4, fat_g = 0.0, source = 'turkomp', source_ref = 'TürKomp 528: Pekmez, üzüm, Çal, Denizli' WHERE id = '44017aab-c8a3-52f4-81f7-0716d27ebed0'; -- Pekmez
UPDATE foods SET kcal = 224.0, protein_g = 5.8, carb_g = 48.3, fat_g = 0.1, source = 'turkomp', source_ref = 'TürKomp 677: Bazlama' WHERE id = 'da68c59b-29cd-5ad3-b377-ffed27cb5d43'; -- Pide / bazlama
UPDATE foods SET kcal = 284.0, protein_g = 7.0, carb_g = 57.5, fat_g = 2.2, source = 'turkomp', source_ref = 'TürKomp 678: Lavaş' WHERE id = '25d63cc2-f742-5320-8c70-33cb269dabf1'; -- Lavaş
UPDATE foods SET kcal = 368.0, protein_g = 12.1, carb_g = 38.4, fat_g = 16.5, source = 'turkomp', source_ref = 'TürKomp 623: Simit, İzmir' WHERE id = '55a851da-c122-5a83-b856-47501ed1202c'; -- Simit
UPDATE foods SET kcal = 333.0, protein_g = 22.3, carb_g = 0.0, fat_g = 27.1, source = 'turkomp', source_ref = 'TürKomp 615: Döner, et, pişmiş, Bursa' WHERE id = '250a28a8-55fb-5940-95d5-57ea1965e3e2'; -- Et döner
UPDATE foods SET kcal = 395.0, protein_g = 15.8, carb_g = 2.1, fat_g = 35.1, source = 'turkomp', source_ref = 'TürKomp 741: Isıl işlem görmüş sucuk, dana' WHERE id = '7e985b97-f31c-541a-ba79-53ebad592456'; -- Sucuk
UPDATE foods SET kcal = 174.0, protein_g = 11.2, carb_g = 2.9, fat_g = 11.7, source = 'turkomp', source_ref = 'TürKomp 765: Emülsifiye Et  ürünü, sosis,  dana' WHERE id = '7d66b8c1-fa2f-512f-9fd5-668eb738e5f9'; -- Sosis (dana)
UPDATE foods SET kcal = 252.0, protein_g = 28.6, carb_g = 6.5, fat_g = 12.0, source = 'turkomp', source_ref = 'TürKomp 474: Kayseri pastırması' WHERE id = 'ec481edc-670f-577d-8995-f3889cf637a4'; -- Pastırma

INSERT INTO foods (id, name, category, kcal, protein_g, carb_g, fat_g, source, source_ref) VALUES
    ('28833a5d-b5d2-5d91-9db0-c46f66fc8411', 'Eski kaşar', 'Kahvaltılık', 381.0, 26.0, 3.1, 29.4, 'turkomp', 'TürKomp 12: Peynir, kaşar, olgunlaştırılmış (eski)'),
    ('85df1a7c-6f03-5052-9bcf-0c4bd328ecc5', 'Tulum peyniri', 'Kahvaltılık', 329.0, 19.1, 8.6, 24.2, 'turkomp', 'TürKomp 566: Peynir, tulum, İzmir'),
    ('e2d411aa-cee1-54aa-97ae-314e96d1bae4', 'Çökelek', 'Kahvaltılık', 177.0, 26.9, 1.0, 7.3, 'turkomp', 'TürKomp 552: Çökelek, Çorum'),
    ('fcd28d9f-fc2f-5430-979d-fb1b5aede77d', 'Kakaolu fındık kreması', 'Kahvaltılık', 532.0, 4.5, 55.5, 30.9, 'turkomp', 'TürKomp 607: Fındık kreması, kakaolu'),
    ('118b5fc3-68e8-5192-9f0d-2149496388e1', 'Ramazan pidesi', 'Ekmek', 258.0, 7.6, 51.4, 1.5, 'turkomp', 'TürKomp 581: Ramazan pidesi'),
    ('034cf97b-b296-5db6-ba59-3bf0204ab4d5', 'Kepekli ekmek', 'Ekmek', 246.0, 10.5, 38.6, 3.4, 'turkomp', 'TürKomp 127: Ekmek, kepekli'),
    ('95446c39-8214-54c5-b7f1-3110726b8de9', 'Çavdar ekmeği', 'Ekmek', 254.0, 10.0, 44.5, 2.8, 'turkomp', 'TürKomp 124: Ekmek, çavdar'),
    ('58a1dcfd-cbe8-5794-b023-d74c14a0a893', 'Galeta', 'Ekmek', 390.0, 10.2, 74.9, 4.8, 'turkomp', 'TürKomp 665: Galeta, sade'),
    ('04603899-59d9-5358-ba1e-6135b6579897', 'Cağ kebabı', 'Et ve tavuk', 302.0, 21.1, 0.0, 24.2, 'turkomp', 'TürKomp 612: Oltu cağ kebabı (döner, et, pişmiş)'),
    ('66883b80-d45b-51b8-8549-cc76fe7a0342', 'Kavurma', 'Et ve tavuk', 463.0, 29.7, 0.0, 38.3, 'turkomp', 'TürKomp 617: Kavurma, et, Erzurum'),
    ('ab8895fd-49b3-5d09-9a72-5352220059b5', 'Çipura (çiğ ağırlık)', 'Balık', 130.0, 19.1, 0.0, 6.0, 'turkomp', 'TürKomp 511: Çipura, yetiştirme'),
    ('248d5fcc-2f0c-5d69-97a1-a75f35994397', 'Leblebi', 'Kuruyemiş', 402.0, 21.4, 55.2, 8.3, 'turkomp', 'TürKomp 583: Denizli leblebisi'),
    ('13de1e98-7c27-5922-9d30-12fcf547ff6a', 'Nar ekşisi', 'Yağ ve sos', 311.0, 0.0, 77.5, 0.0, 'turkomp', 'TürKomp 473: Nar ekşisi, Mersin'),
    ('38db69a8-d1ac-54cd-9c2e-02e9a239f561', 'Fıstıklı baklava', 'Tatlı ve atıştırmalık', 422.0, 5.1, 44.5, 22.5, 'turkomp', 'TürKomp 463: Baklava, fıstıklı, İstanbul'),
    ('1831ee33-61d6-5b4e-811d-9df889347cc4', 'Lokum (sade)', 'Tatlı ve atıştırmalık', 359.0, 0.1, 89.3, 0.2, 'turkomp', 'TürKomp 644: Lokum, sade, İstanbul'),
    ('145884d8-0236-54b2-9fce-5c251bd9e78b', 'Kazandibi', 'Tatlı ve atıştırmalık', 165.0, 4.7, 24.1, 5.3, 'turkomp', 'TürKomp 635: Kazandibi, İstanbul'),
    ('bcf5e959-5a2a-5315-8db5-7b91bf619eb1', 'Keşkül', 'Tatlı ve atıştırmalık', 141.0, 2.5, 19.5, 5.7, 'turkomp', 'TürKomp 632: Keşkül, İstanbul'),
    ('b169a395-4b42-579e-baba-268291027718', 'Muhallebi', 'Tatlı ve atıştırmalık', 143.0, 3.5, 18.5, 5.6, 'turkomp', 'TürKomp 629: Muhallebi, İstanbul'),
    ('4e827045-e8e6-559d-a7a8-3f36627a7205', 'Aşure', 'Tatlı ve atıştırmalık', 87.0, 2.2, 15.2, 0.4, 'turkomp', 'TürKomp 609: Aşure, İstanbul'),
    ('47c8174b-ea6d-582c-b6d6-0b120dcced95', 'Maraş dondurması', 'Tatlı ve atıştırmalık', 176.0, 4.8, 31.8, 3.3, 'turkomp', 'TürKomp 587: Maraş dondurması'),
    ('cf426cd8-1598-5e26-b390-a79dfa9744bb', 'Üzüm pestili', 'Tatlı ve atıştırmalık', 353.0, 1.3, 84.5, 0.3, 'turkomp', 'TürKomp 536: Pestil, üzüm, Gaziantep'),
    ('b2f7785f-31d0-52eb-a76f-92eb1b84cbf4', 'Pişmaniye', 'Tatlı ve atıştırmalık', 454.0, 3.5, 82.4, 12.3, 'turkomp', 'TürKomp 496: İzmit pişmaniyesi'),
    ('4a46d284-0fd3-5ea3-beee-3a3d1a990a90', 'Petit beurre bisküvi', 'Tatlı ve atıştırmalık', 432.0, 5.6, 74.5, 11.6, 'turkomp', 'TürKomp 115: Bisküvi, tatlı (petit beure)'),
    ('17e6555d-a75b-5ab6-b31e-d3a929584a70', 'Boza', 'İçecek', 74.0, 0.6, 15.6, 0.6, 'turkomp', 'TürKomp 465: Boza, İstanbul'),
    ('48ba74fb-e992-5749-ab17-76e3515af388', 'Şalgam suyu', 'İçecek', 5.0, 0.0, 1.1, 0.0, 'turkomp', 'TürKomp 481: Tarsus şalgamı, Mersin');

INSERT INTO food_portions (id, food_id, label, grams, position) VALUES
    ('fac529a1-47be-5901-bf9e-9a1d39d2cd0c', '28833a5d-b5d2-5d91-9db0-c46f66fc8411', '1 dilim', 20, 0),
    ('433ee512-2084-54b3-8c80-664e51ec3769', '85df1a7c-6f03-5052-9bcf-0c4bd328ecc5', '1 dilim', 30, 0),
    ('a79fee6f-7077-5757-87a0-7c70d6b903b6', 'e2d411aa-cee1-54aa-97ae-314e96d1bae4', '1 yemek kaşığı', 15, 0),
    ('49389d5c-0935-5b9f-b726-d0159c2576d1', 'fcd28d9f-fc2f-5430-979d-fb1b5aede77d', '1 yemek kaşığı', 20, 0),
    ('d025e54e-75d2-5b98-9f8a-a8fa8cc67673', '118b5fc3-68e8-5192-9f0d-2149496388e1', '1 dilim', 60, 0),
    ('3cdd39d3-581f-589a-a585-33a17bfe10e7', '034cf97b-b296-5db6-ba59-3bf0204ab4d5', '1 dilim', 30, 0),
    ('8b496c76-274b-5f4f-9460-78dcd4cf5a75', '95446c39-8214-54c5-b7f1-3110726b8de9', '1 dilim', 30, 0),
    ('30a422a2-c6a8-5e0d-b9e5-aca9871e71f5', '58a1dcfd-cbe8-5794-b023-d74c14a0a893', '5 adet', 30, 0),
    ('9c09c04b-28f1-5aed-8309-6691e04e00e3', '04603899-59d9-5358-ba1e-6135b6579897', '1 şiş', 70, 0),
    ('252b0ca3-884c-5ef9-be13-09c7be676b0d', '66883b80-d45b-51b8-8549-cc76fe7a0342', '1 porsiyon', 100, 0),
    ('b61c5e05-4abd-57e0-8a62-3ca9d617c8e0', 'ab8895fd-49b3-5d09-9a72-5352220059b5', '1 porsiyon', 150, 0),
    ('96c5d876-7b99-5c7c-9fe1-a8b7adf94729', '248d5fcc-2f0c-5d69-97a1-a75f35994397', '1 avuç', 30, 0),
    ('2d297404-6e7e-5273-8f25-4333b4c78481', '13de1e98-7c27-5922-9d30-12fcf547ff6a', '1 yemek kaşığı', 15, 0),
    ('3f0993dd-ea92-50ab-bcf5-42fd866e68e4', '38db69a8-d1ac-54cd-9c2e-02e9a239f561', '1 dilim', 45, 0),
    ('02c53a07-a664-5565-9d55-450d8b9eedf6', '1831ee33-61d6-5b4e-811d-9df889347cc4', '1 adet', 12, 0),
    ('e48ec65e-5336-5a71-8c63-fff7b423d9cc', '145884d8-0236-54b2-9fce-5c251bd9e78b', '1 porsiyon', 150, 0),
    ('2b7c242a-94af-5c6b-ae17-611d2d32604b', 'bcf5e959-5a2a-5315-8db5-7b91bf619eb1', '1 kase', 180, 0),
    ('422b15e1-678f-5dd1-88ae-215bb05f5a03', 'b169a395-4b42-579e-baba-268291027718', '1 kase', 180, 0),
    ('9a580984-96d9-5cc9-acfb-2edfaed55528', '4e827045-e8e6-559d-a7a8-3f36627a7205', '1 kase', 200, 0),
    ('f7bad612-1791-5fbf-bd7a-5154a67bca7a', '47c8174b-ea6d-582c-b6d6-0b120dcced95', '1 top', 60, 0),
    ('afee9022-1243-5cc7-87dd-09263f10832f', 'cf426cd8-1598-5e26-b390-a79dfa9744bb', '1 parça', 20, 0),
    ('f04bbe75-789d-5575-bc2c-86707c099f5e', 'b2f7785f-31d0-52eb-a76f-92eb1b84cbf4', '1 adet', 20, 0),
    ('fdd46a79-d687-5afd-9dca-08cd7feba782', '4a46d284-0fd3-5ea3-beee-3a3d1a990a90', '1 adet', 5, 0),
    ('c3644cba-6c26-5cbe-b525-70aed113466c', '17e6555d-a75b-5ab6-b31e-d3a929584a70', '1 su bardağı', 200, 0),
    ('9583f7e3-b23b-5517-b94d-81d7f02cded9', '48ba74fb-e992-5749-ab17-76e3515af388', '1 su bardağı', 200, 0);
-- [jooq ignore stop]
