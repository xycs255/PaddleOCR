package com.xycs.vmbench;

import java.util.Arrays;
import java.util.Locale;
import java.util.TreeSet;

/**
 * 屏幕刷新率：虚拟机该跑多少（docs/refresh-rate.md）。只算，不碰手机和虚拟机，时间从参数进来；做的事在 {@link GuestRefresh}。
 *
 * <p>「想要的」和「实际的」分开：自动时一直向手机要最高的，手机实际给多少（省电、系统里设成 60、发热），虚拟机就跟到多少。
 * 要的不随虚拟机变，就不会「虚拟机降了 → 手机跟着降 → 再也回不去」。
 */
final class RefreshRate {
  /** 虚拟机开机用的，也是最低的一档 */
  static final int BASE = 60, MAX = 240;
  /** 自动时最高到这一档：再高每一帧的时间更短、更费电，换来的差别小。手动选的不限 */
  static final int AUTO_MAX = 120;
  /** 模式表最多几种（渲染器收 16 种） */
  static final int TABLE_MAX = 12;
  /** 手机稳定在一个值这么久才跟；两次切换至少隔这么久 */
  static final long STABLE_MS = 1500, GAP_MS = 5000;
  /**
   * 有的手机手指一离开就自己降到 60，一碰又回来，虚拟机跟着降就会来回切，每次一碰都先卡 1.5 秒。
   * 降下去不到 FLAP_MS 又升回来的，下次要稳定 4 倍的时间才跟着降，最多 DOWN_MAX_MS；降下去待够了 DOWN_MAX_MS 就恢复原样。
   */
  static final long FLAP_MS = 20_000, DOWN_MAX_MS = 60_000;

  /**
   * {@link #patient}：手机降到 60 以上的某一档（120 → 90）要稳这么久才跟。省电和发热多半直接到 60，那时照旧很快就跟；
   * 降到 90 的见过一次，几秒就回到了 120，跟下去以后要隔 5 秒以上才升得回来，这段时间里滑动都是一步长一步短。
   */
  static final long DIP_MS = 10_000;

  // ---- 设置和手机的情况 ----

  /** 0 = 自动，其余是选的那一档 */
  private int setting;
  /** 设置刚改过：马上切，不等稳定，也不管上次切换隔了多久 */
  private boolean asked;
  private int[] table = {BASE};
  /** 手机在当前分辨率下支持的（取整、去重、从小到大，至少一个） */
  private int[] phone = {BASE};
  /** 手机屏幕现在的刷新率，原样 */
  private float granted;
  /** 最近一次像样的：低于 60 的不算（见 {@link #phone}） */
  private int real;
  private boolean visible;
  /** {@link #plain} */
  private boolean plain;
  /** {@link #cap} */
  private boolean cap = true;

  // ---- 虚拟机 ----

  private int guest = BASE;
  /** 目标从什么时候起没变过 */
  private long since;
  private int lastTarget;
  private long lastSwitch = Long.MIN_VALUE / 2, lastDown = Long.MIN_VALUE / 2;
  private long downNeed = STABLE_MS;
  /** {@link GuestRefresh#HOLD_PREF} */
  private boolean patient;
  /** 手机短时间降到 60 以上的某一档又回来、没跟着降的有几次 */
  private int dips;

  /** 59.94 → 60，119.88 → 120，120.00001 → 120；离谱的（0、负数、NaN）是 0 */
  static int round(float hz) {
    return hz > 0.5f && hz < 1000f ? Math.round(hz) : 0;
  }

  /**
   * 给虚拟机的模式表：手机支持的（60–240），取整去重；0 号是 60，后面从小到大。太多时留高的。
   * 60 以下的不放：用不上，虚拟机的系统在 60 以下有得选时还可能自己选低的。
   */
  static int[] table(float[] rates) {
    TreeSet<Integer> s = new TreeSet<>();
    if (rates != null)
      for (float f : rates) {
        int r = round(f);
        if (r > BASE && r <= MAX) s.add(r);
      }
    while (s.size() > TABLE_MAX - 1) s.pollFirst();
    int[] t = new int[s.size() + 1];
    t[0] = BASE;
    int i = 1;
    for (int r : s) t[i++] = r;
    return t;
  }

  /** 表里不超过 hz 的最大一档；没有就是 60 */
  static int pick(int[] table, int hz) {
    int best = BASE;
    for (int r : table) if (r <= hz && r > best) best = r;
    return best;
  }

  /** 自动时用表里的哪一档：不超过 {@link #AUTO_MAX} 的最高一档。60 上面直接就是 144 的手机没有 120，还是用 144，不能为了封顶掉到 60 */
  static int auto(int[] table) {
    return auto(table, true);
  }

