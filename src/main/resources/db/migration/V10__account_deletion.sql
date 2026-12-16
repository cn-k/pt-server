-- Hesap silme: kişi kaydı silinmez, anonimleştirilir. Ad soyad hocanın geçmiş dersleri ve paketleri için kalır
-- ("(hesap silindi)" ekiyle); e-posta, telefon, doğum tarihi, cinsiyet ve ölçümler silinir.
ALTER TABLE users ADD COLUMN deleted_at TIMESTAMPTZ;
