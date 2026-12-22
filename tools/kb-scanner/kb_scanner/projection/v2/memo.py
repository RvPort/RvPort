"""投影期复用统一字节账户。键空间随每份只读快照隔离。"""
from ...intermediate import CURRENT, IntermediateStore
from ...working_set import ResourceFailure


class ProjectionMemo:
    def __init__(self):
        store = CURRENT.get()
        self.budget = store.budget if isinstance(store, IntermediateStore) else None
        self.epoch = object()

    def get(self, key):
        if self.budget is None or self.budget.pressure:
            return None
        cache = self.budget.cache
        slot = self.epoch, key
        if slot in cache.entries:
            with cache.borrow(slot, None, 0) as present:
                return present
        return None

    def put(self, key, value, weight):
        if self.budget is None or self.budget.pressure or weight > self.budget.cache.capacity // 32:
            return
        try:
            with self.budget.cache.borrow((self.epoch, key), lambda: value, weight):
                pass
        except ResourceFailure as error:
            # 其他调用方可能正借用不可释放的对象。可选缓存不应使投影失败。
            if str(error) != "working-set-exhausted":
                raise


def source_weight(source):
    context = source.context
    return (8192 + 4 * len(source.file) + 1536 * (len(context.lines) + len(context.highlights))
            + sum(4 * len(line.text) for line in context.lines))
