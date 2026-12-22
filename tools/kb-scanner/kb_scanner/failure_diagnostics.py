"""独立于扫描结果的有界诊断通道；只输出安全模板和观测事实。"""
from __future__ import annotations

from contextvars import ContextVar
import json
import os
import re
import sys
import time
from uuid import UUID

PREFIX = "RVPORT_KB_DIAGNOSTIC "
MAX_RECORD = 16 * 1024
MAX_TOTAL = 64 * 1024
MAX_COUNT = 32
ACTIVE: ContextVar[DiagnosticSession | None] = ContextVar("kb_diagnostics", default=None)
STAGES = frozenset(("cli", "context", "workspace", "knowledge", "frontend", "normalizer",
    "analyzer", "detector", "classifier", "assessor", "projector", "unknown"))
RESOURCE_MESSAGES = {
    "scratch-cancelled": ("扫描收到终止请求，已停止处理。", "The scan stopped after a termination request."),
    "working-set-exhausted": ("扫描工作集超过可用预算，缩批后仍无法继续。", "Insufficient working memory after batch reduction."),
    "scratch-full": ("扫描临时磁盘空间不足。", "Insufficient scan scratch space."),
    "scratch-unavailable": ("无法创建独立扫描临时目录。", "Cannot create isolated scan scratch directory."),
    "scratch-io": ("扫描中间数据读写失败。", "Scan intermediate storage I/O failed."),
    "scratch-invalid": ("扫描中间数据校验失败。", "Scan intermediate data failed validation."),
    "scratch-cleanup": ("扫描临时目录清理未完成。", "Scan scratch directory cleanup incomplete."),
}
MESSAGES = {
    **RESOURCE_MESSAGES,
    "pipeline.memory-budget-exceeded": ("扫描发生内存分配失败。", "The scan encountered a memory allocation failure."),
    "input-invalid": ("扫描输入或预算配置无效。", "Scan input or budget configuration is invalid."),
    "rules-invalid": ("扫描规则不可用或无效。", "Scan rules are unavailable or invalid."),
    "frontend-failed": ("源码解析阶段失败。", "Source parsing failed."),
    "output-write-failed": ("扫描结果投影或写入失败。", "Scan result projection or writing failed."),
    "internal-error": ("扫描工具内部执行失败。", "The scanner encountered an internal execution failure."),
    "memory-budget-unapplied": ("未能应用扫描地址空间限制。", "The scan address-space limit could not be applied."),
    "memory-budget-disabled": ("未设置新的扫描地址空间限制。", "No new scan address-space limit was set."),
    "scan-started": ("扫描进程已启动。", "The scan process has started."),
}


def observe(stage: str, relative_path: str | None = None, processed: int | None = None,
            total: int | None = None) -> None:
    """复用已有阶段/遍历观测，不发逐文件日志，不重新遍历目录。"""
    session = ACTIVE.get()
    if session is not None:
        session.stage = stage if stage in STAGES else "unknown"
        session.last_file = relative_path
        session.processed, session.total = processed, total


def classify(code: str, stage: str) -> str:
    if code == "pipeline.memory-budget-exceeded" or code in RESOURCE_MESSAGES:
        return code
    if stage.startswith("projector") or code.startswith("projection."):
        return "output-write-failed"
    if stage.startswith("frontend"):
        return "frontend-failed"
    if stage.startswith("knowledge") or code == "context.bundle-invalid" or code.startswith(("rules", "bundle", "knowledge")):
        return "rules-invalid"
    if stage in {"context", "workspace", "cli"}:
        return "input-invalid"
    return "internal-error"


