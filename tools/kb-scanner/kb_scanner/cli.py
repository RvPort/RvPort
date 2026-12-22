"""命令行入口：定义 scan / validate-rules / list-rules / version 子命令并分发。

scan 子命令把 argparse 参数转换成 ScanRequest 交给默认流水线应用执行；
validate-rules 与 list-rules 用于在发布前校验规则包（bundle）的完整性。
"""

from __future__ import annotations

import argparse
from pathlib import Path

from . import __version__
from .adapters.cli import StagedContextFactory, scan_request_from_namespace
from .bundle import BundleError, load_bundle_descriptor
from .core import ScanRequest
from .knowledge import GeneratedFactsKnowledgeProvider
from .pipeline.default import create_default_application
from .projection import DEFAULT_PROJECTION_POLICY
from .failure_diagnostics import ACTIVE, DiagnosticSession, observe, classify
from .working_set import MemoryBudget, ResourceFailure, configured_limit, effective_limit
from .scratch import scratch
from .intermediate import IntermediateStore


def main(argv: list[str] | None = None) -> int:
    """构建参数解析器并分发子命令。

    argv 为 None 时读取 sys.argv；返回进程退出码（0 成功，非 0 失败）。
    """
    parser = argparse.ArgumentParser(prog="kb-scanner")
    subparsers = parser.add_subparsers(dest="command", required=True)

    scan = subparsers.add_parser("scan", help="执行扫描")
    scan.add_argument("--input", required=True)
    scan.add_argument("--language", default="c,cpp")
    scan.add_argument("--rules", required=True)
    scan.add_argument("--compile-commands")
    scan.add_argument("--exclude", default=".git,build", help="逗号分隔的任意层级目录名；空值关闭默认排除，大小写敏感，不支持 glob")
    scan.add_argument(
        "--exclude-path",
        action="append",
        default=[],
        help="按项目根目录下的精确文件或目录子树排除，进入目录前剪枝，可重复传入；例如 --exclude-path third_party/simd --exclude-path vendor/foo",
    )
    scan.add_argument("--output", required=True)
    scan.add_argument("--format", default="json,html")
    scan.add_argument("--context-infer", choices=["auto", "off"], default="auto")
    scan.add_argument("--target-arch", default="riscv64")
    scan.add_argument(
        "--source-arch", choices=["x86", "arm64"], default="x86",
        help="源架构族：决定装载哪族知识词表与检测器定义；默认 x86",
    )
    scan.add_argument("--include-inactive-branches", action="store_true")
    scan.add_argument("--no-comment-hints", action="store_true", help="关闭注释中的架构线索扫描")
    scan.add_argument("--locale", default="zh-CN")
    scan.add_argument(
        "--schema-version", choices=["1.0", "2.0", "3.0"], default="2.0",
        help="输出合同版本；默认 2.0，可选 1.0 或位置引用版 3.0",
    )

    validate = subparsers.add_parser("validate-rules", help="校验规则包")
    validate.add_argument("--rules", required=True)

    list_rules_parser = subparsers.add_parser("list-rules", help="列出规则")
    list_rules_parser.add_argument("--rules", required=True)

    subparsers.add_parser("version", help="显示版本")

    args = parser.parse_args(argv)
    if args.command == "scan":
        return run_scan(args)
    if args.command == "validate-rules":
        return validate_rules(Path(args.rules))
    if args.command == "list-rules":
        return list_rules(Path(args.rules))
    if args.command == "version":
        print(__version__)
        return 0
    return 2


