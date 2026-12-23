package com.xycs.vmbench;

import java.io.IOException;

/**
 * 下载断了自动接着下：切 Wi-Fi、进电梯、息屏省电都会断一下，不该让人回来点「继续」。
 * 只有网络上的错（{@link NetError}）才重试；空间不够、服务器说没有这个文件，重试也没用。
 */
final class DownloadRetry {
  /** 每次等几秒；用完就放弃。又下到了新的数据就从头数 */
  static final int[] WAIT_SECONDS = {5, 15, 30, 60, 60, 60};

  /** 网络上的错，等一会儿再试可能就好了；cause 是原来的异常 */
  static final class NetError extends IOException {
    NetError(String msg, Throwable cause) {
      super(msg, cause);
    }
  }

  /** 用户按了暂停 / 取消 */
  static final class Stopped extends IOException {
    Stopped() {
      super(PAUSED);
    }
  }

  static final String PAUSED = "已暂停";

  interface Attempt {
    void run() throws Exception;
  }

  interface Env {
    boolean stopped();

    /** 已经下到多少字节：比上次断的时候多，说明网络通过，重试次数清零 */
    long have();

    /** 断了一次，等 secs 秒再试（记日志用，每次断只调一回） */
    void broke(String why, int secs);

    /** 等的时候每秒一次；secs = 0 是这就开始重试 */
    void waiting(String why, int secs, int tryNo);

    void sleepSecond() throws InterruptedException;
  }

  private DownloadRetry() {}

  static void run(Attempt a, Env env) throws Exception {
    int tries = 0;
    long had = env.have();
    while (true) {
      try {
        a.run();
        return;
      } catch (NetError e) {
        if (env.stopped()) throw new Stopped();
        long now = env.have();
        if (now > had) tries = 0;
        had = now;
        String why = FriendlyError.of(e);
        if (tries >= WAIT_SECONDS.length) throw new IOException(why + "。试了 " + tries + " 次都没接上，点「继续」会接着下");
        env.broke(why, WAIT_SECONDS[tries]);
        for (int s = WAIT_SECONDS[tries]; s > 0; s--) {
          env.waiting(why, s, tries + 1);
          env.sleepSecond();
          if (env.stopped()) throw new Stopped();
        }
        tries++;
        env.waiting(why, 0, tries);
      }
    }
  }
}
