-- Egzersizin kendi ölçü türü yerine bu satırda kullanılan tür (ör. süreyle squat). Boşsa egzersizin türü geçerlidir.
ALTER TABLE program_day_exercises ADD COLUMN measure_type VARCHAR(20) CHECK (measure_type IN ('weight_reps', 'reps', 'time'));
ALTER TABLE session_workout_exercises ADD COLUMN measure_type VARCHAR(20) CHECK (measure_type IN ('weight_reps', 'reps', 'time'));
