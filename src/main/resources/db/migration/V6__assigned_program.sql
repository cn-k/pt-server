-- Hocanın öğrenciye atadığı program. Derse antrenman eklerken bu program önce gösterilir.
-- Program arşivlenirse atama görünmez (API null döner); bağlantı başına en fazla bir program.
ALTER TABLE relationships ADD COLUMN assigned_program_id UUID REFERENCES programs (id);
