-- Ödeme alındı / geri alındı işaretleri de paket hareketidir: kimin, ne zaman yaptığı kaybolmaz. Hakka etkisi yoktur (amount 0).
-- [jooq ignore start]
ALTER TABLE package_ledger DROP CONSTRAINT package_ledger_kind_check;
ALTER TABLE package_ledger ADD CONSTRAINT package_ledger_kind_check
    CHECK (kind IN ('reserve', 'consume', 'release', 'burn', 'adjust', 'paid', 'unpaid'));

-- Bugüne kadar alınmış ödemelerin tarihi bellidir, işaretleyeni kayıtlı değildir.
INSERT INTO package_ledger (id, package_id, kind, amount, created_at)
SELECT gen_random_uuid(), id, 'paid', 0, paid_at FROM packages WHERE paid_at IS NOT NULL;
-- [jooq ignore stop]
