-- Onaylanmış dersin karşı tarafın onayını bekleyen yeni saati. Onaylanana kadar starts_at geçerlidir.
ALTER TABLE sessions ADD COLUMN proposed_starts_at TIMESTAMPTZ;
ALTER TABLE sessions ADD COLUMN proposed_by UUID REFERENCES users (id);
