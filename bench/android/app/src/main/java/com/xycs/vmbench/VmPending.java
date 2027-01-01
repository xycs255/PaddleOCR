package com.xycs.vmbench;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 一台开着时改的、要重启才生效的设置：另外存在它目录里的 pending.json，下次开机前合进 config.json（{@link VmConfig#applyNext}）。
 * config.json 里的一直是正在用的，所以能撤销，诊断摘要、「给了多少内存」这些也不会认错。只记和正在用的不一样的项。
 *
 * <p>只有正在开着（或者正在开）的那台才有；停下来就合进去，App 被杀了也是下次打开时合。快照、复制、备份都是按文件名一个一个拿的，
 * 不会把这个文件带走。除了 {@link VmConfig} 和引擎，别处都不直接写它。
 */
final class VmPending {
  static final String FILE = "pending.json";
  static final String CPUS = "cpus", MEM = "memMb", RES = "res", DPI = "dpi", GPU = "gpuMode", SKIA = "gpuSkiaVk", TILE = "gpuTileOff", NET = "net", ADB = "adbForward", SELINUX = "selinux";
  /** 界面上按这个顺序说 */
  static final List<String> KEYS = Collections.unmodifiableList(Arrays.asList(MEM, CPUS, RES, DPI, GPU, SKIA, TILE, NET, ADB, SELINUX));

  private final File file;
  private final Map<String, Object> v = new LinkedHashMap<>();

  VmPending(File dir) {
    file = new File(dir, FILE);
  }

  /** 读上次留下的；坏了、超出范围的不要 */
  synchronized void load() {
    v.clear();
    if (!file.exists()) return;
    try {
      if (file.length() > 1 << 16) throw new IOException("太大");
      JSONObject o = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
      for (String k : KEYS) {
        Object x = o.opt(k);
        if (fits(k, x)) v.put(k, x);
      }
    } catch (IOException | JSONException e) {
      v.clear();
    }
    if (v.isEmpty()) file.delete();
  }

  private static boolean fits(String k, Object x) {
    switch (k) {
      case CPUS:
        return x instanceof Integer && (Integer) x >= 1 && (Integer) x <= VmStore.KERNEL_MAX_CPUS;
      case MEM:
        return x instanceof Integer && ((Integer) x == 0 || (Integer) x >= 1024 && (Integer) x <= 1 << 20);
      case RES:
        return x instanceof Integer && (Integer) x >= 0 && (Integer) x < VmStore.RES_COUNT;
      case DPI:
        return x instanceof Integer && ((Integer) x == 0 || (Integer) x >= 120 && (Integer) x <= 640);
      case GPU:
        return x instanceof String && GpuPass.mode((String) x).equals(x);
      case SELINUX:
        return x instanceof String && SelinuxMode.mode((String) x).equals(x);
      default:
        return x instanceof Boolean;
    }
  }

  synchronized boolean isEmpty() {
    return v.isEmpty();
  }

  synchronized boolean has(String k) {
    return v.containsKey(k);
  }

  /** 有哪几项，按 {@link #KEYS} 的顺序 */
  synchronized List<String> keys() {
    List<String> l = new java.util.ArrayList<>(KEYS);
    l.retainAll(v.keySet());
    return l;
  }

  /** x = null 是不改了 */
  synchronized void put(String k, Object x) {
    if (x == null) v.remove(k);
    else if (fits(k, x)) v.put(k, x);
    else throw new IllegalArgumentException(k + " = " + x);
    store();
  }

  synchronized void clear() {
    v.clear();
    store();
  }

  /** 除了 keep 里的都拿走（文件还没动，写好 config.json 以后调 {@link #store}） */
  synchronized Map<String, Object> take(Set<String> keep) {
    Map<String, Object> out = new LinkedHashMap<>(v);
    out.keySet().removeAll(keep);
    v.keySet().retainAll(new LinkedHashSet<>(keep));
    return out;
  }

  synchronized Map<String, Object> all() {
    return new LinkedHashMap<>(v);
  }

  /** 写进文件；没有要记的就删掉文件。写不进去（手机满了）也不要紧：这次 App 开着时照样算数 */
  synchronized void store() {
    if (v.isEmpty()) {
      file.delete();
      return;
    }
    try {
      SparseFiles.writeAtomic(file, new JSONObject(v).toString().getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      file.delete();  // 宁可忘了，也别留着更早的那份
    }
  }

  static Object get(VmConfig c, String k) {
    switch (k) {
      case CPUS: return c.cpus;
      case MEM: return c.memMb;
      case RES: return c.res;
      case DPI: return c.dpi;
      case GPU: return c.gpuMode;
      case SKIA: return c.gpuSkiaVk;
      case TILE: return c.gpuTileOff;
      case NET: return c.net;
      case ADB: return c.adbForward;
      case SELINUX: return c.selinux;
      default: throw new IllegalArgumentException(k);
    }
  }

  static void set(VmConfig c, String k, Object x) {
    if (!fits(k, x)) throw new IllegalArgumentException(k + " = " + x);
    switch (k) {
      case CPUS: c.cpus = (Integer) x; break;
      case MEM: c.memMb = (Integer) x; break;
      case RES: c.res = (Integer) x; break;
      case DPI: c.dpi = (Integer) x; break;
      case GPU: c.gpuMode = (String) x; break;
      case SKIA: c.gpuSkiaVk = (Boolean) x; break;
      case TILE: c.gpuTileOff = (Boolean) x; break;
      case NET: c.net = (Boolean) x; break;
      case ADB: c.adbForward = (Boolean) x; break;
      default: c.selinux = (String) x;
    }
  }
}
