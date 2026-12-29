-- Çalışmanın salona bağı kalkınca, o ana kadar salona sayılmış dersler burada kalır: geçmiş ayların raporu değişmez.
-- Yalnızca sayım içindir; bu derslerin ayrıntısı yöneticiye gösterilmez. Bağ sürerken boştur.
ALTER TABLE session_participants ADD COLUMN gym_id UUID REFERENCES gyms (id);
CREATE INDEX session_participants_gym_idx ON session_participants (gym_id) WHERE gym_id IS NOT NULL;
