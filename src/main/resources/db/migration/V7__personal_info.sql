-- Kişisel bilgiler: kullanıcı kendi Profil'inden girer, hepsi isteğe bağlı.
-- Karşı taraf bunları sadece aralarında aktif bir bağlantı varken görür.
ALTER TABLE users ADD COLUMN birth_date DATE;
ALTER TABLE users ADD COLUMN gender VARCHAR(10) CHECK (gender IN ('female', 'male', 'other'));
ALTER TABLE users ADD COLUMN phone VARCHAR(20);
