"""构建输入的工作区收集：在 C/C++ 工作区之上补充构建系统文件。

workspace 阶段：源码和 Makefile/configure/CMakeLists/RPM spec 等构建输入
共享一次可剪枝遍历，进入排除目录前停止，并拒绝逃逸路径。
"""
from __future__ import annotations

from pathlib import PurePosixPath

from ...core import ScanContext, StageResult, WorkspaceSnapshot
from ..cpp.workspace import CppWorkspaceCollector
from .vocabulary import BuildInputKind


_MAKE_NAMES = frozenset({"makefile", "gnumakefile", "bsdmakefile"})


def build_input_kind(path: str) -> BuildInputKind | None:
    """按相对路径（文件名 + 目录部件）判定构建输入类型；非构建文件返回 None。

    判定规则按优先级排列：Makefile 家族 → configure 脚本 → .m4 →
    compile_commands.json → ctest 元数据 → meson introspection →
    CMake FileAPI reply → CMakeLists/.cmake 源码 → RPM spec。
    路径分隔符统一为 POSIX 风格，比较不分大小写。
    """
    normalized = path.replace("\\", "/")
    name = PurePosixPath(normalized).name
    lowered = name.lower()
    parts = {part.lower() for part in PurePosixPath(normalized).parts}
    if lowered in _MAKE_NAMES or lowered.endswith(".mk") or lowered.startswith("makefile."):
        return BuildInputKind.MAKE
    if lowered in {"configure", "config.sub", "config.guess"}:
        return BuildInputKind.SHELL
    if lowered == "configure.ac" or lowered.endswith(".m4"):
        return BuildInputKind.M4
    if lowered == "compile_commands.json":
        return BuildInputKind.COMPILATION_DATABASE
    if lowered == "ctesttestfile.cmake" or lowered.startswith("ctest") and lowered.endswith(".json"):
        return BuildInputKind.CTEST
    if "meson-info" in parts and lowered.startswith("intro-") and lowered.endswith(".json"):
        return BuildInputKind.MESON
    if ".cmake" in parts and "reply" in parts and lowered.endswith(".json"):
        return BuildInputKind.CMAKE
    if lowered == "cmakelists.txt" or lowered.endswith(".cmake"):
        return BuildInputKind.CMAKE_SOURCE
    if lowered.endswith(".spec"):
        return BuildInputKind.RPM
    if lowered in {".goreleaser.yml", ".goreleaser.yaml"}:
        return BuildInputKind.GORELEASER
    return None


def is_build_input(path: str) -> bool:
    """判断路径是否属于任一构建输入类型。"""
    return build_input_kind(path) is not None


class ProjectWorkspaceCollector:
    """工作区收集器：合并 C/C++ 源文件清单与构建输入清单。

    位于 workspace 阶段。不变量：输出 files 恒为排序后的 POSIX 相对
    路径元组；符号链接解析后逃逸出输入根的路径一律跳过并记 WARNING。
    """

    __slots__ = ("_cpp",)

    def __init__(self, cpp: CppWorkspaceCollector | None = None) -> None:
        """cpp 参数可注入自定义 C/C++ 收集器（测试用），默认全新实例。"""
        self._cpp = cpp or CppWorkspaceCollector()

    def collect(self, context: ScanContext) -> StageResult[WorkspaceSnapshot]:
        """通过共同收集器一次枚举源码和构建输入。"""
        return self._cpp.collect(context, extra_supported=is_build_input)
