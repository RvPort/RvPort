"""按完整值分配局部引用。仅随合法发现落库，未封存的代次不可发布。"""
from ..v2.pages import _json
from ..v2.memo import ProjectionMemo
from .canonical import canonical, reference


def compact(value):
    if isinstance(value, dict):
        if "file" in value and "span" in value and "context" in value:
            state = value["context"]
            value["context"] = {k: state[k] for k in ("status", "reasonCodes")}
        else:
            for item in value.values():
                compact(item)
    elif isinstance(value, list):
        for item in value:
            compact(item)
    return value


def view(model, *excluded):
    return compact(model.model_dump(mode="json", exclude_none=True, exclude=set(excluded)))


def array(items):
    yield b"["
    for i, item in enumerate(items):
        if i:
            yield b","
        yield item
    yield b"]"


class Dictionary:
    def __init__(self, store):
        self.store = store
        self.generation = store.generation + 1
        self.table = f"definitions_{self.generation}"
        store.db.execute(f"CREATE TABLE {self.table}(ref TEXT PRIMARY KEY, payload BLOB) WITHOUT ROWID")
        self.known = ProjectionMemo()

    def intern(self, kind, model, memo):
        # 路径扩展包含可变容器，不能按对象或业务 ID 命中。
        frozen = getattr(model, "extensions", None) is None
        if frozen:
            prior = memo.get((kind, id(model)))
            if prior is not None:
                return prior[1]
        data = canonical(view(model))
        ref = reference(kind, data)
        prior = self.known.get(ref)
        if prior is None:
            self.store._account(len(data) + 128)
            db = self.store.db
            if not db.execute(f"INSERT OR IGNORE INTO {self.table} VALUES (?,?)", (ref, data)).rowcount:
                prior, = db.execute(f"SELECT payload FROM {self.table} WHERE ref=?", (ref,)).fetchone()
        if prior is not None and prior != data:
            raise ValueError("definition digest conflict")
        self.known.put(ref, data, len(data) + 512)
        if frozen:
            memo.put((kind, id(model)), (model, ref), 8192 + 6 * len(data))
        return ref

    def rows(self, kind):
        if self.generation not in self.store.sealed:
            raise ValueError("unsealed definitions")
        rows = self.store.db.execute(f"SELECT ref,payload FROM {self.table} WHERE ref GLOB ? ORDER BY ref",
                                     (kind[0] + ":*",))
        for ref, payload in rows:
            if ref != reference(kind, payload):
                raise ValueError("corrupt definition")
            yield b'{"ref":' + _json(ref) + b',"value":' + payload + b"}"

    def encode(self, finding, memo):
        chain = finding.evidenceChain
        yield _json(view(finding, "occurrences", "evidenceChain"))[:-1]
        yield b',"occurrences":'
        yield from array(_json(view(item)) for item in finding.occurrences)
        yield b',"evidenceChain":'
        yield _json(view(chain, "steps", "edges", "breaks"))[:-1]
        for kind in ("step", "edge"):
            yield b',' + _json(kind + "Refs") + b':'
            yield from array(_json(self.intern(kind, item, memo)) for item in getattr(chain, kind + "s"))
        yield b',"breaks":'
        yield from array(_json(view(item)) for item in chain.breaks)
        yield b"}}"
