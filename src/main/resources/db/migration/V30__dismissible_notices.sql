-- Hoca, hatırlatma ve "yanıtsız kalan" kartlarını kapatabilir; kapatılan bir daha gösterilmez.
ALTER TABLE session_participants ADD COLUMN credit_notice_dismissed_at TIMESTAMPTZ;
ALTER TABLE sessions ADD COLUMN unanswered_dismissed_at TIMESTAMPTZ;