  /** cap = false：不封顶，手机最高多少就多少。安全模式一直是这样 */
  static int auto(int[] table, boolean cap) {
    int best = pick(table, cap ? AUTO_MAX : MAX);
    if (best == BASE) for (int r : table) if (r > BASE && (best == BASE || r < best)) best = r;
    return best;
  }

  /** 设置里能选的：60 和手机支持的更高的（从小到大） */
  int[] choices() {
    return table(floats(phone));
  }

  private static float[] floats(int[] a) {
    float[] f = new float[a.length];
    for (int i = 0; i < a.length; i++) f[i] = a[i];
    return f;
  }

  private static int max(int[] a) {
    int m = 0;
    for (int x : a) m = Math.max(m, x);
    return m;
  }

  /**
   * 向手机要 hz 时该点名哪个显示模式：和现在一样大的里面最接近的（59.94 和 60 都有时，要 60 就是 60）。没有合适的返回 0（不点名）。
   * sizes 是一个模式一个数，尺寸一样数就一样；cur 是现在那个模式在表里的位置。
   */
  static int mode(int[] ids, long[] sizes, float[] rates, int cur, int hz) {
    int best = 0;
    float off = 1.01f;
    for (int i = 0; i < ids.length; i++) {
      float d = Math.abs(rates[i] - hz);
      if (sizes[i] != sizes[cur] || round(rates[i]) != hz || d >= off) continue;
      best = ids[i];
      off = d;
    }
    return best;
  }

  // ---- 发生了什么 ----

  void setting(int hz) {
    int s = hz <= 0 ? 0 : hz;
    if (s != setting) asked = true;
    setting = s;
  }

  /** 新的一次开机：回到 60，表是这次开机给的 */
  void boot(int[] t, int hz) {
    table = t.length == 0 ? new int[] {BASE} : t.clone();
    guest = hz;
    asked = false;
    lastTarget = 0;
    lastSwitch = lastDown = Long.MIN_VALUE / 2;
    downNeed = STABLE_MS;
    patient = plain = false;
    dips = 0;
  }

  /** 自动就是 60：安卓 13，开机时定、开着不能换，高刷新率还没在手机上试过，用户自己选了才用。在 {@link #boot} 之后说 */
  void plain(boolean on) {
    plain = on;
  }

  /** 自动封不封顶（{@link #auto(int[], boolean)}）。换一次开机不会自己变，每次都要说 */
  void cap(boolean on) {
    cap = on;
  }

  void patient(boolean on) {
    patient = on;
  }

  int dips() {
    return dips;
  }

  /**
   * 手机那边：支持哪些、现在是多少、虚拟机的画面在不在前台。低于 60 的现值当没看见：屏幕能变频的手机画面不动时会报 1 / 10 / 24 / 30，
   * 那时虚拟机的画面也没在动，跟着切只会让下一次划动先卡一下。手机最高都不到 60（接了 30 Hz 的显示器）时虚拟机用 60。
   */
  void phone(float[] rates, float now, boolean front, long t) {
    TreeSet<Integer> s = new TreeSet<>();
    if (rates != null)
      for (float f : rates) if (round(f) > 0 && round(f) <= MAX) s.add(round(f));
    if (s.isEmpty()) s.add(Math.max(BASE, Math.min(MAX, round(now))));
    int[] p = new int[s.size()];
    int i = 0;
    for (int r : s) p[i++] = r;
    phone = p;
    granted = now;
    if (round(now) >= BASE) real = round(now);
    if (front && !visible) {  // 刚回到前台：切出去之前的值不算数，稳定时间重新算
      if (round(now) < BASE) real = 0;
      lastTarget = 0;
    }
    visible = front;
    note(t);
  }

  private void note(long t) {
    int g = target();
    if (g != lastTarget) {
      if (patient && visible && g == guest && lastTarget > BASE && lastTarget < guest) dips++;
      lastTarget = g;
      since = t;
    }
  }

  /** 向手机要多少（取整）：自动见 {@link #auto}，手动要选的那一档（手机这个分辨率没有就用不超过它的） */
  int want() {
    return setting != 0 ? pick(choices(), setting) : plain ? BASE : auto(choices(), cap);
  }

  /** 虚拟机该跑多少 */
  int target() {
    if (setting != 0) return pick(table, want());
    if (max(phone) < BASE) return BASE;
    return real == 0 ? guest : plain ? BASE : pick(table, Math.min(real, auto(table, cap)));
  }