class DiagnosticSession:
    """单次 CLI 的诊断预算；原始异常文本和结果对象不会进入编码器。"""

    def __init__(self, stream=None, clock=time.monotonic):
        self.stream = stream if stream is not None else sys.stderr
        self.clock, self.started = clock, clock()
        self.stage, self.last_file = "cli", None
        self.processed = self.total = None
        self.memory = {"configuredLimitMib": None, "applied": None,
                       "effectiveAddressSpaceLimitBytes": None}
        self.count = self.size = 0
        self.truncated = False
        try:
            self.attempt = str(UUID(os.environ.get("KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID", "")))
        except ValueError:
            self.attempt = None
        # 在进入受限分析前预建最小记录；紧急路径不再复制异常或构建 JSON。
        self.emergency = self._encode({"schemaVersion": "kb-diagnostic-v1", "attemptId": self.attempt,
            "code": "pipeline.memory-budget-exceeded", "severity": "FATAL", "stage": "unknown",
            "exceptionType": "MemoryError", "message": MESSAGES["pipeline.memory-budget-exceeded"][0],
            "message_en": MESSAGES["pipeline.memory-budget-exceeded"][1], "diagnosticIncomplete": True})
        self.fallback = self._encode({"schemaVersion": "kb-diagnostic-v1", "attemptId": self.attempt,
            "code": "internal-error", "severity": "FATAL", "stage": "unknown",
            "message": MESSAGES["internal-error"][0], "message_en": MESSAGES["internal-error"][1],
            "diagnosticIncomplete": True})

    @staticmethod
    def _encode(record):
        return PREFIX + json.dumps(record, ensure_ascii=True, separators=(",", ":")) + "\n"

    def emit(self, code: str, *, fatal=False, exception_type: str | None = None) -> None:
        if code not in MESSAGES:
            code = "internal-error"
        attempted_write = False
        try:
            record = {"schemaVersion": "kb-diagnostic-v1", "attemptId": self.attempt,
                "code": code, "severity": "FATAL" if fatal else "WARNING" if code.startswith(("memory-", "scratch-")) else "INFO",
                "stage": self.stage, "message": MESSAGES[code][0], "message_en": MESSAGES[code][1],
                "elapsedMs": max(0, int((self.clock() - self.started) * 1000)),
                "memory": self.memory, "truncated": self.truncated, "diagnosticIncomplete": False}
            if exception_type is not None:
                record["exceptionType"] = exception_type if exception_type in {"MemoryError", "OSError", "ValueError"} else "OTHER"
            path = self.last_file
            if isinstance(path, str) and len(path) <= 512 and re.fullmatch(r"[\w./ -]+", path) and not path.startswith("/") and ".." not in path.split("/"):
                record["lastObservedFile"] = path
            for key, value in (("processedFiles", self.processed), ("totalFiles", self.total)):
                if type(value) is int and value >= 0:
                    record[key] = value
            encoded = self._encode(record)
            length = len(encoded.encode("utf-8"))
            # 给终态保留一条和 MAX_RECORD 字节。
            if length > MAX_RECORD or self.count >= MAX_COUNT - (0 if fatal else 1) or self.size + length > MAX_TOTAL - (0 if fatal else MAX_RECORD):
                self.truncated = True
                return
            self.count += 1
            self.size += length
            attempted_write = True
            self.stream.write(encoded)
            self.stream.flush()
        except (MemoryError, OSError, ValueError):
            # 写入已经开始时无法知道实际落盘的字节数，不能再次写出造成重复终态或突破上限。
            if fatal and not attempted_write:
                try:
                    fallback = self.emergency if code == "pipeline.memory-budget-exceeded" else self.fallback
                    if self.count >= MAX_COUNT or self.size + len(fallback) > MAX_TOTAL:
                        self.truncated = True
                        return
                    self.count += 1
                    self.size += len(fallback)
                    self.stream.write(fallback)
                    self.stream.flush()
                except (MemoryError, OSError, ValueError):
                    pass  # 无法输出时由调用者保存进程事实，不覆盖原退出状态。

    def result(self, result) -> None:
        if result.exit_code == 0:
            return
        selected = next((item for item in result.diagnostics if item.code == "pipeline.memory-budget-exceeded"), None)
        if selected is None:
            selected = next((item for item in result.diagnostics if item.affects_exit_code or item.severity.value in {"error", "fatal"}), None)
        code = classify(selected.code, selected.stage) if selected is not None else classify("", self.stage)
        if selected is not None and selected.stage.split(".")[0] in STAGES:
            self.stage = selected.stage.split(".")[0]
        self.emit(code, fatal=True, exception_type="MemoryError" if code == "pipeline.memory-budget-exceeded" else None)
