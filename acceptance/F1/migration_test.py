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
print("Migration naming and duplicate version checks passed")