  /** 现在该切吗：0 = 现在就切到 {@link #target}；大于 0 = 过这么多毫秒再看；-1 = 不用切 */
  long next(long t) {
    note(t);
    int g = target();
    if (g == guest) {
      if (visible) asked = false;
      if (guest < want() && t - lastDown > DOWN_MAX_MS) downNeed = STABLE_MS;
      return -1;
    }
    if (!visible) return -1;
    if (asked && setting != 0) return 0;
    long wait = since + (g >= guest ? STABLE_MS : patient && g > BASE ? Math.max(downNeed, DIP_MS) : downNeed) - t;
    if (!asked) wait = Math.max(wait, lastSwitch + GAP_MS - t);
    return Math.max(wait, 0);
  }

  /** 切完了，虚拟机现在是 hz（没切成也调：hz 是它实际的） */
  void switched(int hz, long t) {
    if (hz < guest) lastDown = t;
    else if (hz > guest) downNeed = t - lastDown < FLAP_MS ? Math.min(DOWN_MAX_MS, downNeed * 4) : t - lastDown > DOWN_MAX_MS ? STABLE_MS : downNeed;
    guest = hz;
    lastSwitch = t;
    asked = false;
  }

  int setting() {
    return setting;
  }

  int guest() {
    return guest;
  }

  float granted() {
    return granted;
  }

  boolean visible() {
    return visible;
  }

  // ---- 给人看的 ----

  /** 虚拟机能不能边开边换；GUEST = 安卓 10 到 12L，合成服务是老的，固定 60 */
  static final int LIVE = 0, REBOOT = 1, FIXED = 2, OLD = 3, GUEST = 4;
  /** 安卓 13：合成服务也老，但开机时认 androidboot.qemu.vsync（镜像里看到的），走 {@link #REBOOT}；自动是 60 */
  static final int BY_START = 33;

  /** 界面和摘要用的一份快照 */
  static final class View {
    /** 设置（0 = 自动）、向手机要的、手机实际给的（0 = 不知道）、虚拟机现在的（0 = 没开着） */
    int setting, want, guest;
    float granted;
    /** 开完机了吗；画面在前台吗 */
    boolean booted, visible;
    /** {@link #LIVE} 等 */
    int how = LIVE;
    /** {@link RefreshRate#plain} */
    boolean plain;
    /** {@link #GUEST} 里的安卓 13：用快速模式开才能选，安全模式和 v169 一样固定 60 */
    boolean needFast;
    /** vinit 说的：hwc3 补丁打上没有；null = 没说 */
    Boolean patched;
    /** 切不动的原因；null = 没问题 */
    String problem;
    int[] table = {BASE};
    int[] choices = {BASE};
    int switches;
    /** 厂商系统；要不要锁定（{@link GuestRefresh#PIN_PREF}） */
    boolean maker, pin;
    /** 厂商系统：最近一次看到的，屏幕实际多少、按多少帧画（0 = 没看过）；看见它自己换过几次 */
    int seen, paint, drifts;
    /** 不按应用降刷新率（{@link GuestRefresh#HOLD_PREF}）：在不在做、最近一次怎么样 */
    boolean hold;
    String held = "";
    /** 画面在前台时看见虚拟机和手机不是同一档几次、最近一次怎么处理的；手机短时间降了又回来几次 */
    int apart, dips;
    String apartSaid;

    /** 手机还能更高，是自动没用 */
    boolean capped() {
      return setting == 0 && !plain && (how == LIVE || how == REBOOT) && want >= BASE && want < max(choices);
    }

    /** 看到的和以为的不一样 */
    boolean off() {
      return seen > 0 && guest > 0 && (Math.abs(seen - guest) > 1 || Math.abs(paint - guest) > 1);
    }
  }

  static String name(int setting) {
    return setting == 0 ? "自动（跟随手机）" : setting + " Hz";
  }

  /** 设置下面的一两句话 */
  static String text(View v) {
    return say(v) + (v.capped() ? "。自动最高 " + v.want + " Hz，要更高就自己选" : "");
  }

  private static final String FAST = "用快速模式开才能选";

