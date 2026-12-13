"""Every public access decision has matching English and Arabic copy."""
import json
from pathlib import Path
import re

source = Path("core/access/AccessDenialCode.java").read_text()
codes = re.findall(r"^    ([A-Z_]+),?$", source, re.MULTILINE)
messages = json.loads(Path("design/messages/access.json").read_text())
if set(codes) != messages.keys():
    raise SystemExit("Missing or unexpected access message")
for name, pair in messages.items():
    if pair.keys() != {"ar", "en"} or not re.search("[ء-ي]", pair["ar"]) or not pair["en"].strip():
        raise SystemExit(f"Missing translation for {name}")
for code in ["ACTOR_NOT_FOUND", "ACTOR_INACTIVE", "PERSON_INACTIVE"]:
    if messages[code] != messages["UNAUTHENTICATED"]:
        raise SystemExit("Authentication copy must not disclose identity status")
print(f"Verified safe bilingual messages for {len(codes)} access codes")
