"""Build independent vectors or compare the three re-encoded outputs."""
import copy
import hashlib
import json
from pathlib import Path
import re
import sys

examples = Path("contracts/examples")
def read(path):
    return json.loads(Path(path).read_text())

def require(condition, message):
    if not condition:
        raise SystemExit(message)

base = {name: read(examples / f"{name}.json") for name in ("payroll", "response", "event")}
documented = re.findall(r"```json\n(.+?)\n```", Path("API.md").read_text(), re.S)
shortage = read("acceptance/fixtures/payroll.json")["cashCountShortageAtBranchB"]
cash_count = dict(businessDate=base["event"]["businessDate"], attempt=1,
                  countedPiastres=shortage["countedCashBPiastres"])
require([*base.values(), cash_count] == [json.loads(i) for i in documented], "API examples drifted")
require(base["payroll"]["items"][0]["amount"]["piastres"] == "300000", "payroll amount")
manifest = read(examples / "manifest.json")
opening = examples / "opening.json"
require(manifest["format"] == "bank.run.v1" and manifest["openingSha256"] ==
        hashlib.sha256(opening.read_bytes()).hexdigest(), "manifest mismatch")
gold = read("acceptance/fixtures/payroll.json")["events"][0]
require(read(opening) == [dict(book="CONV", currency="EGP", branch="B", debit=gold["debit"]["gl"],
        credit=gold["credit"]["gl"], piastres=gold["amountPiastres"])], "opening entry mismatch")
for name in ("error", "identity-scope"):
    base[name] = read(examples / f"{name}.json")
cases = read("acceptance/F0/cases.json")
require(len(cases) >= 43 and len({c["name"] for c in cases}) == len(cases), "lost vectors")
tests = [(name, name, data, True) for name, data in base.items()]
def reject(kind, name, data):
    tests.append((f"{kind}-{name}",kind,data,False))

for kind, original in base.items():
    reject(kind, "extra", dict(original, unexpected=True))
    for key in original:
        without = dict(original)
        field = without.pop(key)
        reject(kind, key+"-missing", without)
        reject(kind, key+"-wrong-case", {**without, key.upper():field})
        reject(kind, key+"-null", {**original, key:None})
        if key.endswith("Id") or key == "code":
            for i,bad in enumerate(["", " ", "a/b", "a"*129]):
                reject(kind, f"{key}-malformed-{i}", {**original,key:bad})
for key, bad in [("revision", 0), ("revision", -1), ("revision", 2147483648),
                 ("state", "BOGUS"), ("posted", "false")]:
    reject("response", f"{key}-{bad}", {**base["response"],key:bad})
reject("event", "signed-year", dict(base["event"],businessDate="+10000-01-01"))
reject("error", "bad-field", dict(base["error"],fields=["unsafe value"]))
for key in ["itemId", "creditAccountId"]:
    for i,bad in enumerate(["", "x"*129, "a/b", None]):
        data = copy.deepcopy(base["payroll"])
        data["items"][0][key] = bad
        reject("payroll", f"{key}-bad-{i}", data)
for case in cases:
    kind = case["fixture"]
    data = copy.deepcopy(base[kind])
    target = data
    for key in case["path"][:-1]:
        target = target[int(key) if isinstance(target, list) else key]
    last = case["path"][-1]
    require(last in target, case["name"])
    target[last] = case["value"]
    tests.append((case["name"], kind, data, case["valid"]))
for name in ("duplicate-item", "overflow-total"):
    data = copy.deepcopy(base["payroll"])
    extra = copy.deepcopy(data["items"][0])
    if name == "overflow-total":
        extra.update(itemId="salary-02")
        extra["amount"]["piastres"] = "9223372036854775807"
    data["items"].append(extra)
    tests.append((name, "payroll", data, False))
if sys.argv[1:] == ["prepare"]:
    Path("build/vectors.json").write_text(json.dumps([dict(kind=k, data=d) for _, k, d, _ in tests]))
elif sys.argv[1:] == ["compare"]:
    import os
    report = {"fixture":manifest["scenario"], "policy":manifest["policy"], "expectedPerLanguage":len(tests),
              "valid":sum(int(t[3]) for t in tests), "results":{}, "skippedChecks":[]}
    proofs = read("build/close-vectors.json")
    require(len(proofs) == 32 and len({p["name"] for p in proofs}) == len(proofs)
            and sum(p["valid"] for p in proofs) == 4, "missing snapshot proofs")
    report["snapshotCases"] = {p["name"]: {"expected": p["valid"]} for p in proofs}
    for client in ("java", "go", "ts"):
        decisions = read(f"build/close-{client}.json")
        for case, decision in zip(proofs, decisions, strict=True):
            require(decision is case["valid"], f"{client} snapshot mismatch {case['name']}")
            report["snapshotCases"][case["name"]][client] = decision
        print(f"{client} matched {len(decisions)} signed close cases")
        results = read(f"build/{client}.json")
        for (name, _, data, valid), actual in zip(tests, results, strict=True):
            expected = data if valid else None
            require(json.dumps(expected,sort_keys=True) == json.dumps(actual,sort_keys=True),
                    f"{client} mismatch {name}: expected {expected}, got {actual}")
        report["results"][client] = len(results)
        print(f"{client} passed {len(results)} vectors including 300000 piastres")
    if "EVIDENCE" in os.environ:
        (Path(os.environ["EVIDENCE"])/"vectors.json").write_text(json.dumps(report,indent=2))
else:
    raise SystemExit("specify prepare or compare")
