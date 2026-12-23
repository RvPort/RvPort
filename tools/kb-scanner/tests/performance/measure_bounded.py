"""独立 CLI 采样与平台期验收，样本、正式产物、计量数据分开保存。"""
import argparse
import json
import math
from pathlib import Path
import subprocess
import sys
import time

from .bounded_scale import check, create
from .support import diagnostic_cpu


def sample(pid, read=Path.read_text):
    # Scanner 当前在同一进程中解析，保留子进程合计以便检查工具链变更。
    todo, seen = [pid], set()
    rss = vsz = 0
    while todo:
        child = todo.pop()
        if child in seen:
            continue
        seen.add(child)
        root = Path("/proc") / str(child)
        values = {k: int(v.split()[0]) * 1024 for k, v in
                  (line.split(":", 1) for line in read(root / "status").splitlines() if ":" in line)
                  if k in {"VmSize", "VmRSS"}}
        if not values:
            continue
        rss += values["VmRSS"]
        vsz += values["VmSize"]
        todo.extend(map(int, read(root / "task" / str(child) / "children").split()))
    return {"rss": rss, "vsz": vsz, "processes": len(seen)}


def monitor(proc, output, timeout, clock=time.monotonic, measure=sample, sleep=time.sleep):
    started = clock()
    while proc.poll() is None:
        now = clock()
        if now - started >= timeout:
            raise TimeoutError("执行超时")
        try:
            data = measure(proc.pid)
        except FileNotFoundError:
            if proc.poll() is None:
                raise
            break
        if data["rss"]:
            output.write(json.dumps(dict(data, timestamp=now)) + "\n")
            output.flush()
        sleep(0.25)
    if proc.returncode:
        raise RuntimeError(f"扫描退出码 {proc.returncode}")


def summarize(events, rows):
    # 每个阶段从首个 10% 预热区间以后采样；短阶段补记真实结束读数。
    if not rows or len(events) != 18:
        raise ValueError("缺少运行采样或阶段")
    peak = max(max(r["rss"] for r in rows), max(e["peakKiB"] for e in events) * 1024)
    limit = events[0]["limit"]
    if any(e["limit"] != limit for e in events) or peak > limit * 3 // 4:
        raise ValueError("预算变化或峰值超标")
    stages = {}
    for start, end in zip(events[::2], events[1::2]):
        if (start["event"],end["event"]) != ("start","end") or start["stage"] != end["stage"]:
            raise ValueError("阶段顺序异常")
        stop = end["timestamp"]
        begin = start["timestamp"] * 0.9 + stop * 0.1
        values = [r["rss"] for r in rows if begin <= r["timestamp"] <= stop]
        if end["elapsedSeconds"] > 1 and not values:
            raise ValueError("长阶段缺少采样")
        values.append(end["rss"])
        stages[end["stage"]] = dict(p95=sorted(values)[math.ceil(len(values)*0.95)-1],
                                    samples=len(values),peak=max(values))
    return {"limit":limit, "peak":peak, "stages":stages}


def compare(small, large):
    if small["limit"] != large["limit"] or small["stages"].keys() != large["stages"].keys():
        raise ValueError("不能比较不同预算或不同阶段")
    for name, data in large["stages"].items():
        if (data["p95"] - small["stages"][name]["p95"]) * 10 > large["limit"]:
            raise ValueError(f"{name} 工作集尚未稳定")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    parser.add_argument("files", type=int)
    parser.add_argument("calls", type=int)
    parser.add_argument("--compare", type=Path)
    parser.add_argument("--timeout", type=int, default=7200)
    args = parser.parse_args()
    root = args.output
    limits = diagnostic_cpu()
    root.mkdir(parents=True, exist_ok=False)
    (root/"limits.json").write_text(json.dumps(limits))
    fixture = create(root/"input", args.files, args.calls)
    (root/"fixture.json").write_text(json.dumps(fixture))
    command = [sys.executable,"-m","tests.performance.bounded_child","scan","--input",str(root/"input"),
               "--rules","rulesets/riscv-porting","--output",str(root/"report")]
    with (root/"events").open("w") as events, (root/"stderr").open("w") as stderr, \
            (root/"samples").open("w") as out, subprocess.Popen(command, stdout=events, stderr=stderr) as proc:
        try:
            monitor(proc,out,args.timeout)
        finally:
            if proc.poll() is None:
                proc.kill()
    def lines(path):
        return [json.loads(line) for line in (root/path).read_text().splitlines()]
    history = lines("events")
    check(history, fixture, json.loads((root/"report"/"scan-result.json").read_text()))
    result = summarize(history, lines("samples"))
    result["limits"] = limits
    (root/"metrics.json").write_text(json.dumps(result,indent=2))
    if args.compare:
        compare(json.loads((args.compare/"metrics.json").read_text()), result)


if __name__ == "__main__":
    main()
