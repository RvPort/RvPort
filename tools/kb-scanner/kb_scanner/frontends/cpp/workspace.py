"""C/C++ workspace 阶段：发现输入文件并产出 WorkspaceSnapshot。

kb-scanner 八阶段流水线的第一阶段（workspace）：枚举输入目录下所有
受支持的 C/C++ 源文件与头文件，应用排除规则，并防御符号链接逃逸
（解析后必须仍位于项目根内）。产出排序去重后的相对路径清单。
"""
from __future__ import annotations

from pathlib import Path
from ...normalization.known_headers import STANDARD_HEADERS

from ...core import (
    ScanContext,
    StageResult,
    WorkspaceSnapshot,
)


C_SUFFIXES = frozenset({".c"})
CPP_SUFFIXES = frozenset({".cc", ".cpp", ".cxx"})
HEADER_SUFFIXES = frozenset({".h", ".hh", ".hpp", ".hxx", ".inc"})
# 汇编输入后缀（与 frontends/asm/vocabulary.ASM_SUFFIXES 一致；.inc 保持 C 头语义不列入）。
ASM_SUFFIXES = frozenset({".s", ".S", ".asm"})
# Rust/Go/Java/Python 输入后缀（与 frontends/{rust,go,java,python}/vocabulary 的后缀集一致）。
RUST_SUFFIXES = frozenset({".rs"})
GO_SUFFIXES = frozenset({".go"})
JAVA_SUFFIXES = frozenset({".java"})
PY_SUFFIXES = frozenset({".py"})
PYX_SUFFIXES = frozenset({".pyx"})
SUPPORTED_SUFFIXES = C_SUFFIXES | CPP_SUFFIXES | HEADER_SUFFIXES


class CppWorkspaceCollector:
    """workspace 阶段收集器：只发现文件，不读取内容、不解析语法。

    不变量：files 中的路径都是 POSIX 风格相对路径，且已按字典序排序
    去重；任何解析后逃逸出项目根的路径都会被跳过并记录诊断。
    """

    __slots__ = ()

    def collect(self, context: ScanContext, *, extra_supported=None) -> StageResult[WorkspaceSnapshot]:
        """源码与构建输入共享一次剪枝遍历。"""
        from ...discovery import discover
        return discover(context, lambda relative: _is_supported(Path(relative), context.languages)
                        or bool(extra_supported and extra_supported(relative)))


def language_candidates_for_path(path: str, languages: tuple[str, ...] = ("c", "cpp")) -> tuple[str, ...]:
    """按后缀推断语言候选：.c→c，.cc/.cpp/.cxx→cpp，头文件→两者皆可，
    .s/.S/.asm→asm、.rs→rust、.go→go、.java→java、.py/.pyx→python（汇编/Rust/Go/Java/Python 输入域，默认不启用，opt-in）。

    返回值会与 context.languages（启用的语言开关）取交集；后缀不识别
    或语言未启用时返回空元组（该文件不受支持）。
    """
    enabled = set(languages)
    suffix = Path(path).suffix.lower()
    if suffix in C_SUFFIXES:
        return ("c",) if "c" in enabled else ()
    if suffix in CPP_SUFFIXES:
        return ("cpp",) if "cpp" in enabled else ()
    if suffix in HEADER_SUFFIXES or Path(path).name in STANDARD_HEADERS:
        return tuple(item for item in ("c", "cpp") if item in enabled)
    if suffix in ASM_SUFFIXES:
        return ("asm",) if "asm" in enabled else ()
    if suffix in RUST_SUFFIXES:
        return ("rust",) if "rust" in enabled else ()
    if suffix in GO_SUFFIXES:
        return ("go",) if "go" in enabled else ()
    if suffix in JAVA_SUFFIXES:
        return ("java",) if "java" in enabled else ()
    if suffix in PY_SUFFIXES | PYX_SUFFIXES:
        return ("python",) if "python" in enabled else ()
    return ()


def _is_supported(path: Path, languages: tuple[str, ...]) -> bool:
    """文件是否为受支持且语言已启用的 C/C++ 源/头文件。"""
    return bool(language_candidates_for_path(path.name, languages))
