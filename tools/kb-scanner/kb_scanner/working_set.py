"""单次运行的资源账户。逻辑余额和操作系统实测水位分别约束分配。"""
from collections import OrderedDict
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
import os
import sys

MIB = 1024 * 1024
DEFAULT_MIB = 2048


class ResourceFailure(RuntimeError):
    """仅传播固定诊断码，不携带原始文件名或数据库异常。"""


def configured_limit():
    raw = os.environ.get("KB_SCANNER_MEMORY_LIMIT_MIB", str(DEFAULT_MIB))
    if not raw.isascii() or not raw.isdecimal() or int(raw) > sys.maxsize // MIB:
        raise ValueError("invalid memory budget")
    return int(raw)


def resident():
    """Linux statm 的前两列为地址空间、常驻页。不可用时保留空值。"""
    try:
        virtual, rss = Path("/proc/self/statm").read_bytes().split()[:2]
        page = os.sysconf("SC_PAGE_SIZE")
        return int(rss) * page, int(virtual) * page
    except (OSError, ValueError, AttributeError):
        return None, None


def effective_limit(requested):
    amount = (requested or DEFAULT_MIB) * MIB
    try:
        import resource
        soft, hard = resource.getrlimit(resource.RLIMIT_AS)
    except (ImportError, OSError, ValueError):
        return amount
    return min(value for value in (amount, soft, hard) if value >= 0)


def tree_resident(read=Path.read_text):
    """主进程和活跃子进程合计；无法观测时不把未知的驻留量写成零。"""
    rss, vsz = resident()
    if rss is None or vsz is None:
        return rss, vsz
    pid = os.getpid()
    seen, pending = set(), [pid]
    try:
        while pending:
            current = pending.pop()
            if current in seen:
                continue
            seen.add(current)
            root = Path("/proc") / str(current)
            try:
                if current != pid:
                    virtual, pages = map(int, read(root / "statm").split()[:2])
                    rss += pages * os.sysconf("SC_PAGE_SIZE")
                    vsz += virtual * os.sysconf("SC_PAGE_SIZE")
                pending.extend(map(int, read(root / "task" / str(current) / "children").split()))
            except FileNotFoundError:
                continue
    except (ValueError, OSError):
        return resident()
    return rss, vsz


@dataclass(slots=True)
class _Entry:
    value: object
    weight: int
    pins: int = 0


