package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 打进 App 的系统清单：读得出来、该有的都有、地址只在那几家；坏一点点整份都不认。还有跳转只许去清单里写的主机 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class GsiCatalogTest {
  private static String shipped() throws IOException {
    try (InputStream in = RuntimeEnvironment.getApplication().getAssets().open(GsiCatalog.ASSET)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test public void shippedListIsComplete() throws Exception {
    GsiCatalog c = GsiCatalog.parse(shipped());
    Set<String> plain = new HashSet<>(), gms = new HashSet<>(), used = new HashSet<>();
    for (GsiCatalog.Entry e : c.entries) {
      used.add(e.source.id);
      URL u = new URL(e.url);
      if (e.google()) {
        (e.gms ? gms : plain).add(e.android);
        assertEquals("dl.google.com", u.getHost());
        assertTrue(e.id, e.hosts.isEmpty() && e.url.endsWith(".zip"));
        assertTrue(e.terms, e.terms.startsWith("https://developer.android.com/topic/generic-system-image/releases"));
      } else {
        assertTrue(e.url, u.getHost().equals("github.com") || u.getHost().equals("sourceforge.net"));
        assertFalse(e.id, e.gms || e.hosts.isEmpty() || e.boot == GsiCatalog.Boot.OK);
      }
      // 名字和来源写进 INFO 以后，还得拆得回来
      String info = e.title() + "（ext4，1900 MB，" + e.origin() + "）";
      assertEquals(e.title(), SystemImport.titleOf(info));
      assertTrue(e.is(info));
      for (GsiCatalog.Entry o : c.entries) assertEquals(o == e, o.is(info));
    }
    Set<String> all = new HashSet<>(Arrays.asList("10", "11", "12L", "13", "14", "15", "16", "17"));
    assertEquals(all, plain);
    assertEquals(all, gms);
    for (GsiCatalog.Entry e : c.images) used.add(e.source.id);
    assertEquals(c.sources.size(), used.size());
    assertTrue(c.entries.get(0).google());
    // 手动导入的同名文件不能被当成下载来的
    assertFalse(c.entries.get(0).is(c.entries.get(0).title() + "（ext4，1900 MB）"));
  }

  /** 官方模拟器镜像：安卓 10 到 13 各一份，只有 13 在手机上开到过桌面；同版本开不了机的 GSI 指过去 */
  @Test public void emulatorImages() throws Exception {
    GsiCatalog c = GsiCatalog.parse(shipped());
    List<String> versions = new java.util.ArrayList<>();
    for (GsiCatalog.Entry e : c.images) {
      versions.add(e.api + " " + e.android);
      assertTrue(e.id, e.image() && !e.google() && !e.gms && e.api < 34);
      assertEquals(e.id, e.api == 33 ? GsiCatalog.Boot.OK : GsiCatalog.Boot.UNTESTED, e.boot);
      assertTrue(e.url, e.url.startsWith(GsiCatalog.EMULATOR_URL) && e.url.endsWith(".zip") && e.hosts.isEmpty());
      assertTrue(e.sha1.matches("[0-9a-f]{40}") && e.sha256.matches("[0-9a-f]{64}"));
      assertEquals(e, c.find(e.id));
      String info = e.title() + "（ext4，1900 MB，" + e.origin() + "）";
      assertEquals(e.title(), SystemImport.titleOf(info));
      for (GsiCatalog.Entry o : c.images) assertEquals(o == e, o.is(info));
      for (GsiCatalog.Entry o : c.entries) assertFalse(o.is(info));
    }
    assertEquals(Arrays.asList("33 13", "32 12L", "31 12", "30 11", "29 10"), versions);
    for (GsiCatalog.Entry e : c.entries) {
      assertFalse(e.image());
      GsiCatalog.Entry i = c.instead(e);
      assertEquals(e.id, e.boot == GsiCatalog.Boot.NO, i != null);
      if (i != null) assertEquals(e.android, i.android);
    }
    String s = shipped();
    GsiCatalog.Entry e = c.images.get(0);
    for (String[] w : new String[][] {{e.sha1, e.sha1.substring(1)}, {e.sha1, e.sha1.toUpperCase()}, {e.sha256, "x"}, {e.url, e.url.replace("sys-img/android", "elsewhere")},
        {"\"sha1\": \"" + e.sha1 + "\", ", ""}, {"\"images\"", "\"imagez\""}, {"\"source\": \"google\"", "\"source\": \"emulator\""}}) {
      assertTrue(w[0], s.contains(w[0]));
      refuse(s.replaceFirst(java.util.regex.Pattern.quote(w[0]), java.util.regex.Matcher.quoteReplacement(w[1])), w[0] + " -> " + w[1]);
    }
  }

  private static void refuse(String json, String what) {
    try {
      GsiCatalog.parse(json);
    } catch (IOException e) {
      return;
    }
    fail("认了坏的清单：" + what);
  }

  @Test public void anythingOddIsRefused() throws Exception {
    String s = shipped();
    GsiCatalog.Entry e = GsiCatalog.parse(s).entries.get(0);
    String[][] swaps = {
        {e.sha256, e.sha256.substring(1)}, {e.sha256, e.sha256.toUpperCase()}, {"\"size\": " + e.size, "\"size\": 12"},
        {"\"size\": " + e.size, "\"size\": \"" + e.size + "\""}, {e.url, e.url.replace("https:", "http:")},
        {e.url, "https://user@dl.google.com/x.zip"}, {"\"gms\": false", "\"gms\": \"false\""}, {"\"terms\": \"" + e.terms, "\"terms\": \""},
        {"\"patch\"", "\"path\""}, {"\"date\": \"" + e.date, "\"date\": \"昨天"}, {"\"source\": \"google\"", "\"source\": \"nobody\""},
        {"\"name\": \"" + e.name, "\"name\": \"a（b"}, {"\"name\": \"" + e.name, "\"name\": \"a.img"}, {"\"boot\": \"no\"", "\"boot\": \"maybe\""},
        {"\"checked\"", "\"extra\": 1, \"checked\""}, {"\"*.dl.sourceforge.net\"", "\"*\""},
    };
    for (String[] w : swaps) {
      assertTrue(w[0], s.contains(w[0]));
      refuse(s.replaceFirst(java.util.regex.Pattern.quote(w[0]), java.util.regex.Matcher.quoteReplacement(w[1])), w[1]);
    }
    refuse(s.substring(0, s.length() / 2), "半截");
    refuse(s.replaceFirst("\"gmsBoot\": \"untested\", ", ""), "只有 gmsWhy");
    refuse(s.replace("\"terms\": \"\"", "\"terms\": \"" + e.terms + "\""), "第三方带条款");
  }

  @Test public void everyVersionSaysWhetherItBoots() {
    GsiCatalog c = GsiCatalog.get(RuntimeEnvironment.getApplication());
    assertNotNull(c.find("google-UQ1A.231205.015-aosp"));
    for (GsiCatalog.Entry e : c.entries) {
      assertTrue(e.why.length() > 10);
      if (e.api < 34) assertEquals("vendor 是 Android 14 的：" + e.id, GsiCatalog.Boot.NO, e.boot);
      if (e.boot == GsiCatalog.Boot.OK) assertTrue("只有 Google 的 14 到 17 开过：" + e.id, e.google() && e.api >= 34);
      if (e.google() && e.api >= 34) assertEquals("带套件的 14 没人开过：" + e.id, e.api == 34 && e.gms ? GsiCatalog.Boot.UNTESTED : GsiCatalog.Boot.OK, e.boot);
    }
  }

  /** 假的 https 连接：答什么状态、让转到哪，记下带没带 Range */
  private static URL fake(String url, java.util.Map<String, Object> answers, List<String> asked) throws Exception {
    return new URL(null, url, new java.net.URLStreamHandler() {
      @Override protected java.net.URLConnection openConnection(URL u) {
        return new java.net.HttpURLConnection(u) {
          final Object a = answers.get(u.getHost());
          @Override public int getResponseCode() {
            asked.add(u.getHost() + " " + getRequestProperty("Range") + " " + getInstanceFollowRedirects());
            return a instanceof Integer ? (Integer) a : 302;
          }
          @Override public String getHeaderField(String k) { return k.equals("Location") && a instanceof String ? (String) a : null; }
          @Override public void disconnect() {}
          @Override public boolean usingProxy() { return false; }
          @Override public void connect() {}
        };
      }
    });
  }

  @Test public void everyHopAsksForTheSameRest() throws Exception {
    List<String> asked = new java.util.ArrayList<>(), hosts = Arrays.asList("b.example.com", "*.c.example.com");
    java.util.Map<String, Object> net = new java.util.HashMap<>();
    net.put("a.example.com", "https://b.example.com/x");
    net.put("b.example.com", "https://m1.c.example.com/y?s=1");
    net.put("m1.c.example.com", 206);
    assertEquals(206, Downloader.https(fake("https://a.example.com/f", net, asked), hosts, 500).code());
    assertEquals(Arrays.asList("a.example.com bytes=500- false", "b.example.com bytes=500- false", "m1.c.example.com bytes=500- false"), asked);
    asked.clear();
    net.put("b.example.com", "https://a.example.com/f");
    try {
      Downloader.https(fake("https://a.example.com/f", net, asked), hosts, 0).code();
      fail("转个不停");
    } catch (Downloader.Refused e) {
      assertEquals(6, asked.size());
    }
    asked.clear();
    net.put("a.example.com", "https://login.example.net/");
    try {
      Downloader.https(fake("https://a.example.com/f", net, asked), hosts, 0).code();
      fail("跟去了没列的主机");
    } catch (Downloader.Refused e) {
      assertEquals(1, asked.size());
    }
  }

  @Test public void redirectsOnlyGoToListedHosts() throws Exception {
    List<String> hosts = Arrays.asList("downloads.sourceforge.net", "*.dl.sourceforge.net");
    Downloader.Allowed a = new Downloader.Allowed("sourceforge.net", hosts);
    URL from = new URL("https://sourceforge.net/projects/x/download");
    assertEquals("https://sourceforge.net/other", a.next(from, "/other").toString());
    assertEquals("netix.dl.sourceforge.net", a.next(from, "https://netix.dl.sourceforge.net/a?b=c").getHost());
    assertEquals("downloads.sourceforge.net", a.next(from, "https://DOWNLOADS.sourceforge.net:443/a").getHost().toLowerCase());
    for (String bad : new String[] {"http://downloads.sourceforge.net/a", "https://dl.sourceforge.net/a", "https://evil-dl.sourceforge.net/a",
        "https://downloads.sourceforge.net.evil.com/a", "https://x@downloads.sourceforge.net/a", "https://downloads.sourceforge.net:8443/a",
        "https://192.168.1.1/login", "ftp://downloads.sourceforge.net/a", "", null})
      try {
        a.next(from, bad);
        fail("跟过去了：" + bad);
      } catch (Downloader.Refused expected) {
      }
    // 清单里没写跳转的（Google）：哪也不许去
    Downloader.Allowed g = new Downloader.Allowed("dl.google.com", new java.util.ArrayList<>());
    try {
      g.next(new URL("https://dl.google.com/a"), "https://downloads.sourceforge.net/a");
      fail();
    } catch (Downloader.Refused e) {
      assertTrue(e.getMessage(), e.getMessage().contains("downloads.sourceforge.net"));
    }
  }
}
