"""仅用于隔离 Docker 的 Scanner v2 输出夹具，按位置流式生成。"""
import hashlib
import json
import sys
from pathlib import Path

MIB = 1 << 20


def encoded(value):
    return json.dumps(value, separators=(",", ":"), ensure_ascii=False).encode()


def finding(index, size, extra):
    key = f"f{index:06d}"
    pos = {"line": 2, "column": 1}
    loc = {"file": "src/keep.c", "span": {"start": pos, "end": pos},
           "context": {"status": "unavailable", "reasonCodes": ["context_unavailable"],
                       "budget": {"beforeLines": 0, "afterLines": 0, "maxLines": 1,
                                  "maxCharacters": 1, "truncated": False}}}
    mode = index % 10
    state = {8: "inactive", 7: "unknown"}.get(mode, "complete")
    ref = [{"kind": "observation", "id": key, "producer": "kb-storage"}]
    obj = {"id": key, "primaryOccurrenceId": "o00000000",
           "fact": {"kind": "intrinsic_call", "symbol": "_mm256_add_ps",
                    "matchedText": "_mm256_add_ps", "primaryLocation": loc, "provenance": ref},
           "conclusion": {"title": "向量调用 " + key, "severity": "info" if mode == 9 else "high",
                          "confidence": 0.8, "findingType": "intrinsic", "actionable": mode < 8,
                          "blocking": mode == 0, "archReachability": "inactive" if mode == 8 else "unknown",
                          "status": state, "reason": "核对调用 " + key, "suggestion": "检查实现",
                          "suggestion_en": "Check implementation"},
           "evidenceChain": {"rootStepId": "a", "status": "complete", "primaryPath": ["a", "b"],
                             "steps": [{"id": node, "kind": kind, "title": key, "reason": "rule",
                                        "status": "complete", "provenance": ref}
                                       for node, kind in (("a", "classification"), ("b", "assessment"))],
                             "edges": [{"id": "e", "fromStepId": "a", "toStepId": "b",
                                        "kind": "impacts_assessment", "status": "complete", "provenance": ref}],
                             "impactStepIds": ["b"], "budget": {"visited": 2, "paths": 1}}}
    yield encoded(obj)[:-1] + b',"occurrences":['
    for j in range(size):
        if j:
            yield b","
        token = f"{key}-{j:08d}"
        context = hashlib.sha256(token.encode()).hexdigest()
        yield encoded({"id": f"o{j:08d}", "kind": "call", "location": loc, "configuration": token +
                       (context * ((extra + 63) // 64))[:extra],
                       "selectionStatus": "unknown", "status": state, "provenance": ref})
    yield b"]}"


def generate(stream, count, positions, target=0):
    if count < 0 or positions < count or (not count and positions) or target < 0:
        raise ValueError("invalid fixture dimensions")
    hints = count // 10
    excluded = (count + 1) // 10
    meta = {"schemaVersion": "2.0", "scan": {"id": "fixture", "tool": {"name": "kb-scanner", "version": "2"},
            "scope": {"domain": "c-cpp-x86-to-riscv", "targetArchitecture": "riscv64"}},
            "project": {"id": "sample", "name": "sample", "filesAnalyzed": 1, "status": "complete"},
            "summary": {"files": 1, "findings": count, "issues": count - hints - excluded,
                        "hints": hints, "blocking": (count + 9) // 10, "portabilityGaps": None,
                        "inactiveOrGuarded": excluded, "referenceSources": 0, "references": 0,
                        "readiness": "unknown", "status": "complete"}}
    start = encoded(meta)[:-1] + b',"findings":['
    digest = hashlib.sha256()

    def write(data):
        stream.write(data)
        digest.update(data)

    write(start)
    for i in range(count):
        if i:
            write(b",")
        n = positions // count + int(i < positions % count)
        base = sum(map(len, finding(i, 1, 0)))
        increment = sum(map(len, finding(i, 2, 0))) - base
        missing = (target - stream.tell() - 2) // (count - i) - base - (n - 1) * increment
        extra = max(0, (missing + n - 1) // n)
        for part in finding(i, n, extra):
            write(part)
    write(b"]}")
    return digest.hexdigest()


def main(args):
    output = Path(args[args.index("--output") + 1]) / "scan-result.json"
    dimensions = Path("/tmp/kbr-fixture").read_text().strip().split()
    with output.open("wb") as stream:
        print(generate(stream, *map(int, dimensions)))


if __name__ == "__main__":
    main(sys.argv)
