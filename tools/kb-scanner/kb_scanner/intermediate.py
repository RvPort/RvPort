"""扫描独享的分代临时记录。只开放已封存的代次，按键游标小批读取。"""
from collections import OrderedDict
from contextlib import contextmanager
from contextvars import ContextVar
from hashlib import sha256
from pathlib import Path
import sqlite3

from .scratch import space
from .working_set import ResourceFailure

CURRENT = ContextVar("intermediate_store", default=None)
CHUNK = 65536
VERSION = 1
SCHEMA = """
CREATE TABLE parts (
    seq INTEGER, ordinal INTEGER, data BLOB, PRIMARY KEY(seq,ordinal)
) WITHOUT ROWID;
"""


@contextmanager
def database_errors():
    try:
        yield
    except sqlite3.Error as error:
        full = getattr(error, "sqlite_errorcode", None) == sqlite3.SQLITE_FULL
        raise ResourceFailure("scratch-full" if full else "scratch-io") from error


class IntermediateStore:
    """写入失败使整代不可读，包括此前提交的批次。不同代次可交织读写。"""

    def __init__(self, path: Path, budget, *, connect=sqlite3.connect, batch_rows=1024):
        self.path = path
        self.budget = budget
        self.batch_rows = batch_rows
        self.sealed = set()
        self.generation = self.commits = self.written = self.sequence = 0
        self.closed = False
        self.epoch = object()
        self.active = None
        self.encoded = {}
        self.checked_links = set()
        self.filters = {}
        self.recent_reads = OrderedDict()
        self.pending = self.count = 0
        with database_errors():
            self.db = connect(path / "records.sqlite3")
            try:
                self.db.create_function("selected_record", -1,
                    lambda slot, *header: self.filters[slot](*header))
                # 中间库绝不用于重启恢复，进程崩溃后只回收。保留运行期事务回滚。
                self.db.executescript(f"""
                    PRAGMA temp_store=FILE;
                    PRAGMA recursive_triggers=ON;
                    PRAGMA mmap_size=0;
                    PRAGMA cache_size=-{min(8192, budget.shares['sqlite'] // 1024)};
                    PRAGMA journal_mode=TRUNCATE;
                    PRAGMA synchronous=OFF;
                    {SCHEMA}
                """)
            except BaseException:
                self.db.close()
                raise

    def __enter__(self):
        self._token = CURRENT.set(self)
        return self

    def __exit__(self, *exc):
        CURRENT.reset(self._token)
        self.closed = True
        self.budget.cache.trim()
        with database_errors():
            self.db.close()

    def _check_open(self):
        if self.closed:
            raise ResourceFailure("scratch-invalid")

    def flush(self):
        if self.count:
            space(self.path, self.pending)
            self.db.commit()
            self.commits += 1
            self.count = self.pending = 0

    def _seal(self, gen):
        # 每代顺序追加，封存时外部排序建索引。避免随机 ID 导致每批写入都重写索引页。
        table = f"records_{gen}"
        space(self.path, self.budget.batch)
        try:
            self.db.execute(f"CREATE UNIQUE INDEX ids_{gen} ON {table}(key)")
        except sqlite3.IntegrityError:
            # 重复 ID 时只留下最后一个生产者，同时清除已被覆盖的分块。
            self.db.execute(f"CREATE INDEX ids_{gen} ON {table}(key)")
            self.db.execute(f"CREATE TRIGGER drop_{gen} AFTER DELETE ON {table} "
                            "BEGIN DELETE FROM parts WHERE seq=OLD.seq; END")
            self.db.execute(f"DELETE FROM {table} WHERE seq < "
                            f"(SELECT MAX(r.seq) FROM {table} AS r WHERE r.key={table}.key)")
        for column in ("subject", "ordering", "kind"):
            self.budget.admit()
            self.db.execute(f"CREATE INDEX by_{column}_{gen} ON {table}({column},key)")
        self.db.commit()

    @contextmanager
    def write(self):
        if self.active is not None or self.closed:
            raise ResourceFailure("scratch-invalid")
        self.generation += 1
        gen = self.generation
        with database_errors():
            self.flush()
            self.budget.admit()
            self.active = gen
            try:
                self.db.execute(f"CREATE TABLE records_{gen} (seq INTEGER PRIMARY KEY, key TEXT, "
                                "subject TEXT, kind TEXT, ordering TEXT, value BLOB, size INTEGER, "
                                "digest BLOB, version INTEGER, token TEXT, ref TEXT, traits INTEGER, event_pos INTEGER)")
                yield gen
                self.flush()
                self._seal(gen)
            except BaseException:
                self.epoch = object()
                self.db.rollback()
                self.count = self.pending = 0
                raise
            else:
                self.sealed.add(gen)
            finally:
                self.active = None

    def _account(self, size):
        if self.active is not None:
            self.encoded[self.active] = self.encoded.get(self.active, 0) + size
        if self.count >= self.batch_rows or self.pending + size > self.budget.batch:
            self.flush()
        if not self.count:
            self.budget.admit(min(size, self.budget.batch))
            space(self.path, self.budget.batch)
        self.count += 1
        self.pending += size
        self.written += size

    def put(self, gen, key, subject, kind, ordering, blocks, *, token=None, ref=None, traits=0, event_pos=None):
        if gen is None or gen != self.active:
            raise ResourceFailure("scratch-invalid")
        self.sequence += 1
        header_size = 128 + sum(len(v.encode()) for v in (key, subject, kind, ordering))
        # 绝大多数记录只含一个块，直接插入带校验信息的整行，避免逐条回写。
        if isinstance(blocks, tuple) and len(blocks) == 1 and 0 < len(blocks[0]) <= CHUNK:
            data = blocks[0]
            self._account(header_size + len(data) + len(token or "") * 4 + len(ref or ""))
            self.db.execute(
                f"INSERT INTO records_{gen}(seq,key,subject,kind,ordering,value,version,size,digest,token,ref,traits,event_pos) "
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", (self.sequence,key,subject,kind,ordering,data,VERSION,len(data),
                                                      sha256(data).digest(),token,ref,traits,event_pos))
            return
        self._account(header_size)
        # 分块使用跨代次唯一的序号，避免误读其他代次的内容。
        digest = sha256()
        first = None
        size = ordinal = 0
        for block in blocks:
            for pos in range(0, len(block), CHUNK):
                part = block[pos:pos + CHUNK]
                self._account(len(part))
                size += len(part)
                digest.update(part)
                if first is None:
                    first = part
                    seq = self.db.execute(
                        f"INSERT INTO records_{gen}(seq,key,subject,kind,ordering,value,version,traits,event_pos) "
                        "VALUES (?,?,?,?,?,?,?,?,?)", (self.sequence,key,subject,kind,ordering,first,VERSION,traits,event_pos)).lastrowid
                else:
                    self.db.execute("INSERT INTO parts VALUES (?,?,?)", (seq,ordinal,part))
                    ordinal += 1
        if first is None:
            raise ResourceFailure("scratch-invalid")
        self.db.execute(f"UPDATE records_{gen} SET size=?,digest=? WHERE seq=?", (size,digest.digest(),seq))

    def repeated_read(self, slot, *, weight=0, rebuild=0):
        """顺序扫描只记录有限个首次访问键，重复访问才缓存解码对象。"""
        visits = self.recent_reads.pop(slot, 0)
        if self.budget.cache.reusable(weight, visits, rebuild):
            return True
        self.recent_reads[slot] = visits + 1
        if len(self.recent_reads) > 1024:
            self.recent_reads.popitem(last=False)
        return False

    def _check(self, gen):
        if self.closed or gen not in self.sealed:
            raise ResourceFailure("scratch-invalid")

    def rows(self, gen, *, subject=None, kind=None, ordering=None, ordered=False, keys_only=False, predicate=None,
             required_traits=0, call_header=False):
        self._check(gen)
        fields = "key" if keys_only else "key,seq,value,size,digest,version"
        # 组合过滤时 SQLite 可能只按 kind 扫描全部宏附件。封存后按定义 ID
        # 或精确调用位置定位，尾列 key 同时保证稳定顺序，不增加常驻索引。
        hint = f" INDEXED BY by_ordering_{gen}" if ordering is not None else ""
        query = f"SELECT {fields} FROM records_{gen}{hint} WHERE 1"
        args = []
        if subject is not None:
            query += " AND subject=?"
            args.append(subject)
        if required_traits:
            query += " AND (traits & ?)=?"
            args.extend((required_traits, required_traits))
        if kind is not None:
            query += " AND kind=?"
            args.append(kind)
        if ordering is not None:
            query += " AND ordering=?"
            args.append(ordering)
        # 筛选仅依赖行头。分块记录没有投影列，必须完整回读。
        if predicate:
            slot = self.sequence + len(self.filters)
            while slot in self.filters:
                slot += 1
            columns = ",subject,traits,ordering" if call_header else ""
            query += f" AND selected_record(?,key,kind,token,ref{columns})"
            args.append(slot)
        query += " ORDER BY ordering,key" if ordered else " ORDER BY key"
        with database_errors():
            if predicate:
                self.filters[slot] = predicate
            try:
                for number, row in enumerate(self.db.execute(query, args), 1):
                    if number % 512 == 0:
                        self.budget.admit()
                    yield row
            finally:
                if predicate:
                    del self.filters[slot]

    def has_trait(self, gen, subject, trait):
        self._check(gen)
        with database_errors():
            return self.db.execute(f"SELECT 1 FROM records_{gen} WHERE subject=? AND (traits & ?)!=0 LIMIT 1",
                                   (subject, trait)).fetchone() is not None

    def kind_of(self, gen, key):
        self._check(gen)
        with database_errors():
            row = self.db.execute(f"SELECT kind FROM records_{gen} WHERE key=?", (key,)).fetchone()
            return row[0] if row else None

    def subjects(self, gen):
        self._check(gen)
        with database_errors():
            for row in self.db.execute(
                f"SELECT DISTINCT subject FROM records_{gen} ORDER BY subject"):
                yield row[0]

    def contains(self, gen, key):
        self._check(gen)
        with database_errors():
            return self.db.execute(f"SELECT 1 FROM records_{gen} WHERE key=?", (key,)).fetchone() is not None

    def count_rows(self, gen):
        self._check(gen)
        with database_errors():
            return self.db.execute(f"SELECT COUNT(*) FROM records_{gen}").fetchone()[0]

    def blocks(self, row):
        _, seq, first, size, checksum, version = row
        if version != VERSION or not first or not isinstance(size, int) or size < len(first):
            raise ResourceFailure("scratch-invalid")
        digest = sha256(first)
        yield first
        remaining = size - len(first)
        if remaining:
            with database_errors():
                for ordinal, (index, part) in enumerate(self.db.execute(
                        "SELECT ordinal,data FROM parts WHERE seq=? ORDER BY ordinal", (seq,))):
                    if index != ordinal:
                        raise ResourceFailure("scratch-invalid")
                    digest.update(part)
                    remaining -= len(part)
                    yield part
        if remaining or digest.digest() != checksum:
            raise ResourceFailure("scratch-invalid")

    @contextmanager
    def read(self, gen, key, *, decoder=None, missing_ok=False):
        """随机读取可直接缓存不可变对象。分块读取或压力下绕开缓存。"""
        self._check(gen)
        slot = (gen, key, decoder)
        if slot in self.budget.cache.entries:
            with self.budget.cache.borrow(slot, None, 0) as data:
                yield data
            return
        with database_errors():
            row = self.db.execute(f"SELECT key,seq,value,size,digest,version FROM records_{gen} "
                                  "WHERE key=?", (key,)).fetchone()
        if row is None and missing_ok:
            yield None
            return
        if row is None or not isinstance(row[3], int):
            raise ResourceFailure("scratch-invalid")
        def load():
            raw = b"".join(self.blocks(row))
            if decoder is None:
                return raw
            item = decoder(raw)
            if item.id != key:
                raise ResourceFailure("scratch-invalid")
            return item
        cost = row[3] * (12 if decoder else 1) + len(key.encode()) + 512
        if (self.budget.pressure or cost > self.budget.cache.capacity // 2
                or decoder is not None and row[3] > CHUNK and not self.repeated_read(slot, weight=cost, rebuild=row[3])):
            with self.budget.reserve(cost):
                yield load()
            return
        with self.budget.cache.borrow(slot, load, cost) as data:
            yield data
