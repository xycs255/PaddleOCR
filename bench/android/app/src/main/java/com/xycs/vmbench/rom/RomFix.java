package com.xycs.vmbench.rom;

/**
 * 开机时替厂商系统改的一处：改了什么、来由是什么。给界面、日志，和试开机那边用。做好以后不再变。
 *
 * <p>拿全部的：{@link RomSlot#fixes(boolean, boolean)}；只要从这个包里看出来的那几处属性：{@link RomSlot#found}。
 * 试开机试出来的不在这里，由那边自己记。
 */
public final class RomFix {
  public enum Kind {
    /** key 是属性名，value 是新的值（可以是空的） */
    PROP,
    /** key 是「包名/类名」，包留着 */
    COMPONENT,
    /** 整个停掉的应用 */
    APP,
    /** 关掉的厂商功能；value 是 1 的是登记上的 */
    FEATURE,
    /** 换成空的，或者多放一个的文件 */
    FILE,
    /** 不启动的后台程序，key 是「脚本 名字」 */
    SERVICE,
    /** 挂载 */
    MOUNT,
    /** 从安卓 14 原版拿来补上的 */
    ADD
  }

  public enum From {
    /** 从这个包里看出来的 */
    ROM("从包里看出来"),
    /** 这一系厂商都要的，写死在 App 里 */
    MAKER("这一系都要"),
    /** 换了底座就要，和是哪家的没有关系：标准布局写的都是这种 */
    BASE("厂商系统都要"),
    /** 跟着开发者选项「厂商系统减负」 */
    LEAN("厂商系统减负"),
    /** 跟着开发者选项「同时收广播的应用减半」 */
    FEW("同时收广播减半");

    public final String label;

    From(String label) {
      this.label = label;
    }
  }

  public final Kind kind;
  public final From from;
  public final String key, value;
  /** 做了什么，一句话，没有句号 */
  public final String what;
  /** 来由：为什么要改，凭什么 */
  public final String why;

  RomFix(Kind kind, From from, String key, String value, String what, String why) {
    this.kind = kind;
    this.from = from;
    this.key = key;
    this.value = value;
    this.what = RomReport.plain(what);
    this.why = RomReport.plain(why);
  }

  /** 不会变的编号，比如 prop:media.settings.xml、component:包名/类名。存盘、开关都用它 */
  public String id() {
    return kind.name().toLowerCase(java.util.Locale.ROOT) + ":" + key;
  }

  /** 能不能单独关掉（把 id 交给 {@link RomSlot#plan(boolean, boolean, java.util.Set)}）。写死的那些各有各的开关，或者关了就开不了机 */
  public boolean canTurnOff() {
    return from == From.ROM && kind == Kind.PROP;
  }

  /** 日志里的一行 */
  @Override
  public String toString() {
    return what + "（" + from.label + "；来由：" + why + "）";
  }
}
