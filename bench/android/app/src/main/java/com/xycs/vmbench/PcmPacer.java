package com.xycs.vmbench;

/**
 * 放声音的缓冲策略（纯计算，不碰安卓类）。虚拟机按自己的时钟送声音，手机按声卡的时钟放，两边总差一点，虚拟机还会被手机
 * 晾住几十毫秒：断流以后先垫一小段静音再放（不然马上又断），积得太多就丢（不然声音越来越晚）。单位都是帧。
 */
final class PcmPacer {
  /** 断流后垫到这么多 / 最多积这么多 */
  final int cushion, max;
  private long lastUnderruns;
  private boolean primed;
  long silenceFrames, droppedFrames;
  int underrunEvents;

  PcmPacer(int rate, int cushionMs, int maxMs) {
    cushion = (int) ((long) rate * cushionMs / 1000);
    max = (int) ((long) rate * maxMs / 1000);
  }

  /** 换了一个新的 AudioTrack：里面是空的，断流计数也从 0 开始 */
  void reset() {
    primed = false;
    lastUnderruns = 0;
  }

  /**
   * 来了一包声音，先问：大于 0 = 先垫这么多静音再写，小于 0 = 丢掉这么多，0 = 直接写。
   *
   * @param queued 已写进 AudioTrack、还没播出去的帧数
   * @param underruns AudioTrack.getUnderrunCount()（拿不到就一直给 0，靠 queued 判断）
   * @param need 积到多少帧系统才开始出声。比上限大时（蓝牙耳机、安卓 11 及以前）要让它积够，不然永远不出声
   */
  int onPacket(int frames, long queued, long underruns, int need) {
    boolean dry = !primed || underruns != lastUnderruns || queued <= 0;
    lastUnderruns = underruns;
    if (dry) {
      if (primed) underrunEvents++;
      primed = true;
      int pad = (int) Math.max(0, cushion - Math.max(0, queued));
      silenceFrames += pad;
      return pad;
    }
    long over = queued + frames - Math.max(max, need);
    if (over <= 0) return 0;
    int drop = (int) Math.min(frames, over);
    droppedFrames += drop;
    return -drop;
  }
}
