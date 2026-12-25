package com.xycs.vmbench.rom;

/** 取消和时间上限。每读一块、每解一段、每个长循环都问一次；内容是别人给的，凡是次数由它定的循环都要问 */
final class Guard {
  private volatile boolean cancel;
  private final long end;

  Guard(long limitMs) {
    end = System.nanoTime() + limitMs * 1000000L;
  }

  void cancel() {
    cancel = true;
  }

  void tick() throws RomException {
    if (cancel) throw new RomException(RomException.Kind.CANCELLED, "已取消");
    if (System.nanoTime() - end > 0) throw new RomException(RomException.Kind.TIMEOUT, "检查用的时间太长，已经停下");
  }

  /** 给别人的解压器喂数据用：每读一点就问一次。它们在里面绕很久也停得下来（比如一段里塞一百万个空块） */
  java.io.InputStream watch(final byte[] b) {
    return new java.io.InputStream() {
      private int p, calls;

      private void ask() throws RomException {
        if ((++calls & 63) == 0) tick();
      }

      @Override
      public int read() throws RomException {
        ask();
        return p < b.length ? b[p++] & 0xff : -1;
      }

      @Override
      public int read(byte[] to, int off, int len) throws RomException {
        ask();
        if (len == 0) return 0;
        int n = Math.min(len, b.length - p);
        if (n <= 0) return -1;
        System.arraycopy(b, p, to, off, n);
        p += n;
        return n;
      }

      @Override
      public int available() {
        return b.length - p;
      }
    };
  }
}