class WeightedLRU:
    """缓存仅接收已提交的不可变投影，独立键须包含代次。"""

    def __init__(self, capacity):
        self.capacity = capacity
        self.entries = OrderedDict()
        self.used = self.hits = self.misses = self.evictions = 0

    def reusable(self, weight, repeats, rebuild):
        """冷流不准入。大而廉价的对象至少再命中一次才提升。"""
        return (0 <= weight <= self.capacity // 32 and repeats >= 1
                and (rebuild >= weight // 16 or repeats >= 2))

    def trim(self, target=0):
        # 按热度寻找可释放项，不复制全部键，也不驱逐借出的对象。
        while self.used > target:
            victim = next((k for k, v in self.entries.items() if not v.pins), None)
            if victim is None:
                break
            self.used -= self.entries.pop(victim).weight
            self.evictions += 1

    @contextmanager
    def borrow(self, key, load, weight):
        if key in self.entries:
            self.hits += 1
            entry = self.entries[key]
            self.entries.move_to_end(key)
        else:
            self.misses += 1
            # weight 包含解码对象及引用的保守估计。大对象应由调用方分块。
            cost = weight + sys.getsizeof(key) + 256
            if weight < 0 or cost > self.capacity:
                raise ResourceFailure("working-set-exhausted")
            if self.used + cost > self.capacity:
                self.trim(min(self.capacity * 3 // 4, self.capacity - cost))
            if self.used + cost > self.capacity:
                raise ResourceFailure("working-set-exhausted")
            entry = _Entry(load(), cost)
            self.entries[key] = entry
            self.used += cost
        entry.pins += 1
        try:
            yield entry.value
        finally:
            entry.pins -= 1


class MemoryBudget:
    """按阶段借用，所有工作区共享同一上限。"""

    # 仅在同输入的多轮对照证实收益后才提高默认借额。
    analyzer_extra = 0

    def __init__(self, limit, sample=tree_resident):
        self.limit = limit
        self.target = limit * 3 // 4
        self.sample = sample
        rss, vsz = sample()
        self.peak_rss, self.peak_vsz = rss, vsz
        self.baseline = rss if rss is not None else 64 * MIB
        self.available = self.target - self.baseline
        if self.available < 16 * MIB or (vsz or 0) + 16 * MIB >= limit:
            raise ResourceFailure("working-set-exhausted")
        self.shares = {k: self.available * n // 100 for k, n in
                       (("parse", 25), ("cache", 30), ("sqlite", 10), ("analysis", 25), ("io", 10))}
        self.cache = WeightedLRU(self.shares["cache"])
        self.borrowed = 0
        self.loan = self.peak_loan = self.returned = 0
        self.held = dict.fromkeys(self.shares, 0)
        self.peak_held = self.held.copy()
        self.reclaims = 0
        self.pressure = False
        self.batch = self.max_batch = min(4 * MIB, self.shares["io"] // 2)

    @staticmethod
    def container_room():
        try:
            root = Path("/sys/fs/cgroup")
            return int((root / "memory.max").read_text()) - int((root / "memory.current").read_text())
        except (OSError, ValueError):
            return 0

    def _return_loan(self):
        self.cache.capacity -= self.loan
        self.returned += self.loan
        self.loan = 0
        self.cache.trim(self.cache.capacity)

    @contextmanager
    def analyzer_window(self):
        # 预留统计键本身的开销。借额只扩大容量，真实驻留仍由 cache.used 计费。
        with self.reserve(min(MIB, self.shares["cache"] // 32), "analysis"):
            if self.analyzer_extra and not self.pressure and self.held["parse"] < self.shares["parse"]:
                rss, vsz = self.sample()
                if rss is not None and vsz is not None:
                    spare = max(self.limit // 16, 2 * self.max_batch)
                    room = min(self.available - self.borrowed - self.cache.capacity,
                               self.limit * 65 // 100 - rss, self.limit * 9 // 10 - vsz,
                               self.container_room()) - spare
                    self.loan = max(0, min(room, self.shares["parse"] - self.held["parse"], self.analyzer_extra, self.limit // 16))
                    self.peak_loan = max(self.peak_loan, self.loan)
                    self.cache.capacity += self.loan
            try:
                yield
            finally:
                self._return_loan()

    def observe(self, needed=0):
        rss, vsz = self.sample()
        if rss is not None:
            self.peak_rss = max(self.peak_rss or 0, rss)
        if vsz is not None:
            self.peak_vsz = max(self.peak_vsz or 0, vsz)
        occupied = (rss if rss is not None else self.baseline) + needed
        address = (vsz or 0) + needed
        if self.loan and (rss is None or vsz is None or self.container_room() <= needed + self.limit // 16
                          or occupied * 100 >= self.limit * 65 or address * 10 >= self.limit * 9):
            self._return_loan()
        if occupied * 100 >= self.limit * 65 or address * 10 >= self.limit * 9:
            self.reclaims += 1
            self.pressure = True
            self.cache.trim()
            self.batch = max(65536, self.batch // 2)
        elif occupied * 100 < self.limit * 55 and address * 10 < self.limit * 8:
            self.pressure = False
            self.batch = self.max_batch
        return occupied <= self.target and address + max(4 * MIB, self.limit // 32) < self.limit

    def admit(self, needed=0):
        if needed < 0:
            raise ValueError("negative reservation")
        for _ in range(2):
            if self.observe(needed) and self.borrowed + self.cache.used + needed <= self.available:
                return
            self.cache.trim()
        raise ResourceFailure("working-set-exhausted")

    def checkpoint(self):
        """在阶段切换时刷新实际水位，避免下游继续消耗诊断预留。"""
        self.admit()
        if self.pressure:
            self.cache.trim()

    @contextmanager
    def reserve(self, needed, category="analysis"):
        # 配额是共享账户中的计划额。闲置部分可借用，不能越过总预算和实际水位。
        self.admit(needed)
        self.held[category] += needed
        self.peak_held[category] = max(self.peak_held[category], self.held[category])
        self.borrowed += needed
        try:
            yield
        finally:
            self.borrowed -= needed
            self.held[category] -= needed
