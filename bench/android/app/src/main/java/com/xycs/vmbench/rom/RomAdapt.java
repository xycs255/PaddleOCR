package com.xycs.vmbench.rom;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 一台厂商虚拟机自己学到的改动：vms/编号/adapt.json。改动有三种（{@link Act}）：不启动一个组件、改一个属性，这两种只写在每次开机现拼的挂载清单里，
 * 系统镜像和 /data 不动，去掉一行就回到原样；第三种是给当前用户停用一整个包，只有 {@link RomGuard} 会用，记在 /data 里（见 {@link Act#APP}）。每一条处在哪个状态见 {@link State}；试的规矩在 {@link RomTrial}。
 *
 * <p>「正在试的」先落盘再开机：App 中途没了，平常开机只用「能用的」那些（{@link #on}）。用户关掉的（{@link State#OFF}）自动试不再打开。
 * 认的是哪个 ROM 看 {@link #rom}（各分区的校验合起来），不对就当没有这份。
 *
 * <p>用了 org.json，所以电脑上的 romcheck.sh 不编它和 {@link RomTrial}。
 */
public final class RomAdapt {
  public static final String FILE = "adapt.json";
  private static final int MAX_ITEMS = 64, TEXT = 300;
  /** 以前停过、这一版 App 知道不该停的整个包 */
  static final String NOT_NOW = "现在的 App 不停它了：系统可能离不开它";

  public enum State {
    /** 能用的：每次开机都带 */
    ON,
    /** 正在试：只在自己试的那次开机带 */
    TRYING,
    /** 试过，撤掉了 */
    NO,
    /** 用户关掉的 */
    OFF,
    /** 只是建议，还没用 */
    HINT
  }

  /** 最近一轮自己试怎么样了 */
  public enum Run { NONE, RUNNING, GOOD, USABLE, FAILED, PAUSED }

  /**
   * 一个改动。{@link #STOP} 的 name 是「包名 类名」，{@link #PROP} 的是属性名，{@link #APP} 的是包名。
   *
   * <p>{@link #APP}：给 0 号用户停用一整个包，用的是 pm uninstall -k --user 0：系统分区不动，它的数据留着，pm install-existing 就放回来。
   * 不用 pm disable-user：看过安卓 14、16 的代码，常驻（persistent）的程序不看停没停用，崩了照样重拉，下次开机也照样起；
   * 对这个用户没装的包，系统服务拉不起来，循环当场就断。清单里的 component-override 也只管组件，治不了一起来就崩在 Application 里的。
   * 所以它和前两种不一样，记在 /data 里：清单不管停，只管放回（{@link #backs}）。
   * -k 留得住数据目录，留不留密钥看安卓版本，所以只在 {@link RomGuard#APP_SDK} 上停。
   */
  public static final class Act {
    public static final String STOP = "stop", PROP = "prop", APP = "app";
    public final String kind, name, value;

    private Act(String kind, String name, String value) {
      this.kind = kind;
      this.name = name;
      this.value = value;
    }

    public static Act stop(String pkg, String cls) {
      return new Act(STOP, pkg + " " + cls, "");
    }

    public static Act prop(String name, String value) {
      return new Act(PROP, name, value);
    }

    public static Act app(String pkg) {
      return new Act(APP, pkg, "");
    }

    public boolean whole() {
      return kind.equals(APP);
    }

    public String id() {
      return kind + " " + name;
    }

    public String pkg() {
      return whole() ? name : kind.equals(STOP) ? name.substring(0, name.indexOf(' ')) : "";
    }

    public String cls() {
      return kind.equals(STOP) ? name.substring(name.indexOf(' ') + 1) : "";
    }

    /** 给人看的：做了什么 */
    public String title() {
      if (kind.equals(PROP)) return value.isEmpty() ? "清空属性 " + name : "属性 " + name + " 改成 " + value;
      if (whole()) return "停用「" + brief() + "」整个程序（" + name + "）";
      return "不启动「" + brief() + "」（" + pkg() + "）";
    }

    String brief() {
      return kind.equals(PROP) ? name : name.substring(Math.max(name.lastIndexOf('.'), name.indexOf(' ')) + 1);
    }
  }

  public static final class Item {
    public final Act act;
    public State state;
    /** 用户自己打开的 */
    public boolean byUser;
    /** 为什么改：症状和日志里那句（抹过网址、文件名的） */
    public String why = "";
    /** 撤掉、或者要重新看的原因 */
    public String note = "";
    /** 带着它、症状没再出现的开机次数，数到 2 */
    public int proof;
    /** 到桌面以后看着、反复崩、自动停的（{@link RomGuard}） */
    public boolean auto;
    /** 自动停的，还没有带着它从头开到过桌面 */
    boolean fresh;

    Item(Act act, State state) {
      this.act = act;
      this.state = state;
    }

    /** 有没有效，给人看的 */
    public String effect() {
      switch (state) {
        case TRYING: return "正在试";
        case NO: return "撤掉了：" + note;
        case OFF: return "你关掉了" + (note.isEmpty() ? "" : "。" + note);
        case HINT: return note.isEmpty() ? "建议，还没有用" : note;
        default:
          if (!note.isEmpty()) return note;
          return proof >= 2 ? "有效，连着两次开机都没再出现" : proof == 1 ? "暂时有效，只看到一次" : fresh ? "自动停的，还没有停着它从头开过机" : byUser ? "你打开的，还没看到结果" : "还没看到结果";
      }
    }
  }

  /** 哪个 ROM */
  public final String rom;
  /** 上次验过这些改动的 App 版本 */
  int app;
  /** 现在的 App 版本 */
  private final int now;
  /** App 更新过，还没有带着它们开到过桌面 */
  boolean recheck;
  /** 问过用户要不要自己试了 */
  public boolean asked;
  /** 这台的 /data 是自己试的时候新建的，用户还没用过它 */
  public boolean mine;
  /** 连着几次试到一半虚拟机或 App 被手机关掉 */
  int broke;
  public Run run = Run.NONE;
  /** 最近一轮：算数的次数、一共开了几次、用了多久、结果 */
  public int tries, starts;
  public long usedMs;
  public String result = "";
  private final Map<String, Item> items = new LinkedHashMap<>();
  /** 上一次开机里崩过的组件（症状的编号），和这次的对得上就算连着两次 */
  final Set<String> seen = new LinkedHashSet<>();
  /** 最近一轮每次开机的结果，一次一句；不算数的前面写着「不算」 */
  final List<String> boots = new ArrayList<>();
  /** 最近一轮的结果用户看过了 */
  public boolean told;
  /** 用户关掉的、开机前就定好的改动（{@link RomFix#id}，只有 {@link RomFix#canTurnOff} 的） */
  private final Set<String> skip = new LinkedHashSet<>();

  /**
   * 开着的时候用 pm 停过、放回过的组件（「包名 类名」）：那记在 /data 里。清单接手以后，下次到桌面要清回默认，
   * 不然用户以后关掉这一条，它还是停着的。整个包的（{@link Act#APP}）这里只有包名：下次到桌面要照它的状态再停或者再放一遍
   */
  private final Set<String> live = new LinkedHashSet<>();
  /** 这次开机到了桌面以后才停、才放好的整个包：这次的日志里，前面那些崩溃是停它以前的，不能拿来说它有没有用。不存 */
  private final Set<String> late = new HashSet<>();

  RomAdapt(String rom, int app) {
    this.rom = rom;
    this.app = now = app;
  }

  /** ROM 的指纹：各分区的名字、大小、校验合起来再算一次。slot = {@link RomSlot#text} */
  public static String key(String slot) {
    try {
      MessageDigest d = MessageDigest.getInstance("SHA-256");
      for (String l : slot.split("\n")) if (l.startsWith("part ")) d.update((l + "\n").getBytes(StandardCharsets.UTF_8));
      StringBuilder b = new StringBuilder();
      for (byte x : d.digest()) b.append(String.format(Locale.ROOT, "%02x", x));
      return b.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  // ---- 读写 ----

  /** 读回来。没有、读不懂、是别的 ROM 的：从空的开始 */
  public static RomAdapt of(String text, String rom, int app) {
    RomAdapt a = new RomAdapt(rom, app);
    if (text == null) return a;
    try {
      JSONObject j = new JSONObject(text);
      if (j.optInt("format") != 1 || !rom.equals(j.optString("rom"))) return a;
      a.recheck = j.optBoolean("recheck") || j.optInt("app") != app;
      a.app = j.optInt("app");
      a.asked = j.optBoolean("asked");
      a.mine = j.optBoolean("mine");
      a.broke = j.optInt("broke");
      a.run = Run.valueOf(j.optString("run", "NONE"));
      a.tries = j.optInt("tries");
      a.starts = j.optInt("starts");
      a.usedMs = j.optLong("usedMs");
      a.result = j.optString("result");
      a.told = j.optBoolean("told");
      JSONArray s = j.optJSONArray("seen"), l = j.optJSONArray("acts"), b = j.optJSONArray("boots"), k = j.optJSONArray("skip"), v = j.optJSONArray("live");
      for (int i = 0; b != null && i < b.length() && i < RomTrial.STARTS; i++) a.boots.add(cut(b.getString(i)));
      for (int i = 0; k != null && i < k.length() && i < MAX_ITEMS; i++) if (k.getString(i).startsWith("prop:")) a.skip.add(k.getString(i));
      for (int i = 0; v != null && i < v.length() && i < MAX_ITEMS; i++) if (v.getString(i).indexOf(' ') < 0 ? RomTrial.pkg(v.getString(i)) : RomTrial.allowed(new Act(Act.STOP, v.getString(i), ""))) a.live.add(v.getString(i));
      for (int i = 0; s != null && i < s.length() && i < MAX_ITEMS; i++) a.seen.add(s.getString(i));
      for (int i = 0; l != null && i < l.length() && i < MAX_ITEMS; i++) {
        JSONObject o = l.getJSONObject(i);
        Act act = new Act(o.getString("kind"), o.getString("name"), o.optString("value"));
        // 名单后来收紧了，或者文件坏了：不照做。组件不写进清单就恢复原样了；整个包的停在 /data 里，丢了记录就再也放不回来
        boolean no = !RomTrial.allowed(act);
        if (no && !(act.whole() && RomTrial.pkg(act.name))) continue;
        Item it = new Item(act, State.valueOf(o.getString("state")));
        it.byUser = o.optBoolean("byUser");
        it.why = cut(o.optString("why"));
        it.note = cut(o.optString("note"));
        it.proof = o.optInt("proof");
        it.auto = o.optBoolean("auto");
        it.fresh = o.optBoolean("fresh");
        if (no) {
          if (it.state == State.ON || it.state == State.TRYING) a.live.add(act.name);
          it.state = State.NO;
          it.note = NOT_NOW;
          it.fresh = false;
        }
        a.items.put(act.id(), it);
      }
      return a;
    } catch (JSONException | RuntimeException e) {
      return new RomAdapt(rom, app);
    }
  }

  public synchronized String text() {
    try {
      JSONArray l = new JSONArray();
      for (Item i : items.values())
        l.put(new JSONObject().put("kind", i.act.kind).put("name", i.act.name).put("value", i.act.value).put("state", i.state.name())
            .put("byUser", i.byUser).put("why", i.why).put("note", i.note).put("proof", i.proof).put("auto", i.auto).put("fresh", i.fresh));
      return new JSONObject().put("format", 1).put("rom", rom).put("app", app).put("recheck", recheck).put("asked", asked).put("mine", mine).put("broke", broke)
          .put("run", run.name()).put("tries", tries).put("starts", starts).put("usedMs", usedMs).put("result", result)
          .put("told", told).put("boots", new JSONArray(boots)).put("skip", new JSONArray(skip)).put("live", new JSONArray(live)).put("seen", new JSONArray(seen)).put("acts", l).toString(1);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  // ---- 哪些要带 ----

  private synchronized List<Item> in(State... ss) {
    List<Item> l = new ArrayList<>();
    for (Item i : items.values()) for (State s : ss) if (i.state == s) l.add(i);
    return l;
  }

  public List<Item> on() {
    return in(State.ON);
  }

  List<Item> trying() {
    return in(State.TRYING);
  }

  /** 自己试的那次开机带的：能用的，加上正在试的 */
  List<Item> both() {
    return in(State.ON, State.TRYING);
  }

  /** 给界面列的，先后不变 */
  public synchronized List<Item> all() {
    return new ArrayList<>(items.values());
  }

  /** 要停的组件（「包名 类名」）或者要改的属性（「名字=值」），交给 {@link RomSlot#plan}。typed = 用户在附加内核参数里自己写了的属性，那些不归我们管 */
  public static List<String> names(List<Item> l, String kind, Collection<String> typed) {
    List<String> r = new ArrayList<>();
    for (Item i : l) {
      if (!i.act.kind.equals(kind)) continue;
      if (!kind.equals(Act.PROP)) r.add(i.act.name);
      else if (!typed.contains(i.act.name)) r.add(i.act.name + "=" + i.act.value);
    }
    return r;
  }

  // ---- 状态怎么变 ----

  /** 自动试能不能动它：没提过的、只是建议的可以；用户关掉的、否决过的、已经带着的不行 */
  synchronized boolean free(Act a) {
    Item i = items.get(a.id());
    return i == null ? items.size() < MAX_ITEMS : i.state == State.HINT;
  }

  synchronized Item find(Act a) {
    return items.get(a.id());
  }

  synchronized Item put(Act a, State s, String why) {
    Item i = items.get(a.id());
    if (i == null) items.put(a.id(), i = new Item(a, s));
    i.state = s;
    i.why = cut(why);
    i.note = "";
    i.proof = 0;
    return i;
  }

  synchronized void state(Item i, State s, String note) {
    if (i.state == State.OFF) return;  // 试的中间用户关掉了：听他的
    i.state = s;
    i.note = cut(note);
    if (i.act.whole() && s != State.ON) live.add(i.act.name);  // 不管为什么不带着它了，都要放回去
  }

  /** 正在试的都放下：没试出结果，不算否决 */
  synchronized void drop(String note) {
    for (Item i : trying()) state(i, State.HINT, note);
  }

  /** 能不能再打开：整个包的，名单后来不许停了就不行 */
  public synchronized boolean may(String id) {
    Item i = items.get(id);
    return i == null || !i.act.whole() || RomTrial.allowed(i.act);
  }

  /** 用户拨开关。返回 false = 没有这一条，或者不许再打开（{@link #may}） */
  public synchronized boolean set(String id, boolean on) {
    Item i = items.get(id);
    if (i == null || on && !may(id)) return false;
    if (on == (i.state == State.ON)) return true;
    i.state = on ? State.ON : State.OFF;
    i.byUser = on;
    i.note = "";
    i.proof = 0;
    i.fresh = false;
    if (i.act.whole()) live.add(i.act.name);  // 清单管不了它：下次到桌面照新的状态做
    return true;
  }

  // ---- 到桌面以后看着、自动停的（RomGuard） ----

  /** 现在就停，以后每次开机也不启动。先存盘，再到虚拟机里停 */
  public synchronized Item guard(Act a, String why) {
    Item i = put(a, State.ON, why);
    i.auto = i.fresh = true;
    live.add(a.name);
    return i;
  }

  /** 停了反而更糟，放回去；以后不再自动停它 */
  public synchronized void back(Item i, String note) {
    i.fresh = false;
    live.add(i.act.name);
    state(i, State.NO, note);
  }

  /** 没停成：不带着它，也不再试 */
  public synchronized void refused(Item i, String note) {
    i.fresh = false;
    state(i, State.NO, note);
    live.remove(i.act.name);
  }

  /** 要给用户放回去的整个包：写进清单，系统服务一起来就放（上次可能就是因为停了它才没进桌面，等不到桌面再放）。{@link RomSlot#plan} */
  public synchronized List<String> backs() {
    List<String> l = new ArrayList<>();
    for (String n : live) if (n.indexOf(' ') < 0 && !stopped(n)) l.add(n);
    return l;
  }

  /** 整个包现在是不是该停着 */
  public synchronized boolean stopped(String pkg) {
    Item i = items.get(Act.app(pkg).id());
    return i != null && i.state == State.ON;
  }

  /** 整个包的那一条，没有是 null */
  public synchronized Item app(String pkg) {
    return items.get(Act.app(pkg).id());
  }

  /** 这个包碰过没有：停过它的组件、整个停过、放回过。只是建议的不算 */
  synchronized boolean touched(String pkg) {
    for (Item i : items.values()) if (i.act.pkg().equals(pkg) && i.state != State.HINT) return true;
    return false;
  }

  /** 刚自动停的，还没有带着它从头开到过桌面 */
  public synchronized List<Item> fresh() {
    List<Item> l = on();
    l.removeIf(i -> !i.fresh);
    return l;
  }

  /** 这一条是自动停的：用户放回去时，开着的虚拟机里也马上放。返回组件的「包名 类名」或者整个包的包名，不是就是 null */
  public synchronized String unstop(String id) {
    Item i = items.get(id);
    if (i == null || !i.auto || i.state != State.OFF) return null;
    live.add(i.act.name);
    return i.act.name;
  }

  public synchronized List<String> live() {
    return new ArrayList<>(live);
  }

  /** /data 里清回默认了 */
  public synchronized void cleaned(String name) {
    if (live.remove(name) && name.indexOf(' ') < 0) late.add(name);
  }

  /** 这就要开机了 */
  public synchronized void booting() {
    late.clear();
  }

  /** 要等到桌面才停得了、放得了的整个包 */
  public synchronized boolean waits(Act a) {
    return a.whole() && live.contains(a.name);
  }

  /** 这次开机从头就是这个样子的，日志里还有没有症状才说明得了问题。清单里的一直是；整个包的要看它停在什么时候 */
  synchronized boolean fromStart(Act a) {
    return !a.whole() || !live.contains(a.name) && !late.contains(a.name);
  }

  /** 这次开机里才停成的整个包 */
  synchronized boolean justStopped(String pkg) {
    return late.contains(pkg) && stopped(pkg);
  }

  /** 用户拨开机前就定好的那种改动的开关。id = {@link RomFix#id}，能不能关由调用的先看 */
  public synchronized void fix(String id, boolean on) {
    if (on) skip.remove(id);
    else if (skip.size() < MAX_ITEMS) skip.add(id);
  }

  /** 用户关掉的那些，交给 {@link RomSlot#plan} */
  public synchronized Set<String> skipped() {
    return new java.util.HashSet<>(skip);
  }

  /** 用户点了再试一次：否决过的重新算，用户关掉的不动。整个包的不归自己试管，留着记录：以前的快照里它可能还停着 */
  synchronized void again() {
    for (Item i : in(State.NO)) if (!i.act.whole()) items.remove(i.act.id());
  }

  /** 读到的文件说正在试，可是没有在试：App 上次中途没了。返回 true = 改过，要存 */
  public synchronized boolean interrupted() {
    if (run != Run.RUNNING && trying().isEmpty()) return false;
    broke++;
    run = Run.PAUSED;
    result = "上次试到一半 App 没了，不算这个系统的错" + (broke >= RomTrial.BROKEN ? "。连着 " + broke + " 次了，先关掉别的 App 腾出内存" : "");
    drop("还没试出结果");
    return true;
  }

  /** 平常开机（不是自己试）：从这时起 /data 是用户的了。返回 true = 改过，要存 */
  public synchronized boolean plain() {
    if (!mine && trying().isEmpty()) return false;
    mine = false;
    drop("还没试出结果");
    return true;
  }

  /**
   * 平常开机开完了。reached = 到了桌面；bad = 没到桌面，而且别的（用户停的、手机杀的、SELinux 严格、新加速）都怪不上。
   * 自动停了谁、头一次带着它从头开就没开成的，先怪它，放回去。App 更新以后头一次就没开成的，自动加的先不带，放回建议里。
   * 返回要告诉用户的话，没有是 null；要不要问这一句看 {@link #stale}
   */
  public synchronized String booted(boolean reached, boolean bad) {
    if (!stale() || !reached && !bad) return null;
    int n = 0;
    for (Item i : fresh()) {
      if (reached) {
        i.fresh = false;
        continue;
      }
      back(i, "停了它以后没开到桌面，自动放回去了");
      n++;
    }
    if (n > 0) return "停了 " + n + " 个反复崩的以后没开到桌面，已经放回去，下次按原样开";
    if (!recheck) return null;
    checked();
    if (reached) return null;
    for (Item i : on()) {
      if (i.byUser) continue;
      state(i, State.HINT, "App 更新以后带着它没开到桌面，先不用了");
      n++;
    }
    return n == 0 ? null : "App 更新以后没开到桌面，以前自动改的 " + n + " 处先不用了，下次按原样开";
  }

  /** 用现在这版 App 看过了 */
  void checked() {
    recheck = false;
    app = now;
  }

  /** 要不要重新看一眼 */
  public synchronized boolean stale() {
    return recheck || !fresh().isEmpty();
  }

  // ---- 复制、换数据 ----

  /** /data 换过了（恢复快照、恢复出厂）：改动不在 /data 里（整个包的在，记进 live 里，下次到桌面再做一遍），照旧；上次的症状和正在试的不算了 */
  synchronized void dataChanged() {
    mine = false;
    broke = 0;
    seen.clear();
    for (Item i : items.values()) if (i.auto || i.act.whole()) live.add(i.act.name);  // 换回来的 /data 里可能还停着
    drop("还没试出结果");
    if (run == Run.RUNNING) run = Run.PAUSED;
  }

  /** 改一份存着的，不管是哪个 ROM 的。读不懂返回 null（删掉就行） */
  public static String dataChanged(String text) {
    try {
      RomAdapt a = of(text, new JSONObject(text).getString("rom"), new JSONObject(text).optInt("app"));
      a.dataChanged();
      return a.text();
    } catch (JSONException e) {
      return null;
    }
  }

  /** 放进备份的那一份最多这么多字节，备份的头装不下更多 */
  static final int BACKUP_MAX = 30_000;

  /**
   * 放进备份的：能用的、用户关掉的，加上开机前那些里用户关掉的。试的经过和建议不带。没有要带的、读不懂是 null。
   * 整个包的不管现在怎样都带上名字：备份里的 /data 可能是以前的快照，那时它还停着，要靠这个放回来。
   * 读回来照样经 {@link #of}：不是同一个 ROM 的、名单不许的都不要
   */
  public static String backup(String text) {
    try {
      JSONObject j = new JSONObject(text);
      RomAdapt a = of(text, j.getString("rom"), j.optInt("app"));
      RomAdapt n = new RomAdapt(a.rom, a.now);
      n.asked = true;
      n.recheck = a.recheck;
      n.skip.addAll(a.skip);
      n.live.addAll(a.live);
      for (Item i : a.items.values()) {
        if (i.act.whole()) n.live.add(i.act.name);
        if (i.state == State.ON || i.state == State.OFF || i.act.whole() && i.state == State.NO) n.items.put(i.act.id(), i);
      }
      if (n.items.isEmpty() && n.skip.isEmpty() && n.live.isEmpty()) return null;
      if (size(n) > BACKUP_MAX) for (Item i : n.items.values()) i.why = i.note = "";
      return size(n) > BACKUP_MAX ? null : n.text();
    } catch (JSONException e) {
      return null;
    }
  }

  /** 从备份里读回来的，rom = 这台手机上那个系统的指纹。对不上、没有能用的是 null */
  public static String restore(String text, String rom) {
    try {
      RomAdapt a = of(text, rom, new JSONObject(text).optInt("app"));
      a.dataChanged();
      return a.items.isEmpty() && a.skip.isEmpty() && a.live.isEmpty() ? null : a.text();
    } catch (JSONException e) {
      return null;
    }
  }

  private static int size(RomAdapt a) {
    return a.text().getBytes(StandardCharsets.UTF_8).length;
  }

  // ---- 给人看 ----

  private static String cut(String s) {
    return s.length() <= TEXT ? s : s.substring(0, TEXT);
  }

  synchronized void boot(String how) {
    if (boots.size() < RomTrial.STARTS) boots.add(cut(how));
  }

  /**
   * 能复制的短报告，不到一屏：结果、每次停在哪、改过什么。system = 包的名字。没试过是空串。
   * 只有系统的原话和包名，存进来时就抹过网址、邮箱、文件名。不自动发给谁
   */
  public synchronized String report(String system) {
    if (run == Run.NONE) return "";
    StringBuilder b = new StringBuilder("自己试（App ").append(now).append("）：").append(system).append('\n');
    b.append("算数 ").append(tries).append(" 次，一共开机 ").append(starts).append(" 次，用了 ").append((usedMs + 30_000) / 60_000).append(" 分钟\n");
    for (int i = 0; i < boots.size(); i++) b.append("第 ").append(i + 1).append(" 次开机：").append(boots.get(i)).append('\n');
    if (items.isEmpty()) b.append("没有试出要另外改的\n");
    int n = 0;
    for (Item i : items.values()) {
      if (++n > 9) break;
      b.append(i.act.title()).append("：").append(i.effect()).append('\n');
    }
    if (items.size() > 9) b.append("…一共 ").append(items.size()).append(" 处\n");
    return b.append("结果：").append(run == Run.RUNNING ? "还在试" : result).toString();
  }

  /** 诊断摘要里的一行：试了几次、改了什么、有没有效。什么都没有是空串 */
  public synchronized String line() {
    if (run == Run.NONE && items.isEmpty()) return "";
    StringBuilder b = new StringBuilder(RomTrial.TAG);
    if (run == Run.NONE) b.append("没有试过");
    else b.append("算数 ").append(tries).append(" 次，一共开了 ").append(starts).append(" 次，用了 ").append((usedMs + 30_000) / 60_000).append(" 分钟");
    for (Item i : items.values()) b.append("；").append(i.act.kind.equals(Act.STOP) ? "停 " + i.act.pkg() + "/" + i.act.brief() : i.act.title()).append("（").append(i.effect()).append("）");
    if (items.isEmpty()) b.append("；没有试出要另外改的");
    if (!boots.isEmpty()) b.append("；每次：").append(String.join(" → ", boots));
    if (recheck) b.append("；App 更新过，还没重新验");
    if (!result.isEmpty()) b.append("；结果：").append(result);
    else if (run == Run.RUNNING) b.append("；还在试");
    String s = b.toString();
    return s.length() <= 1200 ? s : s.substring(0, 1199) + "…";
  }
}
