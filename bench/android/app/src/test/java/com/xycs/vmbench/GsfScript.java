package com.xycs.vmbench;

/** 给 com.xycs.vmclip 那边的单测看的 */
public final class GsfScript {
  public static String get() {
    return GuestShell.show(VmEngine.GSF);
  }
}
