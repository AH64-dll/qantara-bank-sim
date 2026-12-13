"""Check migration errors without changing real migrations or the local database."""
import subprocess
import tempfile
from pathlib import Path

runner = Path("deploy/local/migrate.py").resolve()
with tempfile.TemporaryDirectory() as work:
    folder = Path(work) / "db"
    folder.mkdir()
    (folder / "001_base.sql").write_text("CREATE SCHEMA example;")
    for name, expected in [("001_again.sql","Duplicate migration version"), ("bad.sql","Invalid migration name")]:
        extra = folder / name
        extra.write_text("SELECT 1;")
        result = subprocess.run(["python3",runner], cwd=work, text=True, capture_output=True)
        if not result.returncode or expected not in result.stderr or result.stdout:
            raise SystemExit("Invalid migrations were emitted")
        extra.unlink()
    (folder / "012_ledger.sql").write_text("SELECT 'ledger';")
    (folder / "020_actor.sql").write_text("SELECT 'actor';")
    (folder / "039_links.sql").write_text("SELECT 'links';")
    for args, expected in [(["F1"],1), (["F2"],2), (["F3"],3), ([],4)]:
        compiled = subprocess.check_output(["python3",runner,*args], cwd=work, text=True)
        if compiled.count("INSERT INTO sources VALUES") != expected:
            raise SystemExit(f"Unexpected migration range for {args}")
print("Ticket-specific migration range checks passed")
