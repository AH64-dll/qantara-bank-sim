#!/usr/bin/env python3
"""Pre-run storage, WAL volume, RAM, and runtime estimator (SCALE.md §24)."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import shutil
import sys

ROOT = Path(__file__).resolve().parent.parent


def detect_host_ram_gib() -> float:
    try:
        for line in Path("/proc/meminfo").read_text(encoding="utf-8").splitlines():
            if line.startswith("MemTotal:"):
                kb = int(line.split()[1])
                return kb / (1024.0 * 1024.0)
    except OSError:
        pass
    return 0.0


def main() -> None:
    parser = argparse.ArgumentParser(description="Estimate PostgreSQL storage & runtime for a SCALE.md profile.")
    parser.add_argument("--profile", required=True, help="Profile name (smoke|small|medium|national) or JSON path")
    parser.add_argument("--duration-hours", type=float, default=1.0)
    args = parser.parse_args()

    cand = Path(args.profile)
    if not cand.exists():
        cand = ROOT / "benchmarks" / "profiles" / f"{args.profile}.json"
    if not cand.exists():
        sys.exit(f"Profile not found: {args.profile}")

    prof = json.loads(cand.read_text(encoding="utf-8"))
    branches = int(prof["branches"])
    customers = int(prof["customers"])
    employees = int(prof["employees"])
    sessions = int(prof["concurrentSessions"])
    rps = int(prof["commandsPerSecond"])

    # Conservative byte estimates per PostgreSQL tuple + B-tree indexes + TOAST overhead
    seed_bytes = (
        customers * 1800  # person + actor + account + party_link + position + initial journal line
        + employees * 900
        + branches * 16384
    )
    total_cmds = int(rps * args.duration_hours * 3600)
    # ~2.4 KB per business command across instruction, revision, journal, 2 ledger lines, outbox, request_result
    cmd_data_bytes = total_cmds * 2400
    wal_bytes = int((seed_bytes + cmd_data_bytes) * 2.2)

    disk_free_gb = shutil.disk_usage(ROOT).free / (1024.0 ** 3)
    host_ram_gib = detect_host_ram_gib()
    cpu_cores = os.cpu_count() or 1

    est_seed_mb = seed_bytes / (1024.0 ** 2)
    est_wal_mb = wal_bytes / (1024.0 ** 2)
    needed_gb = (seed_bytes + cmd_data_bytes + wal_bytes) / (1024.0 ** 3)

    single_host_feasible = (needed_gb < disk_free_gb * 0.7) and (sessions <= 500 or host_ram_gib >= 64.0)

    print(json.dumps({
        "profile": prof["profileName"],
        "branches": branches,
        "customers": customers,
        "employees": employees,
        "concurrentSessions": sessions,
        "commandsPerSecond": rps,
        "durationHours": args.duration_hours,
        "estimatedSeedMiB": round(est_seed_mb, 2),
        "estimatedCommandDataMiB": round(cmd_data_bytes / (1024.0 ** 2), 2),
        "estimatedWalMiB": round(est_wal_mb, 2),
        "hostCpuCores": cpu_cores,
        "hostRamGiB": round(host_ram_gib, 2),
        "hostFreeDiskGiB": round(disk_free_gb, 2),
        "singleHostQualifiable": single_host_feasible,
    }, indent=2))


if __name__ == "__main__":
    main()
