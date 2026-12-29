-- SADECE TEST: bir kuruma "Moda (örnek)" şubesini uydurma hoca, üye, ders ve paketlerle açar (son 8 hafta ve sonrası).
-- Örnek kişiler giriş yapamaz; var olan kayıtlara dokunulmaz. Kaldırmak için: scripts/demo-data-remove.sql
-- Kullanım: psql "$DATABASE_URL" -v org="Test Spor" -f scripts/demo-data.sql
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL TIME ZONE 'Europe/Istanbul';
SELECT set_config('demo.org', :'org', true) \g /dev/null
DO $$
DECLARE
    trainer_names text[] := ARRAY['Selin Aksoy','Emre Yıldız','Deniz Korkmaz','Burak Şahin','Ceren Polat','Onur Çetin',
        'İrem Güneş','Kaan Doğan','Melis Arslan','Tolga Kılıç','Zeynep Erdem','Barış Öztürk'];
    student_names text[] := ARRAY['Ahmet Kaya','Aslı Demir','Berk Aydın','Buse Çelik','Can Yavuz','Defne Koç','Doruk Şen','Ebru Tekin',
        'Eda Uçar','Efe Bulut','Elif Taş','Emir Acar','Esra Duman','Furkan Işık','Gamze Avcı','Gökhan Er','Hande Sezer','İlker Bayram',
        'İpek Çınar','Kerem Toprak','Leyla Özkan','Mert Güler','Merve Şimşek','Murat Bozkurt','Naz Karaca','Nehir Uslu','Oğuz Keskin',
        'Özge Turan','Pelin Aslan','Rüya Ateş','Sarp Yalçın','Seda Kurt','Serkan Özer','Simge Albayrak','Tuna Parlak','Tuğçe Sarı',
        'Umut Ekinci','Yağmur Oral','Yiğit Soylu','Zehra Bilgin'];
    class_names text[] := ARRAY['Yoga','Pilates','Spinning','HIIT','Zumba','Fonksiyonel antrenman','Esneme'];
    trainers uuid[] := '{}'; students uuid[] := '{}'; members uuid[];
    org_id uuid; manager uuid; gym uuid := gen_random_uuid();
    u uuid; rel uuid; ses uuid; series uuid; pkg uuid;
    joined timestamptz; at timestamptz; monday date := date_trunc('week', now())::date;
    i int; w int; d int; slot int; t int; n int; seats int; cap int; r float; st text; own text; is_private boolean;
