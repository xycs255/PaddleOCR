package com.xycs.vmbench;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 能下载的 GSI（assets/gsi-catalog.json）：谷歌官方的在前，后面是「第三方类原生」——只收 ROM 项目自己发布的、或者项目自己
 * 点名的维护者发布的，个人移植的不收。另有一组不是 GSI：官方模拟器镜像（安卓 10 到 13），system 和 vendor 都用包里的。
 *
 * <p>地址、大小、SHA-256 都写死在 App 里：下到的东西对不上就删掉，绝不导入。读的时候每一项都查，有一处不对整份都不用。
 */
final class GsiCatalog {
  static final String GOOGLE = "google", EMULATOR = "emulator";
  static final String EMULATOR_URL = "https://dl.google.com/android/repository/sys-img/android/arm64-v8a-";
  static final String ASSET = "gsi-catalog.json";

  /** 能不能开机：开完过机 / 没试过 / 按检查结果开不了 */
  enum Boot { OK, UNTESTED, NO }

  static final class Source {
    String id, name, site, about;
  }

  private static final class Compat {
    Boot boot, gmsBoot, otherBoot;
    String why, gmsWhy, otherWhy;
  }

  static final class Entry {
    String id, android, name, build, date, patch, url, sha256, terms;
    /** 只有官方模拟器镜像有：Google 的 SDK 仓库清单里写的那个 */
    String sha1;
    int api;
    boolean gms;
    long size, unpacked;
    List<String> hosts;
    Source source;
    Boot boot;
    /** boot 的说明，给人看的 */
    String why;

    /** Google 官方 GSI（不算模拟器镜像） */
    boolean google() {
      return source.id.equals(GOOGLE);
    }

    /** 官方模拟器镜像：自带 vendor，开机不用 Android 14 原版 */
    boolean image() {
      return sha1 != null;
    }

    /**
     * 导入后的名字（{@link SystemImport#title}）。和 {@link #origin} 一起写进 INFO，快照、备份靠它们认「是不是同一个系统」：
     * 发出去的名字、构建号以后别改
     */
    String title() {
      return name + (gms ? " 带谷歌套件" : "");
    }

    /** INFO 括号里跟在大小后面的那段：谁发布的、哪个构建 */
    String origin() {
      return source.name + " 官方，" + build;
    }

    /** 这份说明（INFO）是不是从这一项下载来的 */
    boolean is(String info) {
      return info.startsWith(title() + "（") && info.endsWith("，" + origin() + "）");
    }
  }

  /** 这份清单是哪天核对的 */
  final String checked;
  final List<Source> sources;
  /** 按显示的顺序：Google 的在前，安卓版本从新到旧 */
  final List<Entry> entries;
  /** 官方模拟器镜像，安卓版本从新到旧 */
  final List<Entry> images;

  private GsiCatalog(String checked, List<Source> sources, List<Entry> entries, List<Entry> images) {
    this.checked = checked;
    this.sources = Collections.unmodifiableList(sources);
    this.entries = Collections.unmodifiableList(entries);
    this.images = Collections.unmodifiableList(images);
  }

  Entry find(String id) {
    for (Entry e : entries) if (e.id.equals(id)) return e;
    for (Entry e : images) if (e.id.equals(id)) return e;
    return null;
  }

  /** 开不了机的这一份，同一个安卓版本换成哪个模拟器镜像；没有是 null */
  Entry instead(Entry x) {
    if (x.boot == Boot.NO) for (Entry e : images) if (e.android.equals(x.android)) return e;
    return null;
  }

  static GsiCatalog inst;

  /** 读一次留着。读不出来（打包出了错）是一份空的，页面会说 */
  static synchronized GsiCatalog get(Context c) {
    if (inst == null) {
      try (InputStream in = c.getAssets().open(ASSET)) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
        inst = parse(new String(o.toByteArray(), StandardCharsets.UTF_8));
      } catch (IOException e) {
        android.util.Log.e("GsiCatalog", "bad catalog", e);
        inst = new GsiCatalog("", new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
      }
    }
    return inst;
  }

