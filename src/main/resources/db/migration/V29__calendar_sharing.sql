-- Hoca, öğrencinin kendi dolu/boş saatlerini görmesine izin verebilir (ders ayrıntısı paylaşılmaz).
ALTER TABLE relationships ADD COLUMN calendar_shared BOOLEAN NOT NULL DEFAULT false;
