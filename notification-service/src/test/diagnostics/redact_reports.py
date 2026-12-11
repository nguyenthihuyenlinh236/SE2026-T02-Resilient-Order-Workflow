"""Export test names, outcomes and allowlisted Issue #65 diagnostics from Surefire XML."""
import json
from pathlib import Path
import re
from xml.etree import ElementTree as ET

output = Path("notification-service/target/issue65-ack")
output.mkdir(parents=True, exist_ok=True)
safe_line = re.compile(
    r"diagnostic (?:case-start|counter-read|baseline-used|baseline|before-kill|after-restart|"
    r"snapshots|terminalSnapshotsEqual) [A-Za-z0-9_.:/+\-=(),\[\] ]{1,600}"
)
with (output / "test-results.jsonl").open("w") as report, (output / "samples.log").open("w") as trace:
    for path in sorted(Path(".").glob("*/target/surefire-reports/TEST-*.xml")):
        try:
            suite = ET.parse(path).getroot()
        except ET.ParseError:
            continue
        for test in suite.findall("testcase"):
            status = next((value for value in ("failure", "error", "skipped")
                           if test.find(value) is not None), "passed")
            fields = {key: test.get(key) for key in ("classname", "name", "time")}
            print(json.dumps(dict(fields, module=path.parts[0], status=status)), file=report)
        if suite.get("name", "").endswith(".NotificationBrokerIntakeTests"):
            for stream in suite.iter("system-out"):
                for line in (stream.text or "").splitlines():
                    if safe_line.fullmatch(line):
                        print(line, file=trace)
