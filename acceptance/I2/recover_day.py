"""Control the restarted payroll daemon using its actual operator client."""
import json
from pathlib import Path
import select
import subprocess
import sys
import time

directory = Path(sys.argv[1])
run = json.loads((directory / "seed.json").read_text())["runId"]
daemon = subprocess.Popen(
    [directory / "bankworker", "-run-dir", directory], stdout=subprocess.PIPE, text=True
)
try:
    if not select.select([daemon.stdout], [], [], 15)[0]:
        raise TimeoutError("worker startup")
    address = daemon.stdout.readline().strip()
    if not address.startswith("127.0.0.1:"):
        raise ValueError("worker endpoint unavailable")
    args = [directory / "bankctl", "-run", run, "-endpoint", address,
            "-ca", directory / "ca.crt", "-cert", directory / "controller.crt",
            "-key", directory / "controller.key"]

    def call(operation, *options):
        return json.loads(subprocess.check_output([*args, *options, operation], timeout=12))

    def wait_for(state, ordinal):
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline and daemon.poll() is None:
            current = call("status")
            if current["state"] == state:
                if int(current["committedOrdinal"]) != ordinal or not current["checkpointRef"]:
                    raise ValueError("incorrect checkpoint")
                return current
            time.sleep(0.15)
        raise RuntimeError(f"worker failed to reach {state}")

    replay = call("start", "-id", "start", "-version", "0")
    if replay["state"] != "RUNNING" or int(replay["version"]) != 1:
        raise ValueError("start response changed after restart")
    paused = wait_for("PAUSED", 5)
    call("resume", "-id", "resume", "-version", paused["version"])
    wait_for("COMPLETED", 7)
finally:
    daemon.terminate()
    try:
        daemon.wait(timeout=10)
    except subprocess.TimeoutExpired:
        daemon.kill()
        daemon.wait()
if daemon.returncode != 0:
    raise RuntimeError(f"worker exit {daemon.returncode}")
