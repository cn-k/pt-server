-- Firebase token'ındaki email_verified; her istekte güncellenir. E-postayla davet sadece doğrulanmış adrese gider.
ALTER TABLE users ADD COLUMN email_verified BOOLEAN NOT NULL DEFAULT FALSE;
