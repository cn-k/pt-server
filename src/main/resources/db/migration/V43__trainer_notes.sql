-- Hocanın öğrencisi için tuttuğu tek not; yalnızca hoca görür. Başka yanıtlara karışmasın diye relationships'te değil.
CREATE TABLE trainer_notes (
    relationship_id UUID PRIMARY KEY REFERENCES relationships (id),
    body            VARCHAR(2000) NOT NULL,
    updated_at      TIMESTAMPTZ   NOT NULL
);
