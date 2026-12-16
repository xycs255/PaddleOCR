package com.xycs.vmbench.labapp.engine;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.os.SystemClock;
import com.xycs.vmbench.LabEngineAccess;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.LabWire;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 主进程里的引擎命令入口（exported=false，只有本 App 能绑）：只收白名单动作，结果原路发回。
 * 不在 onCreate 里碰引擎（无头拉起时越轻越好）；onCreate 只回滚上次被杀时留下的 pref、装崩溃日志。
 * 一次只服务一个会话（一个 :lab 客户端）：客户端 Binder 死了或解绑，等同会话结束。
 */
public final class EngineCommandService extends Service {
  private HandlerThread thread;
  private Handler handler;
  private Messenger messenger;
  private ThreadPoolExecutor pool;
  private LabBridge bridge;
  private StatePusher pusher;

  /** 当前客户端（HELLO 之后）；只在 lab-ctl 线程里读写 */
  private Messenger client;
  private LabWire.Hello hello;
  private IBinder.DeathRecipient death;
  private IBinder deathBinder;
  private boolean pushing;

  private final Map<String, EngineLink.Cancel> running = new ConcurrentHashMap<String, EngineLink.Cancel>();
  private final Map<String, Long> cancelledEarly = new LinkedHashMap<String, Long>();
  private static final long EARLY_TTL_MS = 10 * 60_000L;
  private static final int EARLY_MAX = 64;

  @Override
  public void onCreate() {
    super.onCreate();
    PrefGuard.recover(this);
    LabEngineAccess.installCrashLog(this);
    bridge = bridgeForService();
    pusher = new StatePusher(getApplicationContext(), bridge);
    thread = new HandlerThread("lab-ctl");
    thread.start();
    handler = new Handler(thread.getLooper(), new Handler.Callback() {
      @Override
      public boolean handleMessage(Message m) {
        onMessage(m);
        return true;
      }
    });
    messenger = new Messenger(handler);
    final AtomicInteger n = new AtomicInteger();
    pool = new ThreadPoolExecutor(0, LabProtocol.MAX_ENGINE_CALLS, 30, TimeUnit.SECONDS, new SynchronousQueue<Runnable>(), new ThreadFactory() {
      @Override
      public Thread newThread(Runnable r) {
        Thread t = new Thread(r, "lab-call-" + n.incrementAndGet());
        t.setDaemon(true);
        return t;
      }
    });
  }

  /** 测试替换点：Robolectric 里换成带假处理器/假引擎的桥。 */
  static volatile LabBridge bridgeForTest;

  private LabBridge bridgeForService() {
    LabBridge t = bridgeForTest;
    return t != null ? t : LabBridge.get(getApplicationContext());
  }

  @Override
  public IBinder onBind(Intent intent) {
    return messenger.getBinder();
  }

  @Override
  public boolean onUnbind(Intent intent) {
    // 最后一个客户端走了：会话在主进程一侧的落点（:lab 被杀 = 会话结束）
    if (handler != null) {
      handler.post(new Runnable() {
        @Override
        public void run() {
          endClient("process_died");
        }
      });
    }
    return false;
  }

  @Override
  public void onDestroy() {
    if (handler != null) {
      handler.removeCallbacksAndMessages(null);
      endClient("service_destroyed");
    }
    if (pool != null) pool.shutdownNow();
    if (thread != null) thread.quitSafely();
    super.onDestroy();
  }

  // ------------------------------------------------------------------ 消息分派（lab-ctl 线程）

  private void onMessage(Message m) {
    // 纵深防御：服务本来就 exported=false（同 UID 才绑得上），这里再认一次调用方的 UID，自报的档位等不理会别的 UID
    if (m.sendingUid != android.os.Process.myUid()) return;
    try {
      Bundle b = m.getData();
      switch (m.what) {
        case LabProtocol.C_HELLO:
          onHello(m.replyTo, b);
          break;
        case LabProtocol.C_CALL:
          onCall(m.replyTo != null ? m.replyTo : client, b);
          break;
        case LabProtocol.C_CANCEL:
          onCancel(b);
          break;
        case LabProtocol.C_SESSION_END:
          endClient(b == null ? "session_end" : reasonOf(b.getString(LabProtocol.K_REASON)));
          break;
        case LabProtocol.C_PING:
          send(m.replyTo != null ? m.replyTo : client, LabProtocol.S_PONG, new Bundle());
          break;
        default:
          send(m.replyTo, LabProtocol.S_ERROR, errBundle(null, "unknown_message"));
      }
    } catch (RuntimeException e) {
      // 一条坏消息不该弄死线程；只回一个固定码，不带原文
      send(m.replyTo, LabProtocol.S_ERROR, errBundle(null, "internal"));
    }
  }

  private static String reasonOf(String s) {
    return s == null ? "session_end" : LabBridge.sanitizeCode(s);
  }

  private void onHello(Messenger from, Bundle b) {
    if (from == null) return;
    LabWire.Hello h;
    try {
      h = LabWire.hello(b);
    } catch (LabWire.ProtocolException e) {
      send(from, LabProtocol.S_ERROR, errBundle(null, e.getMessage()));
      return;
    }
    if (client != null && hello != null) {
      if (hello.session.equals(h.session)) {
        // 同一会话的重复 HELLO：档位在会话内不可变
        if (!hello.tiers.equals(h.tiers)) {
          send(from, LabProtocol.S_ERROR, errBundle(null, "hello_tiers"));
          return;
        }
      } else {
        endClient("replaced");
      }
    }
    client = from;
    hello = h;
    watchDeath(from);
    send(from, LabProtocol.S_STATE, LabWire.state(pusher.compute()));
    startPushing();
  }

