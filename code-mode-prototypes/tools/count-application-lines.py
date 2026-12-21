#!/usr/bin/env python3
"""Count the application portions of the executable queue examples, retaining SQL and braces."""

from pathlib import Path
import re


ROOT = Path(__file__).resolve().parents[1]
SCENARIOS = ROOT / "services/examples/scenarios"
source = "\n".join((SCENARIOS / name).read_text() for name in
                   ("FollowUp.kt", "QueryBeans.kt", "QueueApplications.kt")).splitlines()


def count(lines):
    return sum(bool(line.strip()) and not line.lstrip().startswith("//") for line in lines)


def block(declaration, end="}"):
    # These declarations have a unique start and a closing brace at the same indent.
    start, = (i for i, line in enumerate(source) if line.startswith(declaration))
    while start and source[start - 1].startswith("@"):
        start -= 1
    return source[start:source.index(end, start) + 1]


descriptions = sum(count(block("private const val " + name + "_DESCRIPTION =", ""))
                   for name in ("SQL", "ACTIVE", "OWNER", "QUOTE"))
services = sum((block("class " + name) for name in
                ("SalesReports", "IncidentDesk", "SupportTeam", "OfferDesk")), [])


def dynamic(label, annotation, *declarations):
    tags = [line for line in services if line.strip().startswith("@" + annotation + "(")]
    if len(tags) != 4 or not all("_DESCRIPTION" in line for line in tags):
        raise ValueError(f"Check the four service annotations for {label}")
    entry = sum(count(block(name)) for name in declarations)
    total = descriptions + len(tags) + entry
    print(f"| {label} | {descriptions} | {len(tags)} | {entry} | {total} | 0 | {total} |")


print("| Application | Descriptions | Method annotations | Wiring and workflow for first job | Outreach | Refunds added | Both |")
print("| --- | ---: | ---: | ---: | ---: | ---: | ---: |")
dynamic("Embabel Code Mode", "CodeModeRead", "class QueueConfiguration", "class FollowUpAgent")
dynamic("Classic Embabel tools", "Tool", "class ClassicQueue")
dynamic("Spring AI", "Tool", "class SpringQueue")
dynamic("LangChain4j", "LangChainTool", "interface QueueAssistant", "class LangChainQueue")
fixed = block("enum class QueueJob") + block("class FixedQueue")
added = count(block("    private fun refunds(", "    }")) + count(
    line for line in fixed if re.match(r"^\s*(REFUNDS,|QueueJob\.REFUNDS ->)", line))
first = count(fixed) - added
print(f"| Fixed Embabel Action | 0 | 0 | {first} | {first} | {added} | {count(fixed)} |")
