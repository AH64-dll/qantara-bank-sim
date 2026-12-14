"""Retain case outcomes before Gradle overwrites the reports on restart."""
import hashlib
import json
import os
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

phase, *required = sys.argv[1:]
out = Path(os.environ["EVIDENCE"])
cases = []
for report in sorted(Path("build/test-results/test").glob("TEST-*.xml")):
    for case in ET.parse(report).iter("testcase"):
        result = next((name for name in ("skipped", "failure", "error")
                       if case.find(name) is not None), "passed")
        cases.append(dict(suite=case.attrib["classname"], test=case.attrib["name"],
                          expected="passed", actual=result))

classes = Path("build/classes/java/main")
digest = hashlib.sha256()
files = sorted(classes.rglob("*.class"))
for path in files:
    digest.update(path.relative_to(classes).as_posix().encode() + b"\0")
    digest.update(hashlib.sha256(path.read_bytes()).digest())

missing = sorted(set(required) - {case["suite"] for case in cases})
same_build = None
if phase == "after":
    before = json.loads((out / "junit-before.json").read_text(encoding="utf-8"))
    same_build = before["buildSha256"] == digest.hexdigest()
summary = dict(phase=phase, matchesPreRestartBuild=same_build, buildSha256=digest.hexdigest(), classCount=len(files),
               missingSuites=missing, cases=cases,
               failures=sum(c["actual"] in ("failure", "error") for c in cases),
               skipped=sum(c["actual"] == "skipped" for c in cases))
(out / f"junit-{phase}.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
if same_build is False or not files or not cases or missing or summary["failures"] or summary["skipped"]:
    sys.exit(f"Incomplete JUnit phase {phase}. See junit-{phase}.json")
print(f"JUnit {phase} passed {len(cases)} cases with zero skips. Build {digest.hexdigest()}")
