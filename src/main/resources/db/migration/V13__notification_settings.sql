-- Hocanın bildirim ayarları; kendi derslerindeki hatırlatmalar ve öğrencilerinin paket uyarıları için geçerli.
-- reminder_mode: 'evening' = dersten önceki akşam reminder_evening_hour'da, 'hours' = dersten reminder_hours_before saat önce, 'off' = yok.
-- low_credit_threshold: kalan hak bu sayıya düşünce öğrenciye ve hocaya haber verilir (0 = sadece hak bitince).
ALTER TABLE trainer_settings
    ADD COLUMN reminder_mode          VARCHAR(10) NOT NULL DEFAULT 'evening' CHECK (reminder_mode IN ('evening', 'hours', 'off')),
    ADD COLUMN reminder_evening_hour  INT NOT NULL DEFAULT 22 CHECK (reminder_evening_hour BETWEEN 0 AND 23),
    ADD COLUMN reminder_hours_before  INT NOT NULL DEFAULT 2 CHECK (reminder_hours_before BETWEEN 1 AND 24),
    ADD COLUMN low_credit_threshold   INT NOT NULL DEFAULT 1 CHECK (low_credit_threshold BETWEEN 0 AND 10);
