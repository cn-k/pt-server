-- Açık dersin isteğe bağlı açıklaması; şubenin üyeleri görür. Diğer derslerde boştur.
ALTER TABLE sessions ADD COLUMN description VARCHAR(1000);