def _apply_memory_budget() -> tuple[str, ...]:
    """沿用配置设置 RLIMIT_AS soft limit，记录实际应用事实。

    默认 2048 MiB。0 不新增系统限额，内部预算仍有上限。保留父进程硬限制。
    地址空间、常驻页与容器用量分别记录，MemoryError 不能证明发生了容器 OOM。
    """
    limit_mib = configured_limit()
    session = ACTIVE.get()
    if session is not None:
        session.memory["configuredLimitMib"] = limit_mib
    try:
        import resource
    except ImportError:
        if session is not None:
            session.memory["applied"] = False
        return ("memory-budget-unapplied",)
    if limit_mib <= 0:
        if session is not None:
            session.memory["applied"] = False
        return ("memory-budget-disabled",)
    limit_bytes = limit_mib * 1024 * 1024
    try:
        soft, hard = resource.getrlimit(resource.RLIMIT_AS)
        # 保留既有策略：配置值受父进程 hard limit 约束。
        effective = min(limit_bytes, hard if hard != resource.RLIM_INFINITY else limit_bytes)
        resource.setrlimit(resource.RLIMIT_AS, (effective, hard))
        if session is not None:
            session.memory.update(applied=True, effectiveAddressSpaceLimitBytes=effective)
    except (ValueError, OSError):
        # 容器环境可能禁止调低（比如父进程限制更小）——尽力而为，不阻断扫描。
        if session is not None:
            session.memory["applied"] = False
        return ("memory-budget-unapplied",)
    return ("memory-budget-applied", str(limit_mib))


def run_scan(args: argparse.Namespace) -> int:
    """执行 scan 子命令：组装默认应用并运行扫描，返回退出码。"""
    session = DiagnosticSession()
    from . import progress
    token = ACTIVE.set(session)
    live_token = progress.begin(session.attempt)
    try:
        budget_notes = _apply_memory_budget()
        session.emit("scan-started")
        if budget_notes[0] != "memory-budget-applied":
            session.emit(budget_notes[0])
        observe("context")
        request = scan_request_from_namespace(args)
        budget = MemoryBudget(effective_limit(session.memory["configuredLimitMib"]))
        with scratch((request.input_path, request.output_path, request.rules_path), session.emit) as directory:
            with IntermediateStore(directory, budget):
                result = create_default_application().run(request)
        session.result(result)
        return result.exit_code
    except ResourceFailure as exc:
        session.emit(str(exc), fatal=True)
        return 2
    except MemoryError:
        session.emit("pipeline.memory-budget-exceeded", fatal=True, exception_type="MemoryError")
        return 2
    except Exception as exc:  # noqa: BLE001 - CLI 失败仅输出安全模板
        session.emit(classify("", session.stage), fatal=True, exception_type=type(exc).__name__)
        return 2
    finally:
        progress.CURRENT.reset(live_token)
        ACTIVE.reset(token)


def validate_rules(rule_dir: Path) -> int:
    """校验规则包：清单结构、知识清单哈希、投影策略完整性。

    依次执行：加载 bundle 描述符（含哈希校验）→ 构建 workspace 上下文 →
    加载生成事实知识包 → 校验默认投影策略完整性；任一步失败即返回 1。
    """
    try:
        descriptor = load_bundle_descriptor(rule_dir)
    except BundleError as exc:
        print(f"规则包无效: {exc}")
        return 1
    request = ScanRequest(str(rule_dir), str(rule_dir), str(rule_dir))
    context = StagedContextFactory().build(request)
    if context.value is None:
        for item in context.diagnostics:
            print(item.message)
        return 1
    knowledge = GeneratedFactsKnowledgeProvider().load(context.value)
    for item in knowledge.diagnostics:
        print(item.message)
    missing = DEFAULT_PROJECTION_POLICY.validate_completeness()
    if missing:
        print(f"投影策略缺少: {', '.join(missing)}")
        return 1
    print(f"规则数量: {len(DEFAULT_PROJECTION_POLICY.rule_ids)}")
    print(f"知识包: {descriptor.rule_pack_id}@{descriptor.rule_pack_version}")
    return 0 if knowledge.value is not None else 1


def list_rules(rule_dir: Path) -> int:
    """列出规则包内全部规则 ID（先经 validate_rules 校验通过才输出）。"""
    if validate_rules(rule_dir) != 0:
        return 1
    for rule_id in DEFAULT_PROJECTION_POLICY.rule_ids:
        print(f"{rule_id}\tcode-owned\tversion={DEFAULT_PROJECTION_POLICY.version}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
