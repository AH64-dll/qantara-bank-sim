"""Exercise v1 roll-back without mutating the checkout or downloading tools."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

with tempfile.TemporaryDirectory() as work:
    root = Path(work)
    for name in ("generate.py", "v1.lock.json", "worker.proto", "openapi.json"):
        shutil.copyfile(Path("contracts") / name, root / name)
    generate = [sys.executable, "generate.py"]
    subprocess.run(generate, cwd=root, check=True)
    stale = root / "generated/java/bank/contracts/Retired.java"
    stale.write_bytes((stale.parent / "Money.java").read_bytes())
    source = root / "openapi.json"
    source.write_text(source.read_text().replace("payment.posted.v1", "payment.posted.v2"))
    result = subprocess.run(generate+["--check"], cwd=root, capture_output=True, text=True)
    if result.returncode == 0 or "openapi.json changed" not in result.stderr:
        raise SystemExit("Changed contract escaped compatibility gate")
    shutil.copyfile("contracts/openapi.json", source)
    subprocess.run(generate, cwd=root, check=True)
    subprocess.run(generate+["--check"], cwd=root, check=True)
    subprocess.run(["diff", "-r", "contracts/generated", str(root/"generated")], check=True)
    print("Incompatible event rejected. Restored v1 and regenerated identical bindings, removed stale output.")
