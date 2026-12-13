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
require(list(base.values()) == [json.loads(i) for i in documented], "API examples drifted")
require(base["payroll"]["items"][0]["amount"]["piastres"] == "300000", "payroll amount")
manifest = read(examples / "manifest.json")
opening = examples / "opening.json"
require(manifest["format"] == "bank.run.v1" and manifest["openingSha256"] ==
        hashlib.sha256(opening.read_bytes()).hexdigest(), "manifest mismatch")
gold = read("acceptance/fixtures/payroll.json")["events"][0]
require(read(opening) == [dict(book="CONV", currency="EGP", branch="B", debit=gold["debit"]["gl"],
        credit=gold["credit"]["gl"], piastres=gold["amountPiastres"])], "opening entry mismatch")
cases = read("acceptance/F0/cases.json")
require(len(cases) >= 43 and len({c["name"] for c in cases}) == len(cases), "lost vectors")
tests = [(name, name, data, True) for name, data in base.items()]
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
    for client in ("java", "go", "ts"):
        results = read(f"build/{client}.json")
        for (name, _, data, valid), actual in zip(tests, results, strict=True):
            expected = data if valid else None
            require(json.dumps(expected,sort_keys=True) == json.dumps(actual,sort_keys=True),
                    f"{client} mismatch {name}: expected {expected}, got {actual}")
        print(f"{client} passed {len(results)} vectors including 300000 piastres")
else:
    raise SystemExit("specify prepare or compare")
