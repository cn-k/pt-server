-- Kişisel antrenmanın takvimde kapladığı süre; önceden eklenenler 1 saat sayılır.
ALTER TABLE personal_workouts
    ADD COLUMN duration_minutes INT NOT NULL DEFAULT 60 CHECK (duration_minutes BETWEEN 5 AND 600);