  private static String say(View v) {
    if (v.guest == 0) {
      if (v.how == OLD) return "这个安装包里的图形渲染器太旧，只有 60 Hz";
      if (v.how == GUEST) return (v.needFast ? "安卓 13 用安全模式开时" : "这个系统") + "只有 60 Hz，这里选的不起作用（" + (v.needFast ? FAST : "安卓 13 以上才能换") + "）";
      if (v.how == FIXED) return "附加内核参数里写死了刷新率，这里选的不起作用";
      if (v.choices.length < 2) return "手机现在只有 60 Hz";
      if (v.plain) return "这个系统开机时定刷新率，开着不能换。" + (v.setting == 0 ? "自动是 60 Hz，要更高就自己选" : "刷新率越高越费电");
      return "开机先用 60 Hz，到桌面、看着画面时再切。刷新率越高越费电";
    }
    String now = "虚拟机现在 " + v.guest + " Hz" + (!v.off() ? "" : Math.abs(v.seen - v.guest) > 1 ? "（系统自己换到了 " + v.seen + " Hz、按 " + v.paint + " 帧画）" : "（系统只按 " + v.paint + " 帧画）");
    if (v.how == FIXED) return now + "，是附加内核参数里写死的，这里选的不起作用";
    if (v.how == OLD) return now + "；这个安装包里的图形渲染器太旧，换不了";
    if (v.how == GUEST) return now + "；这个系统换不了（" + (v.needFast ? FAST : "安卓 13 以上才能换") + "）";
    if (v.how == REBOOT) return now + (v.want != v.guest ? "；这个系统不能边开边换，重启虚拟机后生效" : "；这个系统要重启虚拟机才能换");
    if (!v.booted) return "开机先用 60 Hz，到桌面后再切";
    if (v.problem != null) return now + "；没换成：" + v.problem;
    int g = round(v.granted);
    String s = v.visible && g > 0 ? "想要 " + v.want + " Hz，手机现在给 " + g + " Hz，" + now : now;
    if (!v.visible) return s + (v.want != v.guest ? "；回到画面时再切到最多 " + v.want + " Hz" : "");
    if (v.setting != 0 && g >= BASE && g < v.guest) return s + "。手机没给够，多出来的帧看不到";
    if (v.setting == 0 && g >= BASE && g < v.want) return s + "。手机限制了刷新率（省电、发热或系统设置）";
    return s;
  }

  /** 诊断摘要里的一行（带标题） */
  static String digest(View v) {
    StringBuilder b = new StringBuilder("==屏幕刷新率==\n设置 ").append(v.setting == 0 ? "自动" : v.setting + "").append("，想要 ").append(v.want)
        .append("，手机给 ").append(v.granted > 0 ? String.format(Locale.ROOT, "%.2f", v.granted) : "?").append(v.visible ? "" : "（画面不在前台）")
        .append("，虚拟机 ").append(v.guest == 0 ? "没开着" : v.guest + "").append("；模式表 ").append(join(v.table)).append("，")
        .append(v.how == LIVE ? v.table.length < 2 ? "手机只有一种，没打 hwc3 补丁" : v.patched == null ? "没看到 hwc3 补丁的结果" : "hwc3 补丁已打上" : v.plain ? "安卓 13，重启才能换，自动是 60" : v.how == REBOOT ? "hwc3 没打补丁（重启才能换）" : v.how == FIXED ? "附加内核参数写死" : v.how == GUEST ? v.needFast ? "安卓 13 用安全模式开，固定 60" : "系统太老，固定 60" : "渲染器太旧")
        .append("，切过 ").append(v.switches).append(" 次");
    if (v.maker) {
      b.append("；厂商系统锁定").append(v.pin ? "开" : "关");
      if (v.seen == 0) b.append("，还没看过系统实际的");
      else b.append("，系统实际 屏幕 ").append(v.seen).append(" 画 ").append(v.paint).append(v.off() ? "（和上面的不一样）" : "");
      if (v.drifts > 0) b.append("，自己换过 ").append(v.drifts).append(" 次");
    }
    if (v.problem != null) b.append("；没换成：").append(v.problem);
    b.append('\n');
    if (v.maker && v.how == LIVE && v.booted && (!v.pin || v.apart > 0)) {
      b.append("虚拟机和手机：").append(v.apart == 0 ? "没看到对不上" : "看到 " + v.apart + " 次对不上，最近一次" + v.apartSaid);
      if (v.dips > 0) b.append("；手机短时间降了又回来 ").append(v.dips).append(" 次，没跟");
      if (v.hold) b.append("；不按应用降刷新率：").append("ours".equals(v.held) ? "厂商的设置定在同一档了" : "theirs".equals(v.held) ? "虚拟机里自己选过，没动" : "low".equals(v.held) ? "虚拟机开着省电，没动" : "还没做");
      else if (!v.pin) b.append("；不按应用降刷新率：关");
      b.append('\n');
    }
    return b.toString();
  }

  static String join(int[] a) {
    return Arrays.toString(a).replace("[", "").replace("]", "").replace(", ", "/");
  }
}
