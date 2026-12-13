"""Emit a serialized, transactional psql migration stream from db/."""
from pathlib import Path
import hashlib
import re
import sys

def migrations():
    paths = sorted(Path("db").rglob("*.sql"), key=lambda p: p.name)
    seen = set()
    for path in paths:
        if not re.fullmatch(r"[0-9]{3}_[a-z0-9_]+\.sql", path.name):
            sys.exit(f"Invalid migration name {path}")
        version = int(path.name[:3])
        if version in seen:
            sys.exit(f"Duplicate migration version {version}")
        seen.add(version)
        yield version, path.name, path.read_bytes()

items = list(migrations())
print("""BEGIN;
SELECT pg_advisory_xact_lock(603771);
CREATE TABLE IF NOT EXISTS public.bank_migrations (
    version integer PRIMARY KEY, name text NOT NULL, digest text NOT NULL,
    applied timestamptz NOT NULL DEFAULT now()
);
CREATE TEMP TABLE sources(version integer, name text, digest text) ON COMMIT DROP;""")
for version, name, data in items:
    digest = hashlib.sha256(data).hexdigest()
    print(f"INSERT INTO sources VALUES ({version}, '{name}', '{digest}');")
print("""DO $$
BEGIN
    IF EXISTS (SELECT version, name, digest FROM public.bank_migrations
               EXCEPT SELECT * FROM sources) THEN
        RAISE EXCEPTION 'Missing or modified applied migration';
    END IF;
END $$;""")
for version, name, data in items:
    print(f"SELECT NOT EXISTS (SELECT FROM public.bank_migrations WHERE version={version}) AS apply \\gset")
    print(r"\if :apply")
    print(data.decode())
    print(f"INSERT INTO public.bank_migrations SELECT *,now() FROM sources WHERE version={version};")
    print(r"\endif")
print("COMMIT;")
