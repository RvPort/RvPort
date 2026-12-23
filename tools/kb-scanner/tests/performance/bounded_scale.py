"""固定密度的源码规模夹具。最后一个源文件含确定的 x86 哨兵。"""
from pathlib import Path
import argparse
import json


def create(root: Path, files: int, calls: int):
    if files <= 0 or calls <= 0:
        raise ValueError("文件数和调用数必须为正整数")
    root.mkdir(parents=True, exist_ok=False)
    source = "void scan(void) {\n" + "    work();\n" * calls
    for index in range(files):
        name = f"input_{index:06d}.c"
        sentinel = "    _mm_pause();\n" if index + 1 == files else ""
        (root / name).write_text(source + sentinel + "}\n",encoding="utf-8")
    return {"files":files, "minimumEvidence":files * calls + 1,
            "sentinel":name, "line":calls + 2, "symbol":"_mm_pause"}


def check(events, fixture, report):
    completed = {row["stage"]: row for row in events if row["event"] == "end"}
    if any(row["event"] == "error" for row in events) or set(completed) != {
        "workspace_collector", "knowledge_provider", "frontend", "normalizer", "analyzer",
        "detector", "classifier", "assessor", "report_projector"
    }:
        raise ValueError("缺少完整的阶段记录")
    if completed["frontend"]["output"]["evidence"] < fixture["minimumEvidence"]:
        raise ValueError("证据不足")
    if completed["workspace_collector"]["output"]["files"] != fixture["files"] or (
            report["project"]["filesAnalyzed"] != fixture["files"]):
        raise ValueError("实际处理文件数不符")
    for finding in report["findings"]:
        for occurrence in finding["occurrences"]:
            loc = occurrence["location"]
            if loc["file"] == fixture["sentinel"] and loc["span"]["start"]["line"] == fixture["line"]:
                return
    raise ValueError("缺少末端哨兵")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("root", type=Path)
    parser.add_argument("files",type=int)
    parser.add_argument("calls",type=int)
    args = parser.parse_args()
    print(json.dumps(create(args.root, args.files, args.calls)))


if __name__ == "__main__":
    main()
