package com.xycs.vmbench;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 这台信不信 App 自带的内核。新内核没「转正」以前开不成，就用包里带的上一版（{@link Prev}，手机上确认过能开的），用户不用做任何事。
 *
 * <p>转正：开到桌面稳 {@link #STEADY_MS}，或者到过桌面又干净关机（重启）一次；同址模式和安全模式分开算，它们走的不是同一条路。
 * 没开成以后怎么办的次序：<ol>
 * <li>内核还没转正：换上一版内核再开，别的一样不换，也一样都不记账（SELinux 严格、Wi-Fi、直通、加速都不怪）。
 * <li>已经是转正的内核、或者上一版也没开成：上次能开以后改过的开关一次全退回去（{@link BootDoctor#changed}）。
 * <li>还不行才一样样地少带（{@link BootDoctor} 原来的次序）。</ol>
 * 所以内核坏了多开一次、内核和开关都变过最多多开两次，就回到上次能开的整套。
 *
 * <p>记在 vms/编号/kernel.json，复制和备份都不带；App 换了内核（sha 变了）就重新算，「上次能开的整套」留着。
 */
final class KernelTrust {
  static final String FILE = "kernel.json", LIB = "libumlandroid.so", STUB = "libstubexe.so", PREV_LIB = "libumlandroid_prev.so", PREV_STUB = "libstubexe_prev.so";
  /** 资源里的目录。info 由 android/tools/prev-kernel.sh 写 */
  private static final String DIR = "prev/", INFO = DIR + "info";
  static final long STEADY_MS = 3 * 60_000L;
  static final String TITLE = "上一版内核", TAG = "内核：";
  static final String ALL = "all", SAFE = "safe";

  private KernelTrust() {}

  /** 包里带的上一版内核：自己的 stub、自己的 KernelSU 模块，都和它配套。vinit 用的还是这一版的 */
  static class Prev {
    /** 哪一版 App 用的它 */
    final String from, sha;
    final File kernel, stub;
    /** 它认识的 um_…、cohost_… 参数；空的 = 不知道，什么都不去掉 */
    final Set<String> params;

    Prev(String from, String sha, File kernel, File stub, Set<String> params) {
      this.from = from;
      this.sha = sha;
      this.kernel = kernel;
      this.stub = stub;
      this.params = params;
    }

    /** 给它编的 kernelsu-&lt;家族&gt;.ko */
    byte[] ko(Context c, String family) throws IOException {
      return BootLoader.readAsset(c, DIR + "ksu/kernelsu-" + family + ".ko");
    }

    /**
     * 它不认识的内核参数去掉，返回去掉了哪些。内核会把不认识的「名字=值」当成 init 的环境变量，平时没事，
     * 可超过 30 个就 panic，没有等号的还会变成 init 的参数。名字里带点的（vm.…、androidboot.…）内核本来就不管，是给 vinit 和安卓看的，照传。
     */
    List<String> strip(List<String> cmd) {
      List<String> gone = new ArrayList<>();
      if (params.isEmpty()) return gone;
      for (Iterator<String> i = cmd.iterator(); i.hasNext(); ) {
        String a = i.next(), k = RunMode.argKey(a);
        if (!OURS.matcher(k).matches() || params.contains(k)) continue;
        gone.add(a);
        i.remove();
      }
      return gone;
    }

    private static final Pattern OURS = Pattern.compile("(?:um|cohost)_[a-z0-9_]+");

    /** 缺一样就是没有：内核、stub、模块要配套 */
    static Prev load(Context c) {
      if (forTest != null) return forTest;
      String lib = c.getApplicationInfo().nativeLibraryDir;
      File k = new File(lib, PREV_LIB), s = new File(lib, PREV_STUB);
      if (!k.isFile() || !s.isFile()) return null;
      try (InputStream in = c.getAssets().open(INFO)) {
        Properties p = new Properties();
        p.load(in);
        String sha = p.getProperty("sha256", "");
        String[] ko = c.getAssets().list(DIR + "ksu");
        Set<String> have = new HashSet<>(Arrays.asList(ko == null ? new String[0] : ko));
        for (String[] f : VmEngine.KSU_FAMILIES) if (!have.contains("kernelsu-" + f[0] + ".ko")) return null;
        return sha.length() != 64 ? null : new Prev(p.getProperty("from", "?"), sha, k, s, new HashSet<>(Arrays.asList(p.getProperty("params", "").trim().split("\\s+"))));
      } catch (IOException | RuntimeException e) {
        return null;
      }
    }
  }

  static volatile Prev forTest;

  private static String shaOf = "", shaIs;

  /** 内核文件的 sha256（二十来 MB，一个进程里只算一次）；读不了是 null */
  static synchronized String sha(File f) {
    String k = f.getPath() + "|" + f.length() + "|" + f.lastModified();
    if (k.equals(shaOf)) return shaIs;
    try (InputStream in = new FileInputStream(f)) {
      MessageDigest d = MessageDigest.getInstance("SHA-256");
      byte[] b = new byte[1 << 16];
      for (int n; (n = in.read(b)) > 0; ) d.update(b, 0, n);
      StringBuilder s = new StringBuilder();
      for (byte x : d.digest()) s.append(String.format(Locale.ROOT, "%02x", x & 0xff));
      shaIs = s.toString();
    } catch (IOException | java.security.GeneralSecurityException e) {
      return null;
    }
    shaOf = k;
    return shaIs;
  }

  /** 给人看的 sha：开头 12 个字 */
  static String cut(String sha) {
    return sha == null || sha.isEmpty() ? "?" : sha.substring(0, Math.min(12, sha.length()));
  }

  /** 内核进程自己停了，不是里面的系统要停的。从没到过桌面的系统只认这一种，别的多半是系统的毛病 */
  static boolean died(BootVerdict v) {
    if (v.stuck() || !v.reason.isEmpty()) return false;
    return v.kind == BootVerdict.Kind.PANIC || v.kind == BootVerdict.Kind.CRASH || v.kind == BootVerdict.Kind.NO_START || v.kind == BootVerdict.Kind.UNKNOWN;
  }

  /** 一台的记录 */
  static final class Record {
    /** 说的是 App 自带的哪份内核 */
    String sha = "";
    /** 它在哪几种模式里转正了 */
    final Set<String> ok = new TreeSet<>();
    /** 它没开成，以后用上一版；为什么、停在哪一步、什么时候 */
    boolean old;
    String why = "", at = "";
    long time;
    /** 换了上一版以后：开到过桌面、也没开成过。old 是 false 而 oldFailed 是 true = 两份都没开成，正从自带的重新试 */
    boolean oldWorks, oldFailed;
    /** 上次能开的整套：系统、内核、带着的每一样和它的值。没有过是空的、null */
    String sys = "", goodSha = "";
    Map<BootDoctor.Remedy, String> good;
    long goodTime;

    /** 没有、读不出来 = 新的；App 换了内核 = 只留「上次能开的整套」 */
    static Record load(File f, String sha) {
      Record r = new Record();
      try {
        if (f.isFile()) r.read(new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)), sha);
      } catch (IOException | JSONException | RuntimeException e) {
        r = new Record();
      }
      r.sha = sha == null ? "" : sha;
      return r;
    }

    private void read(JSONObject j, String now) throws JSONException {
      sys = j.optString("sys");
      goodSha = j.optString("goodSha");
      goodTime = j.optLong("goodTime");
      JSONObject g = j.optJSONObject("good");
      if (g != null) {
        good = new EnumMap<>(BootDoctor.Remedy.class);
        for (BootDoctor.Remedy r : BootDoctor.Remedy.values()) if (g.has(r.name())) good.put(r, g.getString(r.name()));
      }
      if (now == null || !now.equals(j.optString("sha"))) return;
      JSONArray a = j.optJSONArray("ok");
      for (int i = 0; a != null && i < a.length(); i++) ok.add(a.getString(i));
      old = j.optBoolean("old");
      why = j.optString("why");
      at = j.optString("at");
      time = j.optLong("time");
      oldWorks = j.optBoolean("oldWorks");
      oldFailed = j.optBoolean("oldFailed");
    }

    void save(File f) throws IOException {
      try {
        JSONObject j = new JSONObject().put("sha", sha).put("ok", new JSONArray(ok)).put("old", old).put("why", why).put("at", at).put("time", time)
            .put("oldWorks", oldWorks).put("oldFailed", oldFailed).put("sys", sys).put("goodSha", goodSha).put("goodTime", goodTime);
        if (good != null) {
          JSONObject g = new JSONObject();
          for (Map.Entry<BootDoctor.Remedy, String> e : good.entrySet()) g.put(e.getKey().name(), e.getValue());
          j.put("good", g);
        }
        SparseFiles.writeAtomic(f, j.toString().getBytes(StandardCharsets.UTF_8));
      } catch (JSONException e) {
        throw new IOException(e);
      }
    }

    void bad(String why, String at, long time) {
      old = true;
      this.why = why;
      this.at = at;
      this.time = time;
      oldWorks = oldFailed = false;
      ok.clear();
    }

    /** 用户要按原来的方式再试：自带的那份重新算 */
    void again() {
      old = oldWorks = oldFailed = false;
      why = at = "";
      time = 0;
    }

    /** 上次能开的整套；换过系统的不算，没有是 null */
    Map<BootDoctor.Remedy, String> goodOf(String system) {
      return good == null || !sys.equals(system) ? null : Collections.unmodifiableMap(good);
    }

    /** 诊断摘要里的一节。p = 包里的上一版，没有是 null */
    String section(Prev p) {
      StringBuilder b = new StringBuilder("==内核==\n");
      if (old && p != null) {
        b.append("用的是上一版（").append(p.from).append(" 的 ").append(cut(p.sha)).append("）：App 自带的 ").append(cut(sha)).append(" 在 ").append(date(time)).append(" 没开成，").append(why)
            .append("，停在「").append(at).append("」。换上以后").append(oldWorks ? "到过桌面" : oldFailed ? "也没开成，不一定是内核的事" : "还没到过桌面").append("。App 换了内核会重新试自带的\n");
      } else {
        b.append("用的是 App 自带的 ").append(cut(sha)).append("，").append(ok.isEmpty() ? "还没转正（到桌面稳 3 分钟，或者干净关机一次）" : "已转正（" + (ok.contains(ALL) ? "同址模式" : "") + (ok.size() > 1 ? "、" : "") + (ok.contains(SAFE) ? "安全模式" : "") + "）")
            .append(oldFailed ? "；" + date(time) + " 没开成（" + why + "，停在「" + at + "」），上一版也没开成，从自带的重新试" : "")
            .append(p == null ? "；这个包里没有上一版可退" : "；没转正时开不成会换上一版（" + p.from + " 的 " + cut(p.sha) + "）").append('\n');
      }
      if (good != null) b.append("  上次能开的整套（").append(date(goodTime)).append("）：内核 ").append(cut(goodSha)).append("，带着 ").append(good.isEmpty() ? "（都没带）" : LogDigest.cut(good.toString(), 300)).append('\n');
      return b.toString();
    }

    private static String date(long t) {
      return new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new Date(t));
    }
  }
}
