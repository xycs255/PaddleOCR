package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import org.junit.Test;

/** 送给网络程序的那一行；对面的解析在 android/net/dns_patch_test.go */
public class NetDnsTest {
  @Test public void line() throws Exception {
    InetAddress a = InetAddress.getByName("192.168.1.1"), b = InetAddress.getByName("2001:db8::1");
    assertEquals("dns 192.168.1.1,2001:db8:0:0:0:0:0:1", NetDns.line(Arrays.asList(a, b), false));
    byte[] ll = InetAddress.getByName("fe80::1").getAddress();
    assertEquals("dns fe80:0:0:0:0:0:0:1%7", NetDns.line(Arrays.asList(Inet6Address.getByAddress(null, ll, 7)), false));
    assertEquals("dns ", NetDns.line(new ArrayList<>(), false));
    assertEquals("网络：手机现在用 Wi-Fi，经过 VPN：是，手机确认能上网：否", NetSteps.network("Wi-Fi", true, false));
    assertEquals("指定了私人 DNS 就不能送", "dns private", NetDns.line(Arrays.asList(a), true));
  }
}
