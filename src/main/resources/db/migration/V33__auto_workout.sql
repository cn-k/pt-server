-- Hoca, öğrencinin derslerine atanmış programdan sıradaki antrenmanın dersten ~24 saat önce kendiliğinden eklenmesini açabilir.
-- Varsayılan kapalı: antrenmanı elle planlayan hocaya sürpriz olmasın.
ALTER TABLE relationships ADD COLUMN auto_workout BOOLEAN NOT NULL DEFAULT false;

-- Antrenman programdan otomatik eklendiyse true; hoca değiştirince ya da yeniden eklenince false olur.
ALTER TABLE session_workouts ADD COLUMN auto_assigned BOOLEAN NOT NULL DEFAULT false;
