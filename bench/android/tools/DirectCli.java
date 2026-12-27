package com.xycs.vmbench.rom;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 在电脑上做「系统文件直接映射」的仓库，和手机上是同一份代码：
 *   DirectCli <放哪> <最多多少 MB> <线程> <名字=镜像>...
 * 放哪那个目录里得到 direct.bin、direct.txt 和 list.txt（每行：镜像下标 ino size data_off sha256 路径）。
 */
public final class DirectCli {
  public static void main(String[] a) throws Exception {
    File dir = new File(a[0]);
    List<DirectBuild.Disk> disks = new ArrayList<>();
    for (int i = 3; i < a.length; i++) disks.add(new DirectBuild.Disk(a[i].substring(0, a[i].indexOf('=')), new File(a[i].substring(a[i].indexOf('=') + 1))));
    long t = System.nanoTime();
    DirectBuild b = new DirectBuild(disks, dir, Long.parseLong(a[1]) << 20, Integer.parseInt(a[2]), 3_600_000, null);
    DirectStore s = b.build(n -> {
      System.out.println("要 " + (n >> 20) + " MB，挑好用了 " + (System.nanoTime() - t) / 1000000 + " 毫秒");
      return dir.getUsableSpace() - n > 1L << 30;
    }, null);
    System.out.println(s.note() + "；" + b.note() + "；用了 " + (System.nanoTime() - t) / 1000000 + " 毫秒");
    Files.write(new File(dir, "list.txt").toPath(), b.list());
    long u = System.nanoTime();
    DirectStore.State st = DirectStore.state(dir, disks);
    System.out.println("开机前核对 " + (System.nanoTime() - u) / 1000 + " 微秒：" + (st.store != null ? "能用" : "不能用：" + st.why));
    if (st.store == null) System.exit(1);
  }
}
