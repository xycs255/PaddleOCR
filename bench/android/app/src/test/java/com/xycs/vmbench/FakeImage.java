package com.xycs.vmbench;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 一份编出来的小「官方镜像」（GPT 磁盘 + super 动态分区，布局和真的一样）和一个假的下载服务器 */
final class FakeImage implements AndroidImage.Net {
  static final int SECTOR = 512, SUPER_LBA = 64, PART_SECTORS = 128;
  final byte[] zip;
  /** 每次连接从第几个字节要的 */
  final List<Long> asked = new ArrayList<>();
  /** 依次用掉的剧本：正数 = 发这么多字节后断网；0 = 正常发完；负数 = 回这个 HTTP 状态（取反）；用完以后都正常 */
  final List<Integer> script = new ArrayList<>();
  /** 不理 Range，总从头给（长度也是整个文件） */
  boolean ignoreRange;
  /** 公共 Wi-Fi 的登录页：200，几百字节的网页 */
  boolean portal;
  /** 发到这么多以后卡住，直到连接被断开（网络没断但不来数据） */
  int hangAfter = -1;
  /** 说自己有多长；负数 = 照实说 */
  long says = -1;

  /** 同一个假服务器，发别的文件（下载 GSI 的测试） */
  FakeImage(byte[] body) {
    zip = body;
  }

  FakeImage(int seed) throws IOException {
    this(seed, AndroidImage.PARTS, false);
  }

  /** 只有这几个分区的镜像（老版本没有 system_dlkm，安卓 10 连 product、system_ext 都没有）；ext4 = 每个分区带上 ext4 的标记 */
  FakeImage(int seed, String[] parts, boolean ext4) throws IOException {
    java.util.Random rnd = new java.util.Random(seed);
    int n = parts.length, data = 512;  // super 里从第 512 扇区开始放数据
    ByteBuffer d = ByteBuffer.allocate((SUPER_LBA + data + n * PART_SECTORS) * SECTOR).order(ByteOrder.LITTLE_ENDIAN);
    put(d, SECTOR, "EFI PART");
    d.putLong(SECTOR + 72, 2);
    d.putInt(SECTOR + 80, 4);
    d.putInt(SECTOR + 84, 128);
    int gpt = 2 * SECTOR + 128;  // 第二项是 super
    d.putLong(gpt + 32, SUPER_LBA);
    byte[] nm = "super".getBytes(StandardCharsets.UTF_16LE);
    for (int i = 0; i < nm.length; i++) d.put(gpt + 56 + i, nm[i]);
    int s = SUPER_LBA * SECTOR, h = s + 4096 + 8192, tables = h + 256;
    d.putInt(s + 4096, 0x616C4467);
    d.putInt(h, 0x414C5030);
    d.putInt(h + 8, 256);
    d.putInt(h + 44, n * 52 + 2 * n * 24);
    d.putInt(h + 80, 0);
    d.putInt(h + 84, n);
    d.putInt(h + 88, 52);
    d.putInt(h + 92, n * 52);
    d.putInt(h + 100, 24);
    for (int i = 0; i < n; i++) {  // 每个分区两段：一段数据、一段零填充
      put(d, tables + i * 52, parts[i]);
      d.putInt(tables + i * 52 + 40, 2 * i);
      d.putInt(tables + i * 52 + 44, 2);
      int e = tables + n * 52 + 2 * i * 24;
      d.putLong(e, PART_SECTORS);
      d.putLong(e + 12, data + (long) i * PART_SECTORS);
      d.putLong(e + 24, 8);
      d.putInt(e + 32, 1);
      byte[] b = new byte[PART_SECTORS * SECTOR];
      rnd.nextBytes(b);
      b[0] = (byte) (seed + i);
      if (ext4) {
        b[1080] = 0x53;
        b[1081] = (byte) 0xef;
      }
      System.arraycopy(b, 0, d.array(), s + (data + i * PART_SECTORS) * SECTOR, b.length);
    }
    ByteArrayOutputStream bo = new ByteArrayOutputStream();
    try (ZipOutputStream z = new ZipOutputStream(bo)) {
      ZipEntry ze = new ZipEntry("arm64-v8a/system.img");
      ze.setTime(1_700_000_000_000L);  // 不写就是当前时间：同一个 seed 编两次会不一样，「暂停后接着下」就偶尔校验不过
      z.putNextEntry(ze);
      z.write(d.array());
    }
    zip = bo.toByteArray();
  }

  private static void put(ByteBuffer d, int at, String s) {
    byte[] b = s.getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(b, 0, d.array(), at, b.length);
  }

  void into(AndroidImage im) throws Exception {
    im.net = this;
    im.zipSize = zip.length;
    StringBuilder sb = new StringBuilder();
    for (byte b : MessageDigest.getInstance("SHA-1").digest(zip)) sb.append(String.format("%02x", b));
    im.zipSha1 = sb.toString();
  }

  @Override
  public synchronized AndroidImage.Conn open(long from) {
    asked.add(from);
    int act = script.isEmpty() ? 0 : script.remove(0);
    byte[] body = portal ? "<html>请登录</html>".getBytes(StandardCharsets.UTF_8)
        : Arrays.copyOfRange(zip, ignoreRange ? 0 : (int) from, zip.length);
    int code = act < 0 ? -act : portal || ignoreRange || from == 0 ? 200 : 206;
    boolean[] closed = {false};
    return new AndroidImage.Conn() {
      @Override public int code() { return code; }
      @Override public long length() { return says < 0 ? body.length : says; }
      @Override public void close() {
        synchronized (closed) {
          closed[0] = true;
          closed.notifyAll();
        }
      }
      @Override public InputStream in() {
        return new InputStream() {
          final ByteArrayInputStream b = new ByteArrayInputStream(body);
          int sent;
          @Override public int read() { throw new UnsupportedOperationException(); }
          @Override public int read(byte[] x, int off, int len) throws IOException {
            if (act > 0) {
              if (sent >= act) throw new java.net.SocketException("Software caused connection abort");
              len = Math.min(len, act - sent);
            }
            if (hangAfter >= 0) {
              if (sent >= hangAfter) {
                synchronized (closed) {
                  while (!closed[0]) {
                    try {
                      closed.wait();
                    } catch (InterruptedException e) {
                      throw new IOException(e);
                    }
                  }
                }
                throw new java.net.SocketException("Socket closed");
              }
              len = Math.min(len, hangAfter - sent);
            }
            int n = b.read(x, off, len);
            if (n > 0) sent += n;
            return n;
          }
        };
      }
    };
  }
}
