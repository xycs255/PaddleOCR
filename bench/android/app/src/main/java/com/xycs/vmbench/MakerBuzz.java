package com.xycs.vmbench;

import com.xycs.vmbench.rom.HapFiles;
import com.xycs.vmbench.rom.RomSlot;
import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 厂商自己读波形文件的触感（魅族 Flyme），App 这边什么时候去找名字、什么时候记：导入完找一遍；以前导入的，头一次开机时补找，
 * 最多等 {@link #WAIT_MS}，没找完的在后台接着找，下次开机用；开着机时再从系统日志里学。怎么找见 {@link HapFiles}。
 * 一加（OPLUS）走的是另一条路（rom.h 的 haptics），这里一概不管。
 */
final class MakerBuzz {
  static final long WAIT_MS = 3000, LIMIT_MS = 120_000;
  /** 到桌面以后什么时候从系统日志里学：头几分钟点得最多，日志又会被后面的盖掉 */
  static final long[] LEARN_MS = {120_000, 480_000, 1_800_000};

  private MakerBuzz() {}

  interface Say {
    void note(String s);
  }

  interface Shell {
    GuestShell.Res run(String script, int ms) throws IOException;
  }

  private static HapFiles find(SystemImport s, List<File> logs) {
    Map<String, File> parts = new HashMap<>();
    for (String p : new String[] {"system", "system_ext"}) if (s.part(p).exists()) parts.put(p, s.part(p));
    return HapFiles.find(s.dir, parts, logs, LIMIT_MS);
  }

  /** 刚导入完。找不到、出错都不影响导入 */
  static void imported(SystemImport s, RomSlot rom) {
    if (rom == null || rom.oplus()) return;
    find(s, new java.util.ArrayList<>());
  }

  /** 这次开机清单里要加的那一行；没有这回事、还没找出来是 null */
  static String line(SystemImport s, RomSlot rom, List<File> logs, Say say) {
    if (s == null || rom == null || rom.oplus()) return null;
    HapFiles h = HapFiles.read(s.dir);
    boolean first = h == null;
    if (first || !h.whole) {
      long t = System.nanoTime();
      Thread th = new Thread(() -> find(s, logs), "maker-buzz");
      th.setDaemon(true);
      if (!first) th.setPriority(Thread.MIN_PRIORITY);  // 没人等它：别和开机抢 CPU（安卓上这一档就是后台的）
      th.start();
      if (first) {
        try {
          th.join(WAIT_MS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        th.setPriority(Thread.MIN_PRIORITY);  // 不等了，也一样。已经找完的没有影响
        h = HapFiles.read(s.dir);
        say.note("头一次在这套系统里找厂商自己的触感：" + (h == null ? "还没找完，下次开机再用" : !h.any() ? "没有这种" : "有，" + h.size() + " 个名字" + (h.whole ? "" : "（还没找完，先用着）"))
            + "，等了 " + (System.nanoTime() - t) / 1_000_000 + " 毫秒");
      }
    }
    return h == null ? null : h.line();
  }

  /** 从正开着的虚拟机里学几个新名字。别在界面线程调 */
  static void learn(File dir, Shell sh, Say say) {
    try {
      List<String> l = HapFiles.learned(dir, sh.run(HapFiles.script(), 20_000).outText());
      if (!l.isEmpty()) say.note("厂商自己的触感又认识了 " + l.size() + " 个：" + String.join("、", l));
    } catch (IOException ignored) {  // 正忙着、正在关机：下一次再说
    }
  }
}
