"""Compare durable worker acknowledgements with independent PostgreSQL evidence."""
import json
from pathlib import Path
import sys

root = Path(sys.argv[1])
def read(name):
    return json.loads((root / name).read_text())

seed = read("seed.json")
db = read("ledger.json")
lost = read("lost.json")
result = read("status.json")
status, snapshot = result["status"], result["snapshot"]
conv, isl = snapshot["totals"]
for side in ("grossDebits", "grossCredits"):
    if conv[side+"Piastres"] != db[side] or isl[side+"Piastres"] != "0":
        sys.exit("signed book turnover differs from posted ledger")
records = [json.loads(line) for line in (root / "events").read_text().splitlines()]
events = [r["Event"] for r in records]
receipts = [event["Receipt"] for event in events if event["Kind"] == "receipt"]
if len(receipts) != 7 or any(len({r[k] for r in receipts}) != 7 for k in ("EventID", "IdempotencyKey")):
    sys.exit("missing or duplicate command receipts")
if status["CheckpointRef"] != records[-1]["Digest"] or snapshot["sourceDigest"] != receipts[-1]["BankSnapshotRef"]:
    sys.exit("checkpoint or statement changed")
if db["sealedPeriod"] != seed["periodId"] or snapshot["periodId"] != db["sealedPeriod"]:
    sys.exit("wrong sealed period")
before = (root / "before").read_text().splitlines()
if not all(r["RunID"] == seed["runId"] == status["RunID"] == db["runId"] for r in receipts):
    sys.exit("run mismatch")
posted = [r["BankSnapshotRef"] for r in receipts if r["Outcome"] == "POSTED"]
if sorted(posted) != db["journalIds"] or sorted(posted[:3]) != before:
    sys.exit("ledger differs from acknowledged postings")
if not status["CheckpointRef"] or receipts[-1]["OpenObligations"]:
    sys.exit("missing final checkpoint or outstanding obligation")
report = dict(runId=db["runId"], state=status["State"], ordinal=status["CommittedOrdinal"],
              outcomes=[r["Outcome"] for r in receipts], journalIds=db["journalIds"],
              lostResponseRetried=lost == receipts[4] and lost["BankSnapshotRef"] in before,
              snapshotDigest=receipts[-1]["BankSnapshotRef"], checkpoint=status["CheckpointRef"],
              closing=dict(company=db["positions"]["company-a"], employee=db["positions"]["employee-b"],
                           cashA=db["cash"][seed["tillAId"]], cashB=db["cash"][seed["tillBId"]],
                           **{k: db[k] for k in ("capital", "totalCash", "grossDebits", "grossCredits")}))
Path(sys.argv[2]).write_text(json.dumps(report, indent=2) + "\n")
