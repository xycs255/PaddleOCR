package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.ActionSpec;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Params;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * root 只读探针（TR 档位，只在 :lab 进程里）：这个类是 App 里唯一出现 su 的地方，也是唯一的 new ProcessBuilder。
 *
 * <p>安全设计：
 * <ul>
 *   <li>命令表是编译期常量（{@link #TABLE}）：每个动作一组固定的行，行里只有 cat / stat / ls / readlink / getprop / getenforce / dmesg
 *       加固定路径或固定属性名；没有管道、重定向、引号、变量、命令替换。
 *   <li>命令 / 参数里<b>没有</b>任何来自命令文件的内容：动作的枚举参数（what）只是选哪一张表，数字参数只是循环次数 / 间隔，从不拼进命令。
 *   <li>每一行用一个新的 su 进程跑（把这一行写进 stdin，再 exit），这样输出能对上是哪一行的；root 管理器记住授权后每次很快。
 *   <li>输出有上限（每行 32 KB，dmesg 读 512 KB 后在 Java 里按固定词表过滤），可见 ASCII 化；单个 su 最多 25 秒
 *       （root 管理器的授权弹窗没人点会卡住）；取消时 destroyForcibly。
 *   <li>全是读操作：不 mount、不 setprop、不 echo 进 sysfs、不 chmod、不改 SELinux。
 * </ul>
 */
public final class RootProbe {
  private RootProbe() {}

  // ---------------------------------------------------------------- 命令表（编译期常量）

  private static final String THERMAL_TYPE = "cat /sys/class/thermal/thermal_zone*/type";
  private static final String THERMAL_TEMP = "cat /sys/class/thermal/thermal_zone*/temp";
  private static final String CPU_CUR = "cat /sys/devices/system/cpu/cpufreq/policy*/scaling_cur_freq";
  private static final String CPU_MAX = "cat /sys/devices/system/cpu/cpufreq/policy*/scaling_max_freq";
  private static final String CPU_GOV = "cat /sys/devices/system/cpu/cpufreq/policy*/scaling_governor";
  private static final String GPU_CLK = "cat /sys/class/kgsl/kgsl-3d0/gpuclk";
  private static final String GPU_MAXCLK = "cat /sys/class/kgsl/kgsl-3d0/max_gpuclk";
  private static final String GPU_GOV = "cat /sys/class/kgsl/kgsl-3d0/devfreq/governor";

  /** 每个动作一行：第 0 项是动作名，其余是要跑的行（按顺序）。root.sample.* 是采样时每一步读的行。 */
  private static final String[][] TABLE = {
    {"root.virt",
      "ls -lZd /dev/kvm /dev/gunyah /dev/vsock /dev/vhost-vsock",
      "ls -l /apex/com.android.virt",
      "getprop ro.boot.hypervisor.vm.supported",
      "getprop ro.boot.hypervisor.protected_vm.supported",
      "getprop ro.boot.hypervisor.version",
      "dmesg"},
    {"root.cpufreq", CPU_CUR, CPU_MAX, CPU_GOV, GPU_CLK, GPU_MAXCLK, GPU_GOV},
    {"root.thermal", THERMAL_TYPE, THERMAL_TEMP},
    {"root.selinux", "getenforce", "cat /sys/fs/selinux/enforce"},
    {"root.sample.thermal", THERMAL_TEMP},
    {"root.sample.cpufreq", CPU_CUR},
  };

  /** dmesg 只留含这些词（不分大小写）的行：虚拟化相关 */
  private static final String[] DMESG_WORDS = {"kvm", "gunyah", "pkvm", "hypervisor", "hyp mode"};

  /** 常见的 su 位置（只看文件在不在，不执行） */
  private static final String[] SU_PATHS = {
    "/system/bin/su", "/system/xbin/su", "/sbin/su", "/system/sbin/su", "/vendor/bin/su", "/su/bin/su", "/debug_ramdisk/su",
    "/data/adb/ksu/bin/su", "/data/adb/magisk/su"
  };

  static final int ROW_CAP = 32 * 1024, DMESG_CAP = 512 * 1024, TEXT_CAP = 32 * 1024, MAX_STEPS = 60;
  static final long SU_TIMEOUT_MS = 25_000;
  private static final int MAX_STR = 64;

  /** 测试可调：单个 su 的最长等待 */
  static volatile long suTimeoutMs = SU_TIMEOUT_MS;

  // ---------------------------------------------------------------- 可替换的进程接缝（测试里换假的，不会真去执行 su）

  /** 一个跑起来的 su */
  interface Proc {
    OutputStream stdin();

    InputStream stdout();

    /** 等进程结束最多 ms；结束了返回 true */
    boolean waitFor(long ms) throws InterruptedException;

    int exit();

    void kill();
  }

  interface Starter {
    Proc start() throws IOException;
  }

  private static final Starter REAL = new Starter() {
    @Override
    public Proc start() throws IOException {
      final Process pr = new ProcessBuilder("su").redirectErrorStream(true).start();
      return new Proc() {
        @Override
        public OutputStream stdin() {
          return pr.getOutputStream();
        }

        @Override
        public InputStream stdout() {
          return pr.getInputStream();
        }

        @Override
        public boolean waitFor(long ms) throws InterruptedException {
          return pr.waitFor(ms, TimeUnit.MILLISECONDS);
        }

        @Override
        public int exit() {
          try {
            return pr.exitValue();
          } catch (IllegalThreadStateException e) {
            return -1;
          }
        }

        @Override
        public void kill() {
          pr.destroyForcibly();
        }
      };
    }
  };

  /** 测试可换 */
  static volatile Starter starter = REAL;
  static volatile String[] suPaths = SU_PATHS;

  // ---------------------------------------------------------------- 对外

  /** 只看常见路径文件是否存在，不执行 su */
  public static boolean suPresent() {
    for (String p : suPaths) {
      if (new File(p).exists()) return true;
    }
    return false;
  }

  /** 某个表项的行（拷贝）；没有这个表项返回空表。测试用。 */
  static List<String> rows(String key) {
    for (String[] r : TABLE) {
      if (r[0].equals(key)) return Collections.unmodifiableList(new ArrayList<String>(Arrays.asList(r).subList(1, r.length)));
    }
    return Collections.emptyList();
  }

  /** 全部表项的键。测试用。 */
  static List<String> keys() {
    List<String> l = new ArrayList<String>();
    for (String[] r : TABLE) l.add(r[0]);
    return l;
  }

  public static EngineLink.Result run(ActionSpec spec, Params p, EngineLink.Cancel cancel) throws InterruptedException {
    if (spec == null || !"TR".equals(spec.tier)) return EngineLink.Result.failed("bad_action", "");
    long deadline = System.nanoTime() + Math.max(1000L, spec.timeoutS * 1000L - 5000L) * 1_000_000L;
    EngineLink.Cancel c = cancel == null ? new EngineLink.Cancel() : cancel;
    switch (spec.name) {
      case "root.virt":
      case "root.cpufreq":
      case "root.thermal":
      case "root.selinux":
        return runOnce(spec.name, deadline, c);
      case "root.sample":
        return runSample(p, deadline, c);
      default:
        return EngineLink.Result.failed("bad_action", "");
    }
  }

  // ---------------------------------------------------------------- 一次性读

  static final class Row {
    final String cmd;
    String out = "";
    int exit;
    boolean timedOut, startFailed, cancelled;

    Row(String cmd) {
      this.cmd = cmd;
    }
  }

  private static EngineLink.Result runOnce(String action, long deadline, EngineLink.Cancel cancel) throws InterruptedException {
    List<String> cmds = rows(action);
    List<Row> done = new ArrayList<Row>();
    for (String cmd : cmds) {
      Row r = execRow(cmd, deadline, cancel, "dmesg".equals(cmd) ? DMESG_CAP : ROW_CAP);
      if (r.cancelled) return cancelledResult(cancel);
      if (r.startFailed) return EngineLink.Result.failed("blocked:no_root", "");
      if (done.isEmpty() && denied(r)) return EngineLink.Result.failed("blocked:root_denied", "");
      done.add(r);
      if (System.nanoTime() >= deadline) return EngineLink.Result.failed("timeout_inner", "");
    }
    Map<String, Object> m = new LinkedHashMap<String, Object>();
    switch (action) {
      case "root.virt":
        metricsVirt(done, m);
        break;
      case "root.cpufreq":
        metricsCpufreq(done, m);
        break;
      case "root.thermal":
        metricsThermal(done, m);
        break;
      default:
        metricsSelinux(done, m);
        break;
    }
    return EngineLink.Result.done(m, text(done));
  }

  /** 第一行就被拒：起不来 / 没有输出就超时 / 非 0 退出没输出 / su 自己说拒绝 */
  private static boolean denied(Row r) {
    if (r.timedOut && r.out.trim().isEmpty()) return true;
    if (r.exit != 0 && r.out.trim().isEmpty()) return true;
    String low = r.out.toLowerCase(Locale.ROOT);
    return low.startsWith("su:") && (low.contains("denied") || low.contains("not allowed"));
  }

  private static EngineLink.Result cancelledResult(EngineLink.Cancel cancel) {
    String why = cancel.reason();
    StringBuilder sb = new StringBuilder();
    if (why != null) {
      for (int i = 0; i < why.length() && sb.length() < 32; i++) {
        char ch = why.charAt(i);
        sb.append((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '.' || ch == ':' || ch == '-' ? ch : '_');
      }
    }
    return new EngineLink.Result("cancelled", sb.length() == 0 ? "cancelled" : sb.toString(), "", null, null);
  }

  // ---------------------------------------------------------------- 采样

  private static EngineLink.Result runSample(Params p, long deadline, EngineLink.Cancel cancel) throws InterruptedException {
    String what = p.getStr("what");
    int seconds = p.getInt("seconds"), step = p.getInt("stepSec");
    boolean thermal = "thermal".equals(what);
    List<String> cmds = rows(thermal ? "root.sample.thermal" : "root.sample.cpufreq");
    int steps = Math.max(1, Math.min(MAX_STEPS, seconds / Math.max(1, step)));
    StringBuilder text = new StringBuilder();
    long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
    int done = 0;
    long t0 = System.nanoTime();
    for (int i = 0; i < steps; i++) {
      long stepStart = System.nanoTime();
      List<Long> vals = new ArrayList<Long>();
      StringBuilder line = new StringBuilder();
      for (String cmd : cmds) {
        Row r = execRow(cmd, deadline, cancel, ROW_CAP);
        if (r.cancelled) return cancelledResult(cancel);
        if (r.startFailed) return EngineLink.Result.failed("blocked:no_root", "");
        if (done == 0 && denied(r)) return EngineLink.Result.failed("blocked:root_denied", "");
        for (long v : numbers(r.out)) {
          vals.add(Long.valueOf(v));
          if (v < min) min = v;
          if (v > max) max = v;
        }
      }
      line.append("t=").append((stepStart - t0) / 1_000_000_000L);
      for (Long v : vals) {
        if (line.length() > 400) break;
        line.append(' ').append(v);
      }
      if (text.length() + line.length() + 1 <= TEXT_CAP) text.append(line).append('\n');
      done++;
      if (System.nanoTime() >= deadline) return EngineLink.Result.failed("timeout_inner", "");
      if (i + 1 < steps) {
        long until = stepStart + step * 1_000_000_000L;
        while (System.nanoTime() < until) {
          if (cancel.isCancelled()) return cancelledResult(cancel);
          if (System.nanoTime() >= deadline) return EngineLink.Result.failed("timeout_inner", "");
          Thread.sleep(Math.max(1, Math.min(100, (until - System.nanoTime()) / 1_000_000L)));
        }
      }
    }
    Map<String, Object> m = new LinkedHashMap<String, Object>();
    m.put("steps", Integer.valueOf(done));
    m.put("elapsed_s", Integer.valueOf(clamp((System.nanoTime() - t0) / 1_000_000_000L)));
    m.put(thermal ? "temp_min_mc" : "khz_min", Integer.valueOf(min == Long.MAX_VALUE ? -1 : clamp(min)));
    m.put(thermal ? "temp_max_mc" : "khz_max", Integer.valueOf(max == Long.MIN_VALUE ? -1 : clamp(max)));
    return EngineLink.Result.done(m, text.toString());
  }

  // ---------------------------------------------------------------- 跑一行

  private static Row execRow(String cmd, long deadline, EngineLink.Cancel cancel, int cap) throws InterruptedException {
    Row row = new Row(cmd);
    if (cancel.isCancelled()) {
      row.cancelled = true;
      return row;
    }
    final Proc pr;
    try {
      pr = starter.start();
    } catch (IOException | RuntimeException e) {
      row.startFailed = true;
      return row;
    }
    final ByteArrayOutputStream buf = new ByteArrayOutputStream();
    final int capF = cap;
    final InputStream in = pr.stdout();
    Thread reader = new Thread(new Runnable() {
      @Override
      public void run() {
        byte[] b = new byte[4096];
        try {
          int n;
          while ((n = in.read(b)) > 0) {
            synchronized (buf) {
              if (buf.size() < capF) buf.write(b, 0, Math.min(n, capF - buf.size()));
            }
          }
        } catch (IOException ignore) {
          // 进程被杀：读到哪算哪
        }
      }
    }, "lab-root-read");
    reader.setDaemon(true);
    reader.start();
    try {
      try {
        OutputStream os = pr.stdin();
        os.write((cmd + "\nexit\n").getBytes(StandardCharsets.UTF_8));  // 只有表里的常量行
        os.flush();
        os.close();
      } catch (IOException ignore) {
        // su 已经退了：下面照样等它、读输出
      }
      long suEnd = System.nanoTime() + suTimeoutMs * 1_000_000L;
      boolean exited = false;
      while (true) {
        if (pr.waitFor(100)) {
          exited = true;
          break;
        }
        if (cancel.isCancelled()) {
          row.cancelled = true;
          break;
        }
        long now = System.nanoTime();
        if (now >= suEnd || now >= deadline) {
          row.timedOut = true;
          break;
        }
      }
      if (!exited) pr.kill();
      else row.exit = pr.exit();
    } catch (InterruptedException e) {
      pr.kill();
      throw e;
    } finally {
      reader.join(500);
    }
    String raw;
    synchronized (buf) {
      raw = new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }
    row.out = raw;
    return row;
  }

  // ---------------------------------------------------------------- 输出整理

  /** 可见 ASCII（保留换行；其余变 ? / 空格），截到 max */
  static String ascii(String s, int max) {
    StringBuilder b = new StringBuilder(Math.min(s.length(), max));
    for (int i = 0; i < s.length() && b.length() < max; i++) {
      char c = s.charAt(i);
      if (c == '\n') b.append('\n');
      else if (c >= 0x20 && c <= 0x7e) b.append(c);
      else if (c < 0x20 || c == 0x7f) b.append(' ');
      else b.append('?');
    }
    return b.toString();
  }

  /** dmesg 只留含固定词表的行（不分大小写），每行清成可见 ASCII ≤200 字，至多 80 行 */
  static String filterDmesg(String raw) {
    StringBuilder out = new StringBuilder();
    int n = 0;
    for (String l : raw.split("\n", -1)) {
      String low = l.toLowerCase(Locale.ROOT);
      boolean hit = false;
      for (String w : DMESG_WORDS) {
        if (low.contains(w)) {
          hit = true;
          break;
        }
      }
      if (!hit) continue;
      out.append(ascii(l, 200).trim()).append('\n');
      if (++n >= 80) break;
    }
    return out.toString();
  }

  private static String text(List<Row> rows) {
    StringBuilder sb = new StringBuilder();
    for (Row r : rows) {
      String body = "dmesg".equals(r.cmd) ? filterDmesg(r.out) : ascii(r.out, ROW_CAP);
      String head = "$ " + r.cmd + "\n";
      if (sb.length() + head.length() + body.length() + 1 > TEXT_CAP) {
        sb.append("(truncated)\n");
        break;
      }
      sb.append(head).append(body);
      if (!body.endsWith("\n")) sb.append('\n');
    }
    return sb.toString();
  }

  /** 输出里的整数（十进制，按空白切）；其它忽略 */
  static List<Long> numbers(String out) {
    List<Long> l = new ArrayList<Long>();
    for (String t : out.split("\\s+")) {
      if (t.isEmpty() || t.length() > 12) continue;
      boolean ok = true;
      for (int i = 0; i < t.length(); i++) {
        char c = t.charAt(i);
        if (!(c >= '0' && c <= '9') && !(i == 0 && c == '-' && t.length() > 1)) {
          ok = false;
          break;
        }
      }
      if (ok) l.add(Long.valueOf(Long.parseLong(t)));
    }
    return l;
  }

  private static int clamp(long v) {
    return v > Integer.MAX_VALUE ? Integer.MAX_VALUE : v < Integer.MIN_VALUE ? Integer.MIN_VALUE : (int) v;
  }

  private static long maxOf(List<Long> l) {
    long m = Long.MIN_VALUE;
    for (Long v : l) m = Math.max(m, v.longValue());
    return m;
  }

  private static long minOf(List<Long> l) {
    long m = Long.MAX_VALUE;
    for (Long v : l) m = Math.min(m, v.longValue());
    return m;
  }

  /** 第一个 [a-z_]{1,24} 单词（调速器名一类）；没有返回 "" */
  static String firstWord(String out) {
    for (String t : out.split("\\s+")) {
      if (t.matches("[a-z][a-z_]{0,23}")) return t;
    }
    return "";
  }

  // ---------------------------------------------------------------- 指标

  /** 空串不放（没读到就不报这一项） */
  private static void putStr(Map<String, Object> m, String k, String v) {
    if (v != null && !v.isEmpty()) m.put(k, v);
  }

  private static boolean listed(String out, String path) {
    for (String l : out.split("\n")) {
      String t = l.trim();
      if (t.contains(path) && !t.contains("No such file") && !t.startsWith("ls:")) return true;
    }
    return false;
  }

  private static int propInt(String out) {
    String t = out.trim();
    return "1".equals(t) ? 1 : "0".equals(t) ? 0 : -1;
  }

  private static String token(String out) {
    StringBuilder b = new StringBuilder();
    String t = out.trim();
    for (int i = 0; i < t.length() && b.length() < MAX_STR; i++) {
      char c = t.charAt(i);
      if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') b.append(c);
      else break;
    }
    return b.toString();
  }

  static void metricsVirt(List<Row> r, Map<String, Object> m) {
    // 行的顺序见 TABLE：0 设备节点 1 apex 2 vm.supported 3 protected_vm 4 版本 5 dmesg
    String dev = r.size() > 0 ? r.get(0).out : "", apex = r.size() > 1 ? r.get(1).out : "";
    m.put("kvm_dev", Boolean.valueOf(listed(dev, "/dev/kvm")));
    m.put("gunyah_dev", Boolean.valueOf(listed(dev, "/dev/gunyah")));
    m.put("vsock_dev", Boolean.valueOf(listed(dev, "/dev/vsock") || listed(dev, "/dev/vhost-vsock")));
    m.put("virt_apex", Boolean.valueOf(!apex.trim().isEmpty() && !apex.contains("No such file")));
    m.put("vm_supported", Integer.valueOf(r.size() > 2 ? propInt(r.get(2).out) : -1));
    m.put("protected_vm", Integer.valueOf(r.size() > 3 ? propInt(r.get(3).out) : -1));
    putStr(m, "hyp_version", r.size() > 4 ? token(r.get(4).out) : "");
    String f = r.size() > 5 ? filterDmesg(r.get(5).out) : "";
    int n = 0;
    for (int i = 0; i < f.length(); i++) if (f.charAt(i) == '\n') n++;
    m.put("hyp_lines", Integer.valueOf(n));
  }

  static void metricsCpufreq(List<Row> r, Map<String, Object> m) {
    // 0 cur 1 max 2 governor 3 gpu clk 4 gpu max 5 gpu governor
    List<Long> cur = numbers(r.size() > 0 ? r.get(0).out : ""), max = numbers(r.size() > 1 ? r.get(1).out : "");
    m.put("policies", Integer.valueOf(cur.size()));
    m.put("cpu_cur_khz_max", Integer.valueOf(cur.isEmpty() ? -1 : clamp(maxOf(cur))));
    m.put("cpu_max_khz", Integer.valueOf(max.isEmpty() ? -1 : clamp(maxOf(max))));
    putStr(m, "cpu_gov", r.size() > 2 ? firstWord(r.get(2).out) : "");
    List<Long> g = numbers(r.size() > 3 ? r.get(3).out : ""), gm = numbers(r.size() > 4 ? r.get(4).out : "");
    m.put("gpu_clk_hz", Integer.valueOf(g.isEmpty() ? -1 : clamp(g.get(0).longValue())));
    m.put("gpu_max_hz", Integer.valueOf(gm.isEmpty() ? -1 : clamp(gm.get(0).longValue())));
    putStr(m, "gpu_gov", r.size() > 5 ? firstWord(r.get(5).out) : "");
  }

  static void metricsThermal(List<Row> r, Map<String, Object> m) {
    // 0 type 1 temp
    List<Long> t = numbers(r.size() > 1 ? r.get(1).out : "");
    int types = 0;
    if (r.size() > 0) {
      for (String l : r.get(0).out.split("\n")) if (!l.trim().isEmpty() && !l.contains("No such file")) types++;
    }
    m.put("zones", Integer.valueOf(Math.max(types, t.size())));
    m.put("temp_max_mc", Integer.valueOf(t.isEmpty() ? -1 : clamp(maxOf(t))));
    m.put("temp_min_mc", Integer.valueOf(t.isEmpty() ? -1 : clamp(minOf(t))));
  }

  static void metricsSelinux(List<Row> r, Map<String, Object> m) {
    String mode = r.size() > 0 ? r.get(0).out.trim().toLowerCase(Locale.ROOT) : "";
    String e = "unknown";
    if (mode.startsWith("enforcing")) e = "enforcing";
    else if (mode.startsWith("permissive")) e = "permissive";
    else if (mode.startsWith("disabled")) e = "disabled";
    m.put("mode", e);
    m.put("enforce", Integer.valueOf(r.size() > 1 ? propInt(r.get(1).out) : -1));
  }
}
