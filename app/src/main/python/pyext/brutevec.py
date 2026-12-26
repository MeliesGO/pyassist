# pyext/brutevec.py —— 暴力向量索引（纯标准库，零第三方依赖）：key → 向量的进程级内存索引，
# 全量点积扫描。zvec native 不可用（非 arm64）时这就是降级链路的核心检索回路；SQLite 只做
# 持久化，召回不逐行解码 BLOB。
# 调用方向：Python 内部模块（pyext/memdb 降级引擎用），不跨进程。
#
# ANN 缝：add/remove/len/items/scores/search 即抽象接口——将来规模涨到暴力不够时，
# 换 HNSW 实现只需提供同签名类并在调用方注入，本模块刻意不实现 HNSW
# （自用规模 ≤5 万条：万条 512 维单次全量点积 ~70ms，暴力足够）。
from operator import mul


class BruteVecIndex:
    """key → 向量的内存暴力索引：scores() 全量点积（map(mul) 是纯 Python 最快形态，
    比 zip+生成器式逐行算快约 2 倍），search() 堆取 top-k。
    向量须由写入方 L2 归一化（点积 = 余弦相似度）；vec 一律转 tuple 固化——
    迭代 tuple 比 array('f') 少一道 C float → Python float 装箱。"""

    def __init__(self):
        self._vecs = {}

    def __len__(self):
        return len(self._vecs)

    def add(self, key, vec):
        """写入/覆盖一条向量。"""
        self._vecs[key] = tuple(vec)

    def remove(self, key):
        """按 key 删除（不存在静默忽略）。"""
        self._vecs.pop(key, None)

    def clear(self):
        self._vecs.clear()

    def items(self):
        """(key, vec) 视图：调用方在自有锁内迭代，防并发突变。"""
        return self._vecs.items()

    def scores(self, qvec):
        """全量点积：返回 [(key, dot)]（无序，排序/过滤归调用方）。"""
        q = tuple(qvec)
        return [(k, sum(map(mul, q, v))) for k, v in self._vecs.items()]

    def search(self, qvec, topk=5, min_score=None):
        """top-k 检索（ANN 缝的核心签名）：点积降序，可选阈值过滤。返回 [(key, dot)]。"""
        import heapq
        s = self.scores(qvec)
        if min_score is not None:
            s = [x for x in s if x[1] >= min_score]
        return heapq.nlargest(max(1, int(topk)), s, key=lambda x: x[1])
