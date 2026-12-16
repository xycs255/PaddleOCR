package com.xycs.vmbench.labapp.engine;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.ActionSpec;
import com.xycs.vmbench.lab.CommandVerifier;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.Executor;
import com.xycs.vmbench.lab.LabClock;
import com.xycs.vmbench.lab.LabHold;
import com.xycs.vmbench.lab.LabLog;
import com.xycs.vmbench.lab.Params;
import com.xycs.vmbench.lab.Redactor;
import com.xycs.vmbench.labapp.LabProtocol;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 本机试跑：用户在手机上手点一条白名单动作，经和远程命令同一个 Executor -> LabBridge 路径执行。
 * 不写 GitHub、不进 :lab 的账本/会话、不需要令牌或会话；结果只放在内存列表里（最近 30 条），不落盘。
 * 文字会经 Redactor 做一份「会被发回去的预览」；远程时受文字回传开关管的动作，在 Entry 里标 textGatedOff。
 * 这个类是 labapp 里唯一调用 CommandVerifier.Command.local 的地方（攻击面脚本 L5）。
 */
public final class LocalRun {
  public interface Listener {
    void onChanged();
  }

  public static final class Entry {
    public final String id, action;
    public final long startedWall;
    public volatile String state = "running", code = "", detail = "";
    public volatile Map<String, Object> metrics = Collections.emptyMap();
    /** previewText = Redactor 之后「会被发回去的文字」；rawText 只给用户在手机上看 */
    public volatile String rawText, previewText;
    public volatile int redactions;
    public volatile Set<String> redactKinds = Collections.emptySet();
    /** 远程时这条文字会因 textReturn=false 被丢 */
    public volatile boolean textGatedOff;
    public volatile int ms;

    Entry(String id, String action, long startedWall) {
      this.id = id;
      this.action = action;
      this.startedWall = startedWall;
    }
  }

  private static final int KEEP = 30;
  private static LocalRun inst;

  public static synchronized LocalRun get(Context app) {
    if (inst == null) inst = new LocalRun(app.getApplicationContext(), new InProcessEngineLink(app));
    return inst;
  }

  /** 测试用：换成指定的 link（比如带假处理器的桥）。 */
  static LocalRun forTest(Context app, EngineLink link) {
    return new LocalRun(app.getApplicationContext(), link);
  }

  private final Handler main = new Handler(Looper.getMainLooper());
  private final LinkedList<Entry> entries = new LinkedList<Entry>();
  private final Map<String, Entry> byId = new LinkedHashMap<String, Entry>();
  private final List<Listener> listeners = new CopyOnWriteArrayList<Listener>();
  private final Executor exec;
  private final Random rnd = new Random();
  private int seq;

  private LocalRun(Context app, EngineLink link) {
    LabClock clock = new LabClock() {
      @Override
      public long wallSec() {
        return System.currentTimeMillis() / 1000L;
      }

      @Override
      public long elapsedMs() {
        return SystemClock.elapsedRealtime();
      }
    };
    exec = new Executor(link, clock, new Executor.Listener() {
      @Override
      public void started(Executor.Job job) {
        // 状态默认就是 running，不需要动
      }

      @Override
      public void finished(Executor.Job job, Executor.Outcome o) {
        onFinished(job, o);
      }
    }, Executor.SPEC_TIMEOUTS, 5000, LabHold.NONE, LabLog.NONE);
  }

  /**
   * 提交一条动作，返回 entry id。非法 -> IllegalArgumentException：
   * "bad_action"（不在白名单）、"local_unavailable"（只能在 :lab 里跑的动作）、"bad_param:键:原因"、"queue_full"。
   * gpu.g0b 的 ramp=true 要由调用方先弹确认框；这里只放行参数里明写 true 的那一次。
   */
  public String submit(String action, Map<String, Object> rawParams) {
    ActionSpec spec = ActionRegistry.get(action);
    if (spec == null) throw new IllegalArgumentException("bad_action");
    if (LabProtocol.PROC_LOCAL.contains(action) && !"lab.ping".equals(action)) throw new IllegalArgumentException("local_unavailable");
    Params p;
    try {
      p = Params.validate(spec, rawParams == null ? Collections.<String, Object>emptyMap() : rawParams);
    } catch (Params.Bad e) {
      throw new IllegalArgumentException("bad_param:" + e.detail);
    }
    String id = newId();
    CommandVerifier.Command cmd = CommandVerifier.Command.local(id, spec, p);
    Entry e = new Entry(id, action, System.currentTimeMillis() / 1000L);
    e.textGatedOff = LabProtocol.isTextGated(action, p.has("digest") && p.getBool("digest"));
    synchronized (entries) {
      entries.addFirst(e);
      byId.put(id, e);
      while (entries.size() > KEEP) byId.remove(entries.removeLast().id);
    }
    if (!exec.submit(cmd)) {
      synchronized (entries) {
        entries.remove(e);
        byId.remove(id);
      }
      throw new IllegalArgumentException("queue_full");
    }
    changed();
    return id;
  }

  public void cancel(String id) {
    exec.cancel(id, "user");
  }

  /** 最近 30 条，新的在前（拷贝） */
  public List<Entry> recent() {
    synchronized (entries) {
      return new ArrayList<Entry>(entries);
    }
  }

  public void addListener(Listener l) {
    listeners.add(l);
  }

  public void removeListener(Listener l) {
    listeners.remove(l);
  }

  /** 测试用：关掉执行器线程 */
  void close() {
    exec.shutdown();
  }

  private void onFinished(Executor.Job job, Executor.Outcome o) {
    Entry e;
    synchronized (entries) {
      e = byId.get(job.id());
    }
    if (e == null) return;
    e.code = o.code;
    e.detail = o.detail;
    e.metrics = o.metrics == null ? Collections.<String, Object>emptyMap() : o.metrics;
    e.ms = (int) Math.min(Integer.MAX_VALUE, o.ranMs);
    String raw = o.digestText;
    e.rawText = raw;
    if (raw != null) {
      Redactor.Out out = new Redactor().redact(raw);
      e.previewText = out.text;
      e.redactions = out.hits;
      e.redactKinds = new HashSet<String>(out.kinds);
    }
    e.state = o.state;  // 最后才改状态：读的一方看到不再是 running 时，文字和脱敏统计已经就位
    changed();
  }

  private void changed() {
    main.post(new Runnable() {
      @Override
      public void run() {
        for (Listener l : listeners) l.onChanged();
      }
    });
  }

  /** YYYYMMDDTHHMMSSZ-6hex（和核心命令 id 同格式；同一秒内用序号 + 随机保证不重） */
  private synchronized String newId() {
    SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US);
    f.setTimeZone(TimeZone.getTimeZone("UTC"));
    String id;
    do {
      seq++;
      id = f.format(new Date()) + String.format(Locale.US, "-%06x", (rnd.nextInt(1 << 20) << 4 | (seq & 15)) & 0xffffff);
    } while (byIdContains(id));
    return id;
  }

  private boolean byIdContains(String id) {
    synchronized (entries) {
      return byId.containsKey(id);
    }
  }
}
