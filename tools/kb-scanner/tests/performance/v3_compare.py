"""离线同输入语义对照。一次解码一个发现，字典经临时 SQLite 连接。"""
import json
import sqlite3
import sys
from hashlib import sha256
from itertools import zip_longest
from pathlib import Path

from kb_scanner.projection.v3.canonical import canonical, reference
from kb_scanner.projection.v3.dictionary import compact


def unique(pairs):
    value = dict(pairs)
    if len(pairs) != len(value):
        raise ValueError("duplicate field")
    return value


class Cursor:
    def __init__(self, source):
        self.source = source
        self.buffer = ""
        self.offset = 0
        self.decoder = json.JSONDecoder(object_pairs_hook=unique)

    def refill(self):
        data = self.source.read(max(65536, len(self.buffer) - self.offset))
        if not data:
            raise ValueError("truncated stream")
        self.buffer = self.buffer[self.offset:] + data
        self.offset = 0

    def peek(self):
        while True:
            if self.offset == len(self.buffer):
                self.refill()
            ch = self.buffer[self.offset]
            if ch not in " \r\n\t":
                return ch
            self.offset += 1

    def take(self, ch):
        if self.peek() != ch:
            raise ValueError("unexpected token")
        self.offset += 1

    def read(self):
        self.peek()
        while True:
            try:
                obj, self.offset = self.decoder.raw_decode(self.buffer, self.offset)
                return obj
            except json.JSONDecodeError:
                self.refill()

    def diagnostic(self):
        # 真实单条聚合诊断可包含数十万引用。逐个校验并按顺序折叠，避免整组解码。
        self.take("{")
        value = {}
        while self.peek() != "}":
            if value:
                self.take(",")
            field = self.read()
            if field in value:
                raise ValueError("duplicate diagnostic field")
            self.take(":")
            if field not in {"refs", "findingIds"}:
                value[field] = self.read()
                continue
            self.take("[")
            digest = sha256()
            count = 0
            while self.peek() != "]":
                if count:
                    self.take(",")
                member = self.read()
                digest.update(json.dumps(member, sort_keys=True, ensure_ascii=False,
                                         separators=(",", ":")).encode("utf-8") + b"\n")
                count += 1
            self.take("]")
            value[field] = (count, digest.hexdigest())
        self.take("}")
        return value

    def fields(self):
        self.take("{")
        seen = set()
        while self.peek() != "}":
            if seen:
                self.take(",")
            field = self.read()
            if field in seen:
                raise ValueError("duplicate top field")
            seen.add(field)
            self.take(":")
            if field in {"steps", "edges", "files", "findings", "diagnostics"}:
                self.take("[")
                i = 0
                while self.peek() != "]":
                    if i:
                        self.take(",")
                    yield field, self.diagnostic() if field == "diagnostics" else self.read()
                    i += 1
                self.take("]")
                yield field, None
            else:
                yield field, self.read()
        self.take("}")
        if self.buffer[self.offset:].strip() or self.source.read(1).strip():
            raise ValueError("trailing data")


def compare(old, new):
    db = sqlite3.connect("")
    db.execute("CREATE TABLE defs(ref TEXT PRIMARY KEY, payload BLOB, used INTEGER DEFAULT 0)")
    header, new_header, counts = {}, {}, dict(findings=0, occurrences=0, steps=0, edges=0, breaks=0)
    manifest = sha256()

    def stream(src, v3, meta):
        previous = {}
        for key, val in Cursor(src).fields():
            if key in {"files", "steps", "edges"}:
                if not v3:
                    raise ValueError("unexpected dictionary")
                if val is None:
                    counts["unique_" + key] = previous.get(key, ("", 0))[1]
                    continue
                last, n = previous.get(key, ("", 0))
                ident = val.get("ref", val.get("file"))
                if ident <= last:
                    raise ValueError("unordered definitions")
                previous[key] = (ident, n+1)
                if key == "files":
                    manifest.update(f"{ident}\0{val['sha256']}\0{val['bytes']}\n".encode())
                else:
                    data = canonical(val["value"])
                    if reference(key[:-1], data) != ident:
                        raise ValueError("wrong digest")
                    db.execute("INSERT INTO defs(ref,payload) VALUES(?,?)", (ident, data))
            elif key == "findings":
                if val is None:
                    meta[key] = True
                    continue
                if v3:
                    chain = val["evidenceChain"]
                    for kind in ("step", "edge"):
                        rows = []
                        for ref in chain.pop(kind+"Refs"):
                            row = db.execute("SELECT payload,used FROM defs WHERE ref=?", (ref,)).fetchone()
                            if not row or not ref.startswith(kind[0]+":"):
                                raise ValueError("dangling reference")
                            if not row[1]:
                                db.execute("UPDATE defs SET used=1 WHERE ref=?", (ref,))
                            rows.append(json.loads(row[0]))
                        chain[kind+"s"] = rows
                yield val if v3 else compact(val)
            elif key == "diagnostics":
                if val is not None:
                    meta.setdefault(key, []).append(val if v3 else compact(val))
            else:
                meta[key] = val if v3 else compact(val)

    try:
        for a, b in zip_longest(stream(old, False, header), stream(new, True, new_header)):
            if a != b or a is None:
                raise ValueError(f"finding mismatch at {counts['findings']}")
            counts["findings"] += 1
            counts["occurrences"] += len(a["occurrences"])
            for key in ("steps", "edges", "breaks"):
                counts[key] += len(a["evidenceChain"][key])
        if header.pop("schemaVersion") != "2.0" or new_header.pop("schemaVersion") != "3.0":
            raise ValueError("unexpected versions")
        if new_header["scan"].pop("sourceManifestSha256") != manifest.hexdigest():
            raise ValueError("wrong manifest")
        if header != new_header or len(counts) != 8 or header["summary"]["findings"] != counts["findings"]:
            raise ValueError("metadata mismatch")
        if db.execute("SELECT 1 FROM defs WHERE used=0 LIMIT 1").fetchone():
            raise ValueError("unreferenced definition")
        return counts
    finally:
        db.close()


def evaluate(pairs):
    from statistics import median
    if len(pairs) < 3:
        raise ValueError("missing rounds")
    for pair in pairs:
        for i, metrics in enumerate(pair):
            if not (0 < metrics["rss"] <= 1536 * 2**20 and metrics["limit"] == 2**31
                    and 0 < metrics["projection"] < metrics["total"] and metrics["size"] > 0):
                raise ValueError("invalid resource metrics")
            if i and metrics["size"] > 350000000:
                raise ValueError("size regression")
    for field, ratio in (("projection", .7), ("total", 1)):
        if median(b[field] for _, b in pairs) > median(a[field] for a, _ in pairs) * ratio:
            raise ValueError("time regression: " + field)


def main(paths):
    old, new = map(Path, paths)
    with old.open(encoding="utf-8") as a, new.open(encoding="utf-8") as b:
        print(json.dumps(compare(a, b), sort_keys=True))


if __name__ == "__main__":
    main(sys.argv[1:])
