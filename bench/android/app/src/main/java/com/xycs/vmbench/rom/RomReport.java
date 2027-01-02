package com.xycs.vmbench.rom;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** 「ROM 检查」的结果。做好以后不再变，可以在别的线程上读 */
public final class RomReport {
  public enum Result {
    /** 没查到明显缺的。不等于能开机 */
    GREEN("绿"),
    /** 有要处理的，有办法试；或者有 {@link RomSlot#told} 的 */
    YELLOW("黄"),
    /** 有现在补不了的（包括要等另一个底座的）。多半开不了机，能不能导入另外看 {@link RomSlot#why} */
    RED("红"),
    /** 关键的地方没读出来或者没找到，不下结论 */
    UNKNOWN("没有结论");

    public final String label;

    Result(String label) {
      this.label = label;
    }
  }

  public enum State {
    HAVE("没问题"),
    /** 每个厂商包都要做的那几样 */
    ADAPT("要适配"),
    /** 缺了的、多出来会坏事的都算，有办法试 */
    FIX("要处理"),
    CANNOT("现在补不了"),
    UNSURE("不确定"),
    INFO("说明");

    public final String label;

    State(String label) {
      this.label = label;
    }
  }

  /** 一条归哪一栏。由 {@link RomSlot#fate} 定，和能不能导入是同一个判断 */
  public enum Fate {
    SELF("App 会自己处理"),
    /** 不拦着导入，会怎样要开机看 */
    BOOT("开机才知道"),
    /** 多半开不了机。只有 {@link RomSlot#hard} 的那几条不让导入 */
    NO("处理不了");

    public final String label;

    Fate(String label) {
      this.label = label;
    }
  }

  public enum Group {
    PACKAGE("这个包"),
    /** 不要写成「能不能开机」：下面一排「没问题」会被当成回答 */
    BOOT("开机时要用的"),
    SCREEN("画面和系统库"),
    MAKER("厂商接口"),
    DEVICE("机型和硬件");

    public final String label;

    Group(String label) {
      this.label = label;
    }
  }

  public static final class Item {
    /** 规则的编号，不会改，比如 sel.map */
    public final String id;
    public final Group group;
    public final String title;
    public final State state;
    /** 一句说明 */
    public final String text;
    /** 依据：路径、名字、属性值 */
    public final List<String> evidence;
    /** 「不确定」是因为没读出来，不是查过了没找到 */
    public final boolean unread;

    Item(String id, Group group, String title, State state, String text, List<String> evidence) {
      this(id, group, title, state, text, evidence, false);
    }

    Item(String id, Group group, String title, State state, String text, List<String> evidence, boolean unread) {
      this.id = id;
      this.group = group;
      this.title = title;
      this.state = state;
      this.text = plain(text);
      List<String> l = new ArrayList<>(evidence.size());
      for (String s : evidence) l.add(plain(s));
      this.evidence = Collections.unmodifiableList(l);
      this.unread = unread;
    }
  }

  public static final class Part {
    public final String name;
    public final long size;
    /** ext4、erofs…… 不是装文件的分区是空的 */
    public final String fs;
    /** 开机用得着的（系统这一边）；不然就是芯片、内核、固件那边的，不用它 */
    public final boolean used;
    /** 认得这个名字。不认得又装着文件的，里面没有查 */
    public final boolean known;

    Part(String name, long size, String fs, boolean used, boolean known) {
      this.known = known;
      this.name = name;
      this.size = size;
      this.fs = fs;
      this.used = used;
    }
  }

  /** 有没读出来的地方时要带上的一句 */
  public static final String NOT_MISSING = "没读出来不等于没有。";

  /** 页面上必须一直看得到的几句 */
  public static final String NOT_PROMISE = "这里只读了包，没有开过机。能导入不等于一定能开机。";
  public static final String ONLY_CHECK = "导入厂商的系统还在试验，能不能导入看上面那一句。没试过的机型和版本很可能到不了桌面。";
  public static final String DONT_FLASH = "不要把这个包刷进真手机：版本不对可能刷坏，资料也会丢。";
  public static final List<String> NOTICES =
      Collections.unmodifiableList(Arrays.asList(NOT_PROMISE, ONLY_CHECK, DONT_FLASH));

  public final Result result;
  /** 一句结论 */
  public final String headline;
  /** 哪家的系统和版本，比如「ColorOS / OxygenOS / realme UI 14.0.0」；认不出是空的 */
  public final String system;
  /** 包是给哪个机型的；认不出是空的 */
  public final String model;
  /** 「安卓 14（API 34）」；认不出是「不确定」 */
  public final String android;
  public final int sdk;
  /** 包的格式 */
  public final String format;
  /** 开机要用的分区解开后一共多大 */
  public final long bytes;
  public final List<Part> parts;
  /** 按规则表的顺序 */
  public final List<Item> items;
  public final long tookMs;
  /** 导入要用的；{@link RomSlot#why} 不是 null 就不能导入。检查完才有 */
  RomSlot slot;

