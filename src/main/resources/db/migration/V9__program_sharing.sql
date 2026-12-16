-- Hoca, öğrenciye atadığı programın ayrıntılarını (egzersizler, hedefler, notlar) gösterip göstermeyeceğini seçer.
-- Kapalıyken öğrenci sadece programın ve günlerinin adını görür; çalışma bitince hiçbirini görmez.
ALTER TABLE relationships ADD COLUMN program_shared BOOLEAN NOT NULL DEFAULT false;