BEGIN
    IF current_database() NOT IN ('pt_db', 'demo') THEN RAISE EXCEPTION 'Test veritabanı değil: %', current_database(); END IF;
    SELECT id INTO org_id FROM organizations WHERE name = current_setting('demo.org');
    SELECT m.user_id INTO manager FROM gym_members m JOIN gyms g ON g.id = m.gym_id
        WHERE g.organization_id = org_id AND m.role = 'manager' ORDER BY m.created_at LIMIT 1;
    IF manager IS NULL THEN RAISE EXCEPTION 'Kurum ya da yöneticisi bulunamadı'; END IF;
    IF EXISTS (SELECT 1 FROM users WHERE firebase_uid LIKE 'ornek-%') THEN RAISE EXCEPTION 'Örnek veri zaten var'; END IF;
    PERFORM setseed(0.42);

    INSERT INTO gyms (id, organization_id, name) VALUES (gym, org_id, 'Moda (örnek)');
    INSERT INTO gym_members (gym_id, user_id, role) VALUES (gym, manager, 'manager');
    INSERT INTO gym_members (gym_id, user_id, role)
    SELECT gym, a.user_id, 'manager' FROM organization_admins a WHERE a.organization_id = org_id ON CONFLICT DO NOTHING;

    FOR i IN 1..array_length(trainer_names, 1) LOOP
        u := gen_random_uuid(); trainers := trainers || u;
        INSERT INTO users (id, firebase_uid, email, display_name, is_trainer, email_verified)
            VALUES (u, 'ornek-hoca-' || i, 'ornek-hoca' || i || '@fitle.invalid', trainer_names[i], true, true);
        -- Hocaların yarısının paketlerini salon satar.
        INSERT INTO gym_members (gym_id, user_id, role, packages_by) VALUES (gym, u, 'trainer', CASE WHEN i % 2 = 0 THEN 'gym' END);
    END LOOP;

    FOR i IN 1..array_length(student_names, 1) LOOP
        u := gen_random_uuid(); students := students || u;
        -- Üyelerin üçte ikisi eski, kalanı son haftalarda katıldı.
        joined := now() - make_interval(days => CASE WHEN i % 3 = 0 THEN 2 + i ELSE 58 + i END);
        INSERT INTO users (id, firebase_uid, email, display_name, phone, email_verified, created_at)
            VALUES (u, 'ornek-uye-' || i, 'ornek-uye' || i || '@fitle.invalid', student_names[i], '0555 000 00 ' || lpad(i::text, 2, '0'), true, joined);
        INSERT INTO gym_students (gym_id, student_id, joined_at) VALUES (gym, u, joined);
        CONTINUE WHEN i % 13 = 0; -- hocası olmayan, yalnızca grup dersine gelen üyeler

        t := (i - 1) % 12 + 1; slot := (i - 1) / 12;
        is_private := i % 11 = 0;
        rel := gen_random_uuid();
        INSERT INTO relationships (id, trainer_id, student_id, status, initiated_by, created_at, started_at, gym_id, gym_shared_from, gym_private)
            VALUES (rel, trainers[t], u, 'active', trainers[t], joined, joined,
                CASE WHEN is_private THEN NULL ELSE gym END, CASE WHEN is_private THEN NULL ELSE joined END, is_private);
        n := 0; pkg := NULL;
        FOR w IN -8..2 LOOP
            FOREACH d IN ARRAY ARRAY[(t + slot) % 6, (t + slot + 3) % 6] LOOP
                at := (monday + w * 7 + d) + make_interval(hours => 9 + slot * 2);
                CONTINUE WHEN at < joined OR (i % 9 = 0 AND at > now() - interval '20 days'); -- bir süredir gelmeyenler
                CONTINUE WHEN i % 7 = 0 AND n >= 10; -- paketi bitince yenilemeyenler
                r := random();
                st := CASE WHEN r < 0.08 THEN 'cancelled' WHEN at + interval '1 hour' > now() THEN 'scheduled'
                           WHEN r < 0.14 THEN 'no_show' ELSE 'completed' END;
                IF st <> 'cancelled' THEN
                    IF n % 10 = 0 THEN
                        pkg := gen_random_uuid();
                        INSERT INTO packages (id, relationship_id, total_credits, status, created_at, price, paid_at, gym_id, created_by)
                            VALUES (pkg, rel, 10, 'active', least(at, now()), 9000 + 500 * (t % 4), CASE WHEN i % 5 = 0 AND n > 0 THEN NULL ELSE least(at, now()) END,
                                CASE WHEN t % 2 = 0 AND NOT is_private THEN gym END, CASE WHEN t % 2 = 0 AND NOT is_private THEN manager ELSE trainers[t] END);
                        INSERT INTO package_ledger (id, package_id, kind, amount, created_at, created_by)
                            SELECT gen_random_uuid(), id, 'paid', 0, paid_at, created_by FROM packages WHERE id = pkg AND paid_at IS NOT NULL;
                    END IF;
                    n := n + 1;
                END IF;
                ses := gen_random_uuid();
                INSERT INTO sessions (id, trainer_id, starts_at, ends_at, status, location_type, requested_by, cancelled_by, created_at)
                    VALUES (ses, trainers[t], at, at + interval '1 hour', st, 'gym', trainers[t],
                        CASE WHEN st = 'cancelled' THEN u END, least(at, now()));
                INSERT INTO session_participants (session_id, student_id, relationship_id, status, package_id, credit_state)
                    VALUES (ses, u, rel,
                        CASE st WHEN 'completed' THEN 'attended' WHEN 'scheduled' THEN 'confirmed' ELSE st END,
                        CASE WHEN st <> 'cancelled' THEN pkg END,
                        CASE st WHEN 'completed' THEN 'consumed' WHEN 'scheduled' THEN 'reserved' WHEN 'no_show' THEN 'burned' ELSE 'none' END);
            END LOOP;
        END LOOP;
    END LOOP;

    -- Haftanın her günü bir grup dersi; seriler süresiz, sunucu ileriye üretmeyi sürdürür.
    FOR d IN 0..6 LOOP
        t := d + 1; cap := 8 + (d % 3) * 4; series := gen_random_uuid();
        INSERT INTO class_series (id, gym_id, trainer_id, title, description, capacity, local_start_time, duration_minutes, starts_on, generated_until, status, created_by)
            VALUES (series, gym, trainers[t], class_names[t], 'Her seviyeye uygun. Havlu ve su getirin.', cap, '19:00', 60,
                monday - 56 + d, monday + 77 + d, 'active', manager);
        FOR w IN -8..11 LOOP
            at := (monday + w * 7 + d) + interval '19 hours'; ses := gen_random_uuid();
            st := CASE WHEN at + interval '1 hour' > now() THEN 'scheduled' WHEN random() < 0.08 THEN 'cancelled' ELSE 'completed' END;
            INSERT INTO sessions (id, trainer_id, gym_id, starts_at, ends_at, original_starts_at, status, location_type, requested_by, title, description, capacity, credit_mode, class_series_id, cancelled_by)
                VALUES (ses, trainers[t], gym, at, at + interval '1 hour', at, st, 'gym', manager, class_names[t],
                    'Her seviyeye uygun. Havlu ve su getirin.', cap, 'included', series, CASE WHEN st = 'cancelled' THEN manager END);
            seats := CASE WHEN w <= 0 THEN (cap * (0.45 + random() * 0.55))::int WHEN w = 1 THEN 3 ELSE 0 END;
            SELECT array_agg(x.student_id) INTO members FROM (
                SELECT s.student_id FROM gym_students s
                WHERE s.gym_id = gym AND s.joined_at < at
                  AND (array_position(students, s.student_id) % 9 <> 0 OR at < now() - interval '20 days')
                ORDER BY random() LIMIT seats) x;
            FOREACH u IN ARRAY coalesce(members, '{}') LOOP
                own := CASE st WHEN 'cancelled' THEN 'cancelled' WHEN 'scheduled' THEN 'confirmed'
                            ELSE CASE WHEN random() < 0.1 THEN 'no_show' ELSE 'attended' END END;
                INSERT INTO session_participants (session_id, student_id, status) VALUES (ses, u, own);
            END LOOP;
        END LOOP;
    END LOOP;
END $$;
COMMIT;