  public RomSlot slot() {
    return slot;
  }

  // ---- 结论 ----

  /** 能不能导入。和真的导入时查的是同一样东西 */
  public boolean canImport() {
    return slot != null && slot.why == null;
  }

  /** 归这一栏的，按规则表的顺序 */
  public List<Item> of(Fate x) {
    List<Item> l = new ArrayList<>();
    for (Item i : items) if (RomSlot.fate(i) == x) l.add(i);
    return l;
  }

  /** 能不能导入，几个字的 */
  public String verdict() {
    return slot == null ? "还不知道能不能导入" : slot.why == null ? "可以导入" : "现在不能导入";
  }

  /** 接在 {@link #verdict} 后面的：能导入的写占多大、几处 App 会处理、不能保证什么；不能的写原因 */
  public String because() {
    if (slot == null) return "请重新检查一次。";
    if (slot.why != null) return slot.why + "。";
    int self = of(Fate.SELF).size(), boot = of(Fate.BOOT).size(), no = of(Fate.NO).size();
    return "解开后占 " + size(slot.bytes()) + "。" + (self == 0 ? "" : "有 " + self + " 处不一样，App 会自己处理。") + (boot == 0 ? "" : "还有 " + boot + " 处要开机才知道。") + (no == 0 ? "" : "还有 " + no + " 处补不了。") + promise();
  }

  /** 上面两样连成的一句，复制的文字里用 */
  public String conclusion() {
    return verdict() + (canImport() ? "，" : "：") + because();
  }

  /** 开到过桌面的才说开到过，别的照实说不保证。{@link RomKnow#BOOTED} 里的都是一加的布局，标准布局的先说：同一个机型也可能刷了别的系统 */
  String promise() {
    if (result == Result.RED) return "很可能开不了机。";
    if (slot != null && slot.why == null && !slot.more().isEmpty()) return "带着 " + slot.more() + " 的布局还没在手机上试过，不保证能到桌面。";
    if (slot != null && slot.why == null && !slot.oplus()) return "这种布局（" + RomSlot.STANDARD + "）" + RomSlot.SEEN + "，不保证能到桌面。";
    for (String[] b : RomKnow.BOOTED) {
      if (!(" " + model + " ").contains(" " + b[0] + " ")) continue;
      return java.util.regex.Pattern.compile("(^|[^0-9.])" + java.util.regex.Pattern.quote(b[1]) + "($|[^0-9])").matcher(system).find()
          ? "这个机型的 " + b[1] + " 开到过桌面，还有不好用的地方。" : "这个机型只有 " + b[1] + " 开到过桌面，这一版没开过，不保证能到桌面。";
    }
    return model.isEmpty() ? "看不出是什么机型，不保证能到桌面。" : "还没在这个机型上开成过，不保证能到桌面。";
  }

  RomReport(Result result, String headline, String system, String model, String android, int sdk, String format, long bytes, List<Part> parts,
      List<Item> items, long tookMs) {
    this.result = result;
    this.headline = headline;
    this.system = system;
    this.model = model;
    this.android = android;
    this.sdk = sdk;
    this.format = format;
    this.bytes = bytes;
    this.parts = Collections.unmodifiableList(parts);
    this.items = Collections.unmodifiableList(items);
    this.tookMs = tookMs;
  }

  public List<Item> of(Group g) {
    List<Item> l = new ArrayList<>();
    for (Item i : items) if (i.group == g) l.add(i);
    return l;
  }

  public int count(State s) {
    int n = 0;
    for (Item i : items) if (i.state == s) n++;
    return n;
  }

  /** 有没有哪一条是没读出来的 */
  public boolean unread() {
    for (Item i : items) if (i.unread) return true;
    return false;
  }

  /**
   * 包里来的名字、属性值，和带着它们的话，都要过这里：换行会在复制的文字里多出一行假结论，
   * 控制方向的字符能把字倒过来显示。换行、控制字符、看不见的格式字符、落单的半个字都换成问号。
   */
  static String plain(String s) {
    StringBuilder b = null;
    for (int i = 0; i < s.length(); ) {
      int c = s.codePointAt(i), n = Character.charCount(c), t = Character.getType(c);
      if (t == Character.CONTROL || t == Character.FORMAT || t == Character.LINE_SEPARATOR || t == Character.PARAGRAPH_SEPARATOR
          || t == Character.SURROGATE || t == Character.PRIVATE_USE || t == Character.UNASSIGNED) {
        if (b == null) b = new StringBuilder(s);
        for (int k = 0; k < n; k++) b.setCharAt(i + k, '?');
      }
      i += n;
    }
    return b == null ? s : b.toString();
  }

