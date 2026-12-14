"""扫描目标范围：目录段规则与根相对路径规则，禁止隐式 glob。"""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
from dataclasses import dataclass, field


SCOPE_EXTENSION = "org.rvport.kb-scanner.scan-scope"


def _normalize(value: str, *, directory: bool = False) -> str:
    if not isinstance(value, str):
        raise ValueError("Exclusion rules must be strings")
    if any(ord(char) < 32 or ord(char) == 127 for char in value):
        raise ValueError("Exclusion rule contains a control character")
    value = value.strip().replace("\\", "/")
    if not value or value.startswith("/") or any(char in value for char in ":*?[],"):
        raise ValueError("Exclusion rule must be a relative literal path")
    parts = value.split("/")
    if ".." in parts or directory and (len(parts) != 1 or value == "."):
        raise ValueError("Invalid exclusion directory or parent traversal")
    normalized = "/".join(part for part in parts if part not in {"", "."})
    if not normalized or len(normalized.encode("utf-8")) > (255 if directory else 4096):
        raise ValueError("Exclusion rule is empty or too long")
    return normalized


@dataclass(frozen=True, slots=True)
class ExclusionPolicy:
    names: tuple[str, ...] = ()
    paths: tuple[str, ...] = ()
    _names: frozenset[str] = field(init=False, repr=False)
    _paths: frozenset[str] = field(init=False, repr=False)

    def __post_init__(self) -> None:
        if isinstance(self.names, str) or isinstance(self.paths, str):
            raise ValueError("Exclusion collections must contain individual rules")
        if len(self.names) + len(self.paths) > 4096:
            raise ValueError("Too many exclusion rules (maximum 4096)")
        names = tuple(sorted({_normalize(value, directory=True) for value in self.names}))
        paths = tuple(sorted({_normalize(value) for value in self.paths}))
        if sum(len(value.encode("utf-8")) + 1 for value in (*names, *paths)) > 131072:
            raise ValueError("Exclusion rules exceed 128 KiB")
        object.__setattr__(self, "names", names)
        object.__setattr__(self, "paths", paths)
        object.__setattr__(self, "_names", frozenset(names))
        object.__setattr__(self, "_paths", frozenset(paths))

    def matches(self, relative: str, *, directory: bool = False) -> bool:
        return bool(self.matched_rules(relative, directory=directory))

    def matched_rules(self, relative: str, *, directory: bool = False) -> set[str]:
        parts = relative.replace("\\", "/").split("/")
        names = {"name:" + part for part in (parts if directory else parts[:-1]) if part in self._names}
        prefixes = ("/".join(parts[:end]) for end in range(1, len(parts) + 1))
        return names | {"path:" + prefix for prefix in prefixes if prefix in self._paths}

    def digest(self) -> str:
        payload = {"version": "kb-exclusion-v1", "directoryNames": self.names, "relativePaths": self.paths}
        return hashlib.sha256(json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def compilation_entry_allowed(entry, database: Path, root: Path, policy: ExclusionPolicy, authorized=None) -> bool:
    """编译条目必须同时满足词法路径、解析路径及已有目标授权，坏结构交给原诊断。"""
    if not isinstance(entry, dict) or not isinstance(entry.get("file"), str):
        return True
    directory = Path(str(entry.get("directory") or database.parent))
    if not directory.is_absolute():
        directory = database.parent / directory
    source = directory / entry["file"]
    try:
        lexical = Path(os.path.abspath(source)).relative_to(root).as_posix()
        resolved = source.resolve().relative_to(root).as_posix()
    except (OSError, ValueError, RuntimeError):
        return False
    return (not policy.matches(lexical) and not policy.matches(resolved)
            and (authorized is None or lexical in authorized))