  private void watchDeath(Messenger from) {
    unwatchDeath();
    final IBinder b = from.getBinder();
    death = new IBinder.DeathRecipient() {
      @Override
      public void binderDied() {
        if (handler != null) {
          handler.post(new Runnable() {
            @Override
            public void run() {
              endClient("process_died");
            }
          });
        }
      }
    };
    try {
      b.linkToDeath(death, 0);
      deathBinder = b;
    } catch (RemoteException e) {
      death = null;
      deathBinder = null;
    }
  }

  private void unwatchDeath() {
    if (deathBinder != null && death != null) {
      try {
        deathBinder.unlinkToDeath(death, 0);
      } catch (RuntimeException ignore) {
        // 已经解过
      }
    }
    death = null;
    deathBinder = null;
  }

  private void startPushing() {
    if (pushing) return;
    pushing = true;
    handler.postDelayed(pushTick, LabProtocol.STATE_PUSH_MS);
  }

  private final Runnable pushTick = new Runnable() {
    @Override
    public void run() {
      if (client == null) {
        pushing = false;
        return;
      }
      send(client, LabProtocol.S_STATE, LabWire.state(pusher.compute()));
      handler.postDelayed(this, LabProtocol.STATE_PUSH_MS);
    }
  };

  private void onCall(final Messenger to, Bundle b) {
    if (to == null) return;
    final LabWire.Call call;
    try {
      call = LabWire.call(b);
    } catch (LabWire.ProtocolException e) {
      send(to, LabProtocol.S_ERROR, errBundle(LabWire.callId(b), e.getMessage()));
      return;
    }
    final LabWire.Hello h = hello;
    if (client == null || h == null) {
      send(to, LabProtocol.S_ERROR, errBundle(call.id, "no_hello"));
      return;
    }
    if (!h.tiers.contains(call.spec.tier)) {
      send(to, LabProtocol.S_RESULT, LabWire.result(call.id, EngineLink.Result.failed(LabProtocol.B_TIER, "")));
      return;
    }
    if (running.containsKey(call.id)) {
      send(to, LabProtocol.S_ERROR, errBundle(call.id, "dup_call"));
      return;
    }
    pruneEarly();
    if (cancelledEarly.remove(call.id) != null) {
      send(to, LabProtocol.S_RESULT, LabWire.result(call.id, new EngineLink.Result("cancelled", "user", "", null, null)));
      return;
    }
    final EngineLink.Cancel cancel = new EngineLink.Cancel();
    running.put(call.id, cancel);
    final LabBridge.Origin origin = LabBridge.Origin.remote(h);
    try {
      pool.execute(new Runnable() {
        @Override
        public void run() {
          send(to, LabProtocol.S_STARTED, startedBundle(call.id));
          EngineLink.Result r;
          try {
            r = bridge.run(call.id, call.spec, call.params, origin, cancel);
          } catch (Throwable e) {
            r = EngineLink.Result.failed("handler_error", LabBridge.simpleName(e));
          } finally {
            running.remove(call.id);
          }
          send(to, LabProtocol.S_RESULT, LabWire.result(call.id, r));
        }
      });
    } catch (RejectedExecutionException e) {
      running.remove(call.id);
      send(to, LabProtocol.S_ERROR, errBundle(call.id, "busy_calls"));
    }
  }

  private void onCancel(Bundle b) {
    String id = LabWire.callId(b);
    if (id == null) return;
    String why = LabBridge.sanitizeCode(b.getString(LabProtocol.K_REASON, "user"));
    EngineLink.Cancel c = running.get(id);
    if (c != null) {
      c.request(why);
      return;
    }
    // C_CANCEL 可能先于 C_CALL 到达：记下来，CALL 到达时直接返回 cancelled
    cancelledEarly.put(id, Long.valueOf(SystemClock.elapsedRealtime()));
    pruneEarly();
  }

  private void pruneEarly() {
    long now = SystemClock.elapsedRealtime();
    for (Iterator<Map.Entry<String, Long>> it = cancelledEarly.entrySet().iterator(); it.hasNext(); ) {
      if (now - it.next().getValue().longValue() > EARLY_TTL_MS) it.remove();
    }
    while (cancelledEarly.size() > EARLY_MAX) {
      Iterator<String> it = cancelledEarly.keySet().iterator();
      it.next();
      it.remove();
    }
  }

  /** 会话在主进程一侧结束：取消在跑的调用、跑清理、关 lab 起的虚拟机、忘掉客户端。幂等。 */
  private void endClient(String reason) {
    for (EngineLink.Cancel c : running.values()) c.request("session_end");
    unwatchDeath();
    client = null;
    hello = null;
    cancelledEarly.clear();
    handler.removeCallbacks(pushTick);
    pushing = false;
    bridge.endSession(reason);
  }

  // ------------------------------------------------------------------ 发送

  private static Bundle startedBundle(String cid) {
    Bundle b = new Bundle();
    b.putString(LabProtocol.K_CID, cid);
    return b;
  }

  private static Bundle errBundle(String cid, String what) {
    Bundle b = new Bundle();
    if (cid != null) b.putString(LabProtocol.K_CID, cid);
    b.putString(LabProtocol.K_ERR, what == null ? "error" : what);
    return b;
  }

  private static void send(Messenger to, int what, Bundle data) {
    if (to == null) return;
    Message m = Message.obtain(null, what);
    m.setData(data);
    try {
      to.send(m);
    } catch (RemoteException e) {
      // 对方走了：Binder 死亡回调会收尾
    }
  }

  /** 测试用：当前还在跑的调用数 */
  int runningCount() {
    return running.size();
  }
}
