-- Hocanın "Gördüm" dediği son sağlık formu; öğrencinin en yeni formu bundan farklıysa uyarı gösterilir.
ALTER TABLE relationships ADD COLUMN parq_reviewed_id UUID REFERENCES parq_responses (id) ON DELETE SET NULL;
-- Bildirime dokununca açılacak bağlantı (sağlık formu bildirimleri).
ALTER TABLE notification_outbox ADD COLUMN relationship_id UUID REFERENCES relationships (id) ON DELETE CASCADE;
