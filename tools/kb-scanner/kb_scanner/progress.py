"""Managed CLI progress. One bounded nonblocking pipe write per event."""
import json
import os
import stat
import time
from contextvars import ContextVar

from .working_set import resident

CURRENT = ContextVar("scan_progress", default=None)
PREFIX = b"RVPORT_KB_PROGRESS "
LIMIT = 2048


def send(data):
    # Separate open file description: never change stderr's flags. A pipe
    # write <= PIPE_BUF is all-or-nothing, even when diagnostics share it.
    if len(data) > LIMIT:
        return
    mode = os.fstat(2).st_mode
    if stat.S_ISFIFO(mode):
        fd = os.open("/proc/self/fd/2", os.O_WRONLY | os.O_NONBLOCK)
        try:
            os.write(fd, data)
        finally:
            os.close(fd)
    elif stat.S_ISREG(mode):
        os.write(2, data)


class Progress:
    def __init__(self, attempt):
        self.attempt = attempt
        self.seq = 0
        self.step = None
        self.started = time.monotonic_ns()
        self.last = self.started
        self.count = {}

    def emit(self, kind, now):
        self.seq += 1
        record = dict(schemaVersion="kb-progress-v1", attemptId=self.attempt,
                      seq=self.seq, kind=kind, stage=self.step[0],
                      elapsedMs=(now-self.started)//1_000_000,
                      stageElapsedMs=(now-self.since)//1_000_000, **self.count)
        if self.step[1]:
            record["substage"] = self.step[1]
        rss, _ = resident()
        if rss is not None:
            record["rssBytes"] = rss
        send(PREFIX + json.dumps(record, separators=(",", ":")).encode() + b"\n")

    def change(self, stage, sub):
        now = time.monotonic_ns()
        # 细分阶段接管父级观测。此刻父级仍在运行，不能提前报告成功。
        nested = stage == "analyzer" and (
            self.step == ("analyzer", None)
            or self.step == ("analyzer", "evidence_graph") and sub in ("entity_index", "relations", "proof_paths")
        )
        if self.step and not nested:
            self.emit("finish", now)
        self.count = {}
        self.since = self.last = now
        self.step = (stage, sub) if stage else None
        if self.step:
            self.emit("start", now)

    def advance(self, unit, amount):
        if not self.step:
            return
        self.count["unit"] = unit
        self.count["processed"] = self.count.get("processed", 0) + amount
        now = time.monotonic_ns()
        if now - self.last >= 30_000_000_000:
            self.last = now
            self.emit("pulse", now)


def begin(attempt):
    enabled = attempt and os.environ.get("KB_SCANNER_PROGRESS_VERSION") == "1"
    return CURRENT.set(Progress(attempt) if enabled else None)


def step(stage=None, sub=None):
    state = CURRENT.get()
    if state:
        try:
            state.change(stage, sub)
        except (MemoryError, OSError, ValueError):
            state.step = None


def advance(unit, amount=1, *, only=None):
    state = CURRENT.get()
    if state and (only is None or state.step and only in state.step):
        try:
            state.advance(unit, amount)
        except (MemoryError, OSError, ValueError):
            pass
