"""核验独立 Analyzer 计时记录。子步骤已含在父步骤内。"""
from math import isfinite

STEPS = ("_source", "_build", "_test_assets", "_test_content", "_test_selection",
         "_family", "_multiversion", "_usage")
CHECKS = ("entities", "relations", "proofs", "diagnostics")


def verify(rows, reference, exit_code):
    if exit_code:
        raise ValueError("analyzer process failed")
    steps = {}
    checks = {}
    ends = []
    for row in rows:
        name = row.get("part")
        if name in STEPS:
            seconds = row["seconds"]
            if name in steps or not isfinite(seconds) or seconds < 0:
                raise ValueError("invalid step")
            steps[name] = seconds
        if row.get("event") == "end" and row["stage"] == "analyzer":
            ends.append(row)
        if "check" in row:
            if row["check"] in checks:
                raise ValueError("duplicate digest")
            checks[row["check"]] = (row["count"], row["digest"])
    if len(ends) != 1 or tuple(steps) != STEPS:
        raise ValueError("incomplete measurement")
    if set(checks) != set(CHECKS) or checks != reference:
        raise ValueError("ordered results changed")
    elapsed = ends[0]["elapsedSeconds"]
    if not isfinite(elapsed) or elapsed < sum(steps.values()) or not ends[0].get("peakKiB"):
        raise ValueError("invalid measurement")
    return elapsed, steps
