package com.xycs.vmbench;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import org.junit.Test;

public class DownloadRetryTest {
  private int slept, attempts;
  private long have;
  private boolean stop;
  private int stopAfter = Integer.MAX_VALUE;

  private final DownloadRetry.Env env = new DownloadRetry.Env() {
    @Override public boolean stopped() { return stop || slept >= stopAfter; }
    @Override public long have() { return have; }
    @Override public void broke(String why, int secs) {}
    @Override public void waiting(String why, int secs, int tryNo) {}
    @Override public void sleepSecond() { slept++; }
  };

  @Test public void givesUpAfterAllWaitsWithAReason() throws Exception {
    try {
      DownloadRetry.run(() -> { attempts++; throw new DownloadRetry.NetError("x", new UnknownHostException("dl.google.com")); }, env);
      fail();
    } catch (IOException e) {
      assertTrue(e.getMessage(), e.getMessage().startsWith("连不上下载服务器") && e.getMessage().contains("继续"));
    }
    assertEquals(7, attempts);
    assertEquals(5 + 15 + 30 + 60 * 3, slept);
  }

  @Test public void progressResetsTheCount() throws Exception {
    DownloadRetry.run(() -> {
      if (++attempts > 20) return;
      have += 1000;
      throw new DownloadRetry.NetError("x", new SocketTimeoutException());
    }, env);
    assertEquals(21, attempts);
    assertEquals(20 * 5, slept);
  }

  @Test public void pauseWhileWaitingStopsWithinASecond() throws Exception {
    stopAfter = 3;
    try {
      DownloadRetry.run(() -> { attempts++; throw new DownloadRetry.NetError("x", null); }, env);
      fail();
    } catch (DownloadRetry.Stopped e) {
      assertEquals("已暂停", e.getMessage());
    }
    assertEquals(3, slept);
    assertEquals(1, attempts);
  }

  @Test public void fullDiskIsNotRetried() throws Exception {
    try {
      DownloadRetry.run(() -> { attempts++; throw new IOException("write failed: ENOSPC (No space left on device)"); }, env);
      fail();
    } catch (IOException e) {
      assertEquals("手机空间不够", FriendlyError.of(e));
    }
    assertEquals(1, attempts);
  }

  @Test public void reasonsAreChinese() {
    assertEquals("网络太慢或断了", FriendlyError.of(new DownloadRetry.NetError("a", new SocketTimeoutException("timeout"))));
    assertEquals("不认识的镜像", FriendlyError.of(new IOException("不认识的镜像")));
    assertEquals("NullPointerException", FriendlyError.of(new NullPointerException()));
    assertEquals("手机给 App 的内存不够", FriendlyError.of(new OutOfMemoryError()));
  }
}
