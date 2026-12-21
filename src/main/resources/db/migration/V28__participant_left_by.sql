-- Gruptan kimin çıktığı: hoca çıkardıysa öğrenci "hocan seni çıkardı", kendisi ayrıldıysa "katılmıyorsun" görür.
ALTER TABLE session_participants ADD COLUMN cancelled_by UUID REFERENCES users (id);
