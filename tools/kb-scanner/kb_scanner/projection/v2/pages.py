"""逐条验证并暂存 V2 视图。JSON、HTML 与日志复用同一轮原始证据投影。"""
import json
from types import SimpleNamespace

from ..candidates import category, VIEWS
from ..input_scope import scope_lines
from .models import Conclusion
from .memo import ProjectionMemo, source_weight
from .renderers import article_chunks, finding_line
from .validation import V2ReferentialIntegrityValidator, V2ValidationError


def coalesce(parts):
    buffer = bytearray()
    for part in parts:
        if len(buffer) + len(part) > 65536 and buffer:
            yield bytes(buffer)
            buffer.clear()
        if len(part) > 65536:
            yield part
        else:
            buffer.extend(part)
    if buffer:
        yield bytes(buffer)


def _json(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()


def _encoded(step, memo):
    # incoming 等扩展随路径而异，同一证据 ID 不能保证内容相同。
    if memo is None or step.extensions is not None or step.source is None:
        return _json(step.model_dump(mode="json", exclude_none=True))
    slot = id(step)
    prior = memo.get(slot)
    if prior is not None:
        return prior[1]
    data = _json(step.model_dump(mode="json", exclude_none=True))
    # 同时保留对象以防地址复用，计入强引用的成本。
    memo.put(slot, (step, data), source_weight(step.source) + 4096 + 5 * len(data))
    return data


def finding_chunks(model, split=("occurrences", "evidenceChain"), memo=None):
    data = model.model_dump(mode="json", exclude_none=True, exclude=set(split))
    yield b"{"
    for number, key in enumerate(sorted((*data, *split))):
        if number:
            yield b","
        yield _json(key) + b":"
        if key == "evidenceChain":
            yield from finding_chunks(model.evidenceChain, ("steps", "edges", "breaks"), memo)
        elif key in split:
            yield b"["
            for offset, element in enumerate(getattr(model, key)):
                if offset:
                    yield b","
                if key == "steps":
                    yield _encoded(element, memo)
                else:
                    yield _json(element.model_dump(mode="json", exclude_none=True))
            yield b"]"
        else:
            yield _json(data[key])
    yield b"}"


class FindingPages:
    def __init__(self, store, findings, *, validator=None, encode=finding_chunks):
        self.store = store
        self.size = 0
        validator = validator or V2ReferentialIntegrityValidator()
        from ...progress import advance
        memo = ProjectionMemo()
        with store.write() as gen:
            self.generation = gen
            for item in findings:
                store.budget.admit()
                item.conclusion.require_bilingual_suggestions()
                validator.validate_findings((item,))
                validator._extensions(item)
                view = category(item.conclusion.model_dump())
                store.put(gen, item.id, "", "json", "", coalesce(encode(item, memo=memo)))
                store.put(gen, "c/" + item.id, "", "conclusion", "", (item.conclusion.model_dump_json().encode(),))
                store.put(gen, "h/" + item.id, "", view, "", coalesce(article_chunks(item)))
                store.put(gen, "l/" + item.id, "", "log", "", ((finding_line(item) + "\n").encode(),))
                scope = tuple(scope_lines(item.fact.extensions))
                if scope:
                    store.put(gen, "s/" + item.id, "", "scope", "", ((s + "\n").encode() for s in scope))
                self.size += 1
                advance("findings", only="projector")
        if sum(1 for _ in store.rows(gen,kind="json",keys_only=True)) != self.size:
            raise V2ValidationError("result.finding-id-unique", "duplicate id")

    def __len__(self):
        return self.size

    def __iter__(self):
        for row in self.store.rows(self.generation, kind="conclusion"):
            yield SimpleNamespace(conclusion=Conclusion.model_validate_json(b"".join(self.store.blocks(row))))

    def json_chunks(self):
        for number, row in enumerate(self.store.rows(self.generation,kind="json")):
            if number:
                yield b","
            yield from self.store.blocks(row)

    def articles(self):
        for view in VIEWS:
            for row in self.store.rows(self.generation, kind=view):
                yield view, self.store.blocks(row)

    def log_chunks(self):
        for kind in ("log","scope"):
            for row in self.store.rows(self.generation,kind=kind):
                yield from self.store.blocks(row)
