package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/** 诊断摘要里「手机网络解析不了的域名」：网络程序的那一行（android/net/dns_patch.go 的 tally）要认得 */
public class NamesDigestTest {
  private static final String TITLE = "==手机网络解析不了的域名==\n";

  private static String digest(String... lines) {
    List<String> l = new ArrayList<>(Arrays.asList("[   1.0] init: x", "[   2.0] init: y"));
    l.addAll(Arrays.asList(lines));
    return LogDigest.digest(l, "手机", null);
  }

  @Test public void saysItInPlainWords() {
    String d = digest("vmnet: level=info msg=DNS：手机系统的解析器正常（4ms）", "vmnet: level=info msg=域名查不了：.cn 3 次",
        "vmnet: level=info msg=域名查不了：.cn 12 次、heytapmobi.com 5 次；其中 9 次是刚查过、直接答的");
    assertTrue(d, d.contains(TITLE + "次数（只写后缀，不写是哪个网站）：.cn 12 次、heytapmobi.com 5 次；其中 9 次是刚查过、直接答的\n"));
    assertEquals("只说一次，用最后一行", 2, d.split(TITLE, -1).length);
    assertTrue(d, d.contains("别的域名查得到") && !d.contains("一个都没有查到"));
  }

  @Test public void doesNotClaimTheRestWorks() {
    String d = digest("vmnet: level=info msg=DNS：查不了：手机系统的解析器没答；手机网络的 DNS 服务器（1 个）说「timeout」，用了 3.003s", "vmnet: level=info msg=域名查不了：.com 8 次");
    assertTrue(d, d.contains("一个都没有查到") && !d.contains("别的域名查得到"));
  }

  @Test public void silentWhenAllIsWell() {
    assertFalse(digest("vmnet: level=info msg=DNS：手机系统的解析器正常（4ms）", "别的程序也说 域名查不了：.cn 3 次").contains(TITLE));
  }
}
