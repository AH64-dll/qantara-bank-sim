"""Fetch and SHA-256 verify pinned Maven Central tools and JARs into .local/maven."""
import hashlib
import json
import os
import pathlib
import sys
import urllib.request
import urllib.error
import time
from concurrent.futures import ThreadPoolExecutor

WORKER_DIR = pathlib.Path(__file__).resolve().parent
LOCK_PATH = WORKER_DIR / "maven.lock.json"
CACHE_DIR = WORKER_DIR / ".local" / "maven"


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def ensure_artifact(base_url: str, item: dict) -> pathlib.Path:
    dest = CACHE_DIR / item["name"]
    expected = item["sha256"]
    if dest.is_file() and sha256_file(dest) == expected:
        if item.get("executable"):
            dest.chmod(0o755)
        return dest

    url = base_url.rstrip("/") + "/" + item["path"].lstrip("/")
    tmp = CACHE_DIR / f".{item['name']}.{os.getpid()}.tmp"
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "bank-worker-proof/1"})
        with urllib.request.urlopen(req, timeout=60) as resp, tmp.open("wb") as out:
            while True:
                buf = resp.read(65536)
                if not buf:
                    break
                out.write(buf)
        actual = sha256_file(tmp)
        if actual != expected:
            raise SystemExit(
                f"SHA-256 mismatch for {item['name']}: expected {expected}, got {actual}"
            )
        if item.get("executable"):
            tmp.chmod(0o755)
        else:
            tmp.chmod(0o644)
        tmp.replace(dest)
    except Exception:
        if tmp.exists():
            tmp.unlink()
        raise
    return dest


def fetch_with_retry(base_url, item):
    mirrors = [base_url]
    if "repo1.maven.org/maven2" in base_url:
        mirrors = ["https://maven-central.storage-download.googleapis.com/maven2", base_url]
    last_exc = None
    for attempt in range(4):
        for repo in mirrors:
            try:
                return ensure_artifact(repo, item)
            except urllib.error.HTTPError as exc:
                last_exc = exc
                if exc.code not in (404, 408, 429, 500, 502, 503, 504):
                    raise
            except (urllib.error.URLError, TimeoutError, ConnectionError) as exc:
                last_exc = exc
        time.sleep(2 ** attempt)
    raise last_exc


def main() -> None:
    lock = json.loads(LOCK_PATH.read_text())
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    artifacts = lock["artifacts"]
    if len({item["name"] for item in artifacts}) != len(artifacts):
        raise SystemExit("Duplicate artifact name in lock file")
    # map preserves lock order even when the downloads finish out of order.
    with ThreadPoolExecutor(max_workers=4) as pool:
        paths = pool.map(lambda item: fetch_with_retry(lock["repository"], item), artifacts)
        jars = [str(path) for path in paths if path.suffix == ".jar"]
    if "--classpath" in sys.argv[1:]:
        print(":".join(jars))


if __name__ == "__main__":
    main()
