package com.xycs.vmbench.rom;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** 解开的块都放这里，一共不超过 limit 字节（连记账用的也算），最久没用的先扔。整个检查共用一个 */
final class Cache {
  private static final class Key {
    final Object owner;
    final long at;

    Key(Object owner, long at) {
      this.owner = owner;
      this.at = at;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Key && ((Key) o).owner == owner && ((Key) o).at == at;
    }

    @Override
    public int hashCode() {
      return System.identityHashCode(owner) * 31 + (int) (at ^ at >>> 32);
    }
  }

  /** 除了块，另外留着的东西最多占这么多，见 {@link Keep} */
  static final long KEEP = 12L << 20;
  /** 一块的记账大约占多少。块可以小到一个字节，不算它就等于没有上限 */
  private static final int EACH = 128;

  /** 会重复用的别的东西：目录的清单、压缩文件的索引。占多少由放的人估，一共不超过 limit */
  static final class Keep {
    private static final class Val {
      final Object it;
      final long weight;

      Val(Object it, long weight) {
        this.it = it;
        this.weight = weight;
      }
    }

    private final long limit;
    private final LinkedHashMap<Key, Val> map = new LinkedHashMap<>(16, 0.75f, true);
    private long used;

    Keep(long limit) {
      this.limit = limit;
    }

    Object get(Object owner, long at) {
      Val v = map.get(new Key(owner, at));
      return v == null ? null : v.it;
    }

    /** 比上限还大的不留 */
    void put(Object owner, long at, Object it, long weight) {
      if (weight > limit) return;
      Val old = map.put(new Key(owner, at), new Val(it, weight));
      if (old != null) used -= old.weight;
      used += weight;
      Iterator<Map.Entry<Key, Val>> i = map.entrySet().iterator();
      while (used > limit && i.hasNext()) {
        used -= i.next().getValue().weight;
        i.remove();
      }
    }

    long used() {
      return used;
    }

    void clear() {
      map.clear();
      used = 0;
    }
  }

  final long limit;
  final Keep keep = new Keep(KEEP);
  private final LinkedHashMap<Key, byte[]> map = new LinkedHashMap<>(64, 0.75f, true);
  private long used, peak;

  Cache(long limit) {
    this.limit = limit;
  }

  byte[] get(Object owner, long at) {
    return map.get(new Key(owner, at));
  }

  /** 比上限的一半还大的不留 */
  void put(Object owner, long at, byte[] b) {
    if (b.length > limit / 2) return;
    byte[] old = map.put(new Key(owner, at), b);
    if (old != null) used -= old.length + EACH;
    used += b.length + EACH;
    Iterator<Map.Entry<Key, byte[]>> it = map.entrySet().iterator();
    while (used > limit && it.hasNext()) {
      used -= it.next().getValue().length + EACH;
      it.remove();
    }
    peak = Math.max(peak, used);
  }

  /** 最多的时候占过多少（测试用） */
  long peak() {
    return peak;
  }
}
