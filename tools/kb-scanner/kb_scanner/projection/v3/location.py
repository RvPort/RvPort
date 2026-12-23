"""只推导上下文可用性，避免构造窗口和高亮对象。"""
from ...core import SourceLocation
from ..v2.context import SourceContextProjector
from ..v2.models import Position, Source, SourceContext, Span
from ..v2.validation import V2ReferentialIntegrityValidator


class LocationState(SourceContext):
    def validate_state(self):
        if self.lines or self.highlights or (self.status == "complete") == bool(self.reasonCodes):
            raise ValueError("invalid location state")
        return self


class LocationProjector(SourceContextProjector):
    def __init__(self, manifest, **options):
        super().__init__(manifest.root, reader=manifest.read, **options)
        self.manifest = manifest

    def _project(self, source_span):
        path = source_span.start.path
        self.manifest.include(path)
        previous = self._memo.get(source_span)
        if previous is not None:
            return previous
        if path not in self._cache:
            try:
                text = self._reader(self._root / path)
            except UnicodeError:
                text = ""
            self._cache[path] = tuple(text.splitlines())
        lines = self._cache[path]
        start, end = source_span.start, source_span.end
        status, reasons = self._availability(lines, start, end)
        truncated = "context_budget_exceeded" in reasons
        # 字段在此单独校验。V2 的 Source 嵌套校验会再次强制要求窗口与高亮。
        source = Source.model_construct(file=path, span=_span(path, lines, start, end),
                        context=LocationState(status=status, reasonCodes=reasons,
                                              budget=self._budget(truncated)))
        self._memo.put(source_span, source, 4096 + 8 * len(path))
        return source

    def _availability(self, lines, start, end):
        if start.line > len(lines):
            return "unavailable", ("context_unavailable",)
        first, last = max(1, start.line - self._before), min(len(lines), end.line + self._after)
        stop = end.line - int(end.column == 1 and end.line > start.line)
        if last - first + 1 > self._max_lines or sum(map(len, lines[first-1:last])) > self._max_characters:
            return "partial", ("context_budget_exceeded",)
        if stop > len(lines) or (start.column or 1) > len(lines[start.line-1]) or not all(lines[start.line-1:stop]):
            return "partial", ("context_unavailable",)
        return "complete", ()


def _span(path, lines, start, end):
    # Tree-sitter 与 Clang 已使用字节列。构建解析器按字符计数，汇编末列为闭区间。
    name = path.rsplit("/", 1)[-1].lower()
    assembly = name.endswith((".s", ".asm"))
    build = name.startswith(("makefile", "gnumakefile", "cmakelists.", "meson.", ".goreleaser")) or name.endswith(
        (".cmake", ".sh", ".m4", ".ac", ".am", ".mk", ".spec", ".mak", ".in", ".wrap"))
    if name.endswith(".pyx") and start != end:
        # 旧 Cython 正则生产者把行字节偏移和缩进编码在 line 内，业务 ID 保持原值。
        offset = 1
        for number, line in enumerate(lines, 1):
            indent = len(line) - len(line.lstrip())
            if start.line == offset + indent:
                start = SourceLocation(path, number, len(line[:indent].encode()) + 1)
                end = SourceLocation(path, number, len(line.rstrip().encode()) + 1)
                break
            offset += len(line.encode()) + 1

    def position(point, extra):
        column = (point.column or 1) + extra
        if (assembly or build) and point.line <= len(lines):
            text = lines[point.line - 1]
            if column <= len(text) + 1:
                column = len(text[:column - 1].encode()) + 1
        return Position(line=point.line, column=column)
    return Span(start=position(start, 0), end=position(end, int(assembly and end != start)))


class ReferenceValidator(V2ReferentialIntegrityValidator):
    def __init__(self, manifest):
        super().__init__()
        self.manifest = manifest

    def _source(self, source):
        if source.file not in self.manifest.entries or source.context.lines or source.context.highlights:
            self._fail("source.not-fixed", source.file)

    def _chain(self, chain):
        self._unique((edge.id for edge in chain.edges), "chain.edge-id-unique")
        super()._chain(chain)