  // ---- 读清单：多一个字段、少一个字段、格式不对都不认 ----

  static GsiCatalog parse(String json) throws IOException {
    try {
      JSONObject o = keys(new JSONObject(json), "checked", "compat", "sources", "entries", "images");
      java.util.Map<String, Compat> compat = new java.util.HashMap<>();
      JSONArray a = o.getJSONArray("compat");
      for (int i = 0; i < a.length(); i++) {
        JSONObject x = a.getJSONObject(i);
        // 带谷歌套件的要单独说时才写 gmsBoot、gmsWhy，两个一起；不写就和不带的一样
        boolean gms = x.has("gmsBoot") || x.has("gmsWhy");
        if (gms) keys(x, "android", "boot", "why", "gmsBoot", "gmsWhy", "otherBoot", "otherWhy");
        else keys(x, "android", "boot", "why", "otherBoot", "otherWhy");
        Compat c = new Compat();
        c.boot = boot(x, "boot");
        c.why = text(x, "why");
        c.gmsBoot = gms ? boot(x, "gmsBoot") : c.boot;
        c.gmsWhy = gms ? text(x, "gmsWhy") : c.why;
        c.otherBoot = boot(x, "otherBoot");
        c.otherWhy = text(x, "otherWhy");
        if (compat.put(text(x, "android"), c) != null) throw bad("compat " + i);
      }
      java.util.Map<String, Source> sources = new java.util.LinkedHashMap<>();
      a = o.getJSONArray("sources");
      for (int i = 0; i < a.length(); i++) {
        JSONObject x = keys(a.getJSONObject(i), "id", "name", "site", "about");
        Source s = new Source();
        s.id = match(x, "id", "[a-z0-9]+");
        s.name = name(x);
        s.site = https(x, "site");
        s.about = text(x, "about");
        if (sources.put(s.id, s) != null) throw bad("source " + s.id);
      }
      List<Entry> es = new ArrayList<>();
      Set<String> ids = new HashSet<>(), titles = new HashSet<>(), sums = new HashSet<>();
      boolean third = false;
      a = o.getJSONArray("entries");
      for (int i = 0; i < a.length(); i++) {
        JSONObject x = keys(a.getJSONObject(i), "id", "source", "android", "api", "name", "build", "date", "patch", "gms", "url",
            "size", "sha256", "unpacked", "hosts", "terms");
        Entry e = entry(x);
        e.source = sources.get(text(x, "source"));
        Compat c = compat.get(e.android);
        if (e.source == null || c == null || e.source.id.equals(EMULATOR)) throw bad(e.id);
        if (!(x.get("gms") instanceof Boolean)) throw bad(e.id + " gms");
        e.gms = x.getBoolean("gms");
        JSONArray h = x.getJSONArray("hosts");
        List<String> hosts = new ArrayList<>();
        for (int k = 0; k < h.length(); k++) {
          String s = h.getString(k);
          if (!s.matches("(\\*\\.)?([a-z0-9-]+\\.){1,4}[a-z]{2,}")) throw bad(e.id + " hosts");
          hosts.add(s);
        }
        e.hosts = Collections.unmodifiableList(hosts);
        // Google 的每一份都要先同意许可条款；第三方的没有
        String t = x.getString("terms");
        e.terms = t.isEmpty() ? null : https(x, "terms");
        if (e.google() != (e.terms != null)) throw bad(e.id + " terms");
        if (e.google() && third) throw bad(e.id + " order");
        third |= !e.google();
        // 在手机上开过的是 Google 的；别家的一个都没试过
        e.boot = !e.google() ? c.otherBoot : e.gms ? c.gmsBoot : c.boot;
        e.why = !e.google() ? c.otherWhy : e.gms ? c.gmsWhy : c.why;
        if (!ids.add(e.id) || !sums.add(e.sha256) || !titles.add(e.title())) throw bad(e.id + " twice");
        es.add(e);
      }
      List<Entry> images = new ArrayList<>();
      a = o.getJSONArray("images");
      for (int i = 0; i < a.length(); i++) {
        JSONObject x = keys(a.getJSONObject(i), "id", "android", "api", "name", "build", "date", "patch", "url", "size", "sha1", "sha256",
            "unpacked", "boot", "why");
        Entry e = entry(x);
        e.source = sources.get(EMULATOR);
        // 许可是 android-sdk-license，和 App 本来就下载的 Android 14 原版一样，不另外要人同意
        if (e.source == null || !e.url.startsWith(EMULATOR_URL)) throw bad(e.id);
        e.sha1 = match(x, "sha1", "[0-9a-f]{40}");
        e.hosts = Collections.emptyList();
        e.boot = boot(x, "boot");
        e.why = text(x, "why");
        if (!ids.add(e.id) || !sums.add(e.sha256) || !titles.add(e.title())) throw bad(e.id + " twice");
        images.add(e);
      }
      return new GsiCatalog(match(o, "checked", "20\\d\\d-[01]\\d-[0-3]\\d"), new ArrayList<>(sources.values()), es, images);
    } catch (JSONException | IllegalArgumentException e) {
      throw new IOException("系统清单读不出来：" + e.getMessage(), e);
    }
  }

