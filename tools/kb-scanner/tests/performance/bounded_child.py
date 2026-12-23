"""独立资源验收入口。保留真实 CLI 逻辑，阶段统计只写入父进程采集管道。"""
import json
import resource
from pathlib import Path
from time import monotonic
from unittest.mock import patch

from kb_scanner import cli
from kb_scanner.intermediate import CURRENT
from kb_scanner.working_set import resident, tree_resident
from kb_scanner.pipeline.application import ScanApplication
from kb_scanner.pipeline.default import create_default_profile
from kb_scanner.pipeline.orchestrator import StagedPipelineRunner
from kb_scanner.pipeline.profile import ApplicationProfile
from tests.performance.observation import observe


def container_memory(read=Path.read_text):
    """cgroup 值仅作观测。文件不可读或无限额时保留空值。"""
    def read_number(*paths):
        for path in paths:
            try:
                value = read(Path("/sys/fs/cgroup") / path).strip()
                return int(value) if value.isdecimal() else None
            except OSError:
                continue
        return None
    return {"current":read_number("memory.current","memory/memory.usage_in_bytes"),
            "peak":read_number("memory.peak","memory/memory.max_usage_in_bytes"),
            "limit":read_number("memory.max","memory/memory.limit_in_bytes")}


def metrics(event):
    store = CURRENT.get()
    rss, vsz = resident()
    cache = store.budget.cache
    tree_rss, tree_virtual = tree_resident()
    return dict(event, timestamp=monotonic(), rss=rss, vsz=vsz,
                treeRss=tree_rss, treeVsz=tree_virtual, containerMemory=container_memory(),
                baseline=store.budget.baseline, reservations=store.budget.peak_held.copy(),
                pressure=store.budget.pressure, reclaims=store.budget.reclaims,
                peakVsz=store.budget.peak_vsz, highRss=store.budget.peak_rss,
                peakKiB=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss,
                batch=store.budget.batch, limit=store.budget.limit,
                written=store.written, commits=store.commits, cached=cache.used,
                hits=cache.hits, misses=cache.misses, evictions=cache.evictions,
                scratch=sum(path.stat().st_size for path in store.path.iterdir()))


def emit(event):
    print(json.dumps(metrics(event), sort_keys=True), flush=True)


def application():
    runner = StagedPipelineRunner(observe(create_default_profile(), emit))
    return ScanApplication(ApplicationProfile(cli.StagedContextFactory(), runner))


def main():
    with patch.object(cli, "create_default_application", application):
        return cli.main()


if __name__ == "__main__":
    raise SystemExit(main())
