-- Paket ödemesinin alındığı an; null = ödeme alınmadı. Sadece kayıt, hak hesabını etkilemez.
ALTER TABLE packages ADD COLUMN paid_at TIMESTAMPTZ;