  /** 两种都有的字段 */
  private static Entry entry(JSONObject x) throws IOException, JSONException {
    Entry e = new Entry();
    e.id = match(x, "id", "[A-Za-z0-9._-]+");
    e.android = match(x, "android", "\\d\\dL?");
    e.api = (int) number(x, "api", 29, 40);
    e.name = name(x);
    e.build = match(x, "build", "[A-Z0-9.]+");
    e.date = match(x, "date", "20\\d\\d-[01]\\d-[0-3]\\d");
    e.patch = match(x, "patch", "20\\d\\d-[01]\\d-[0-3]\\d");
    e.url = https(x, "url");
    e.size = number(x, "size", 100L << 20, 8L << 30);
    e.sha256 = match(x, "sha256", "[0-9a-f]{64}");
    e.unpacked = number(x, "unpacked", 500L << 20, 8L << 30);
    return e;
  }

  private static IOException bad(String what) {
    return new IOException("系统清单不对：" + what);
  }

  private static JSONObject keys(JSONObject o, String... want) throws IOException {
    Set<String> w = new HashSet<>(Arrays.asList(want));
    for (Iterator<String> it = o.keys(); it.hasNext(); ) {
      String k = it.next();
      if (!w.remove(k)) throw bad("多了 " + k);
    }
    if (!w.isEmpty()) throw bad("少了 " + w);
    return o;
  }

  private static String text(JSONObject o, String k) throws IOException, JSONException {
    if (!(o.get(k) instanceof String) || o.getString(k).trim().isEmpty()) throw bad(k);
    return o.getString(k);
  }

  private static String match(JSONObject o, String k, String re) throws IOException, JSONException {
    String s = text(o, k);
    if (!s.matches(re)) throw bad(k + " " + s);
    return s;
  }

  /** 会写进 INFO 的名字：不能有括号（INFO 靠它分段），也不能让 titleOf 改掉 */
  private static String name(JSONObject o) throws IOException, JSONException {
    String s = text(o, "name");
    if (s.contains("（") || s.contains("\n") || !SystemImport.titleOf(s).equals(s)) throw bad("name " + s);
    return s;
  }

  private static String https(JSONObject o, String k) throws IOException, JSONException {
    return match(o, k, "https://([a-z0-9-]+\\.){1,4}[a-z]{2,}(/[A-Za-z0-9._~%#/-]*)?");
  }

  private static long number(JSONObject o, String k, long min, long max) throws IOException, JSONException {
    Object v = o.get(k);
    if (!(v instanceof Integer || v instanceof Long)) throw bad(k);
    long n = ((Number) v).longValue();
    if (n < min || n > max) throw bad(k + " " + n);
    return n;
  }

  private static Boot boot(JSONObject o, String k) throws IOException, JSONException {
    return Boot.valueOf(match(o, k, "ok|untested|no").toUpperCase(java.util.Locale.ROOT));
  }
}
