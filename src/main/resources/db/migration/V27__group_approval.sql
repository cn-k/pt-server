-- Grup dersinde artık her öğrenci onay veriyor; "bildirim zamanı" istisnasına gerek kalmadı.
ALTER TABLE sessions DROP COLUMN group_notice_at;