  static String size(long b) {
    return b >= 1L << 30 ? String.format(Locale.ROOT, "%.1f GB", b / 1073741824.0) : String.format(Locale.ROOT, "%.0f MB", b / 1048576.0);
  }

  /** 每条依据最多写几个、整段最长多少字 */
  private static final int EVIDENCE = 8, MAX = 8000, COPY = 200_000;

  /** 复制到聊天里的短文字：没有文件名，没有个人信息，只有包里的名字和属性值 */
  private static void evidence(StringBuilder b, List<String> l) {
    int n = Math.min(EVIDENCE, l.size());
    for (int k = 0; k < n; k++) b.append("  · ").append(cut(l.get(k))).append('\n');
    if (n < l.size()) b.append("  · 等 ").append(l.size()).append(" 个\n");
  }

  /** 不能导入的原因，给开发者看的：这个包是什么、差在哪，后面是整张挂载表，不省略。只有路径和选项，没有个人信息 */
  public String refusal() {
    StringBuilder b = new StringBuilder("==厂商包不能导入==\n原因：").append(slot == null || slot.why == null ? "没有" : slot.why).append('\n');
    b.append("系统：").append(system).append('\n').append("机型：").append(model).append('\n');
    b.append("安卓：").append(android).append('\n').append("格式：").append(format).append('\n').append("检查结果：").append(result.label);
    for (Item i : items) if (i.state == State.FIX || i.state == State.CANNOT) b.append("，").append(i.id);
    b.append("\n分区：");
    for (Part p : parts) if (p.used) b.append(p.name).append(' ');
    b.append("\n— 挂载表\n").append(slot == null || slot.table.isEmpty() ? "没有读到\n" : slot.table);
    if (b.length() > COPY) {  // 剪贴板放不下几 MB 的。真的表几 KB
      b.setLength(COPY);
      b.append("\n…（太长，后面的省略了）\n");
    }
    return b.toString();
  }

  /** 有别处没读到，这一条就不敢下结论。很多条会一起变成这样，复制的文字里合成一段 */
  static final String BLIND = "没有全查到：有的地方没读到，要找的可能就在里面";

  public String toText() {
    StringBuilder b = new StringBuilder("==ROM 检查==\n");
    b.append("结论：").append(conclusion()).append('\n');
    b.append("结果：").append(result.label).append("。").append(headline).append('\n');
    b.append(NOT_PROMISE).append('\n');
    if (unread()) b.append(NOT_MISSING).append('\n');
    if (!system.isEmpty()) b.append("系统：").append(system).append('\n');
    if (!model.isEmpty()) b.append("机型：").append(model).append('\n');
    b.append("安卓：").append(android).append('\n');
    b.append("格式：").append(format).append("，要用的分区解开后 ").append(size(bytes)).append('\n');
    if (slot != null) b.append("导入：").append(slot.why == null ? "可以试" : "不能，" + slot.why).append('\n');
    for (Fate x : new Fate[] {Fate.NO, Fate.SELF, Fate.BOOT}) {
      List<Item> l = of(x);
      if (l.isEmpty()) continue;
      b.append(x.label).append(" ").append(l.size()).append(" 项：");
      for (int i = 0; i < l.size(); i++) b.append(i == 0 ? "" : "、").append(l.get(i).title);
      b.append('\n');
    }
    for (State s : new State[] {State.CANNOT, State.FIX, State.UNSURE, State.ADAPT, State.INFO}) {
      if (count(s) == 0) continue;
      b.append("— ").append(s.label).append(" ").append(count(s)).append(" 项\n");
      java.util.Map<List<String>, StringBuilder> blind = new java.util.LinkedHashMap<>();  // 依据一样的才合
      for (Item i : items) {
        if (i.state != s) continue;
        String head = "[" + i.id + "] " + i.title;
        if (i.unread && i.text.equals(BLIND)) {
          StringBuilder l = blind.get(i.evidence);
          if (l == null) blind.put(i.evidence, new StringBuilder(head));
          else l.append("、").append(head);
          continue;
        }
        b.append(head).append("：").append(i.text).append('\n');
        evidence(b, i.evidence);
      }
      for (java.util.Map.Entry<List<String>, StringBuilder> e : blind.entrySet())
        evidence(b.append(e.getValue()).append("：").append(BLIND).append('\n'), e.getKey());
    }
    if (count(State.HAVE) > 0) {
      b.append("— ").append(State.HAVE.label).append(" ").append(count(State.HAVE)).append(" 项：");
      boolean first = true;
      for (Item i : items) {
        if (i.state != State.HAVE) continue;
        b.append(first ? "" : "、").append(i.title);
        first = false;
      }
      b.append('\n');
    }
    if (b.length() > MAX) {
      b.setLength(MAX);
      b.append("…（太长，后面的省略了）\n");
    }
    return b.toString();
  }

  private static String cut(String s) {
    return s.length() <= 120 ? s : s.substring(0, 117) + "…";
  }
}
