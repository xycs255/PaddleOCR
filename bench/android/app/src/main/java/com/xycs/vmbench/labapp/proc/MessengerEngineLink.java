package com.xycs.vmbench.labapp.proc;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import com.xycs.vmbench.lab.EngineDiedException;
import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.LabClock;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.LabWire;
import java.util.concurrent.ConcurrentHashMap;

/**
 * :lab -> 主进程引擎服务（EngineCommandService）的 Messenger 连接。
 *
 * - run()：在核心 Executor 的工作线程里阻塞，发 C_CALL，200 ms 一片等 S_RESULT；取消时发一次 C_CANCEL 但继续等
 *   （由核心看门狗最终收掉）；连接断开 -> EngineDiedException("binder_died")；没收到任何应答 -> EngineDiedException("no_reply")。
 * - foreground() / mutexBusy()：只读最近一次 S_STATE 的缓存（核心在轮询线程里同步调它们，不能走 binder 往返）；
 *   缓存过期或没连上：foreground 为 false，vm/gpu 互斥组回答 "engine_unreachable"（宁可让命令得到 busy，也不在失联时硬闯）。
 * - 连接掉了会重新绑定（会把主进程重新拉起来），并把保存的 HELLO 再发一遍。
 *
 * 主进程的服务按「组件名字符串」找，:lab 里的代码不引用任何引擎类。
 */
public final class MessengerEngineLink implements EngineConn {
    static final String ENGINE_SERVICE = "com.xycs.vmbench.labapp.engine.EngineCommandService";
    static final long SLICE_MS = 200;
    static final String UNREACHABLE = "engine_unreachable";

    private static final class Slot {
        volatile Result result;
        volatile boolean started, died;
        final Object mon = new Object();

        void done(Result r) {
            synchronized (mon) {
                if (result == null) result = r;
                mon.notifyAll();
            }
        }

        void die() {
            synchronized (mon) {
                died = true;
                mon.notifyAll();
            }
        }
    }

    private final Context app;
    private final LabClock clock;
    private HandlerThread thread;
    private volatile Handler handler;
    private volatile Messenger inbound;
    private final ConcurrentHashMap<String, Slot> pending = new ConcurrentHashMap<String, Slot>();
    private final Object connMon = new Object();

    private volatile Messenger outbound;
    private volatile LabWire.EngineState state;
    private volatile long stateAtMs = Long.MIN_VALUE / 2;
    private volatile boolean pong;
    private volatile boolean wanted;
    private volatile Bundle lastHello;
    private boolean bound;
    private IBinder linked;
    private final IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
        @Override
        public void binderDied() {
            onLost();
        }
    };

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            onConnected(service);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            onLost();
        }

        @Override
        public void onBindingDied(ComponentName name) {
            onLost();
            Handler h = handler;
            if (wanted && h != null) h.post(new Runnable() {
                @Override
                public void run() {
                    rebind();
                }
            });
        }

        @Override
        public void onNullBinding(ComponentName name) {
            onLost();
        }
    };

    public MessengerEngineLink(Context app, LabClock clock) {
        this.app = app.getApplicationContext();
        this.clock = clock;
    }

    /** 收消息的线程：每次 connect 起一个，disconnect 退掉（同一个对象可以连续用于多个会话）。 */
    private void startThread() {
        if (thread != null) return;
        thread = new HandlerThread("lab-link");
        thread.start();
        handler = new Handler(thread.getLooper()) {
            @Override
            public void handleMessage(Message m) {
                onMessage(m);
            }
        };
        inbound = new Messenger(handler);
    }

    // ---------------------------------------------------------------- 连接

    private Intent target() {
        return new Intent().setClassName(app.getPackageName(), ENGINE_SERVICE);
    }

    @Override
    public boolean connect(long waitMs) throws InterruptedException {
        wanted = true;
        synchronized (connMon) {
            startThread();
            if (!bound) {
                try {
                    bound = app.bindService(target(), conn, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
                } catch (RuntimeException e) {
                    bound = false;
                }
            }
            long end = clock.elapsedMs() + Math.max(0, waitMs);
            while (outbound == null && bound) {
                long left = end - clock.elapsedMs();
                if (left <= 0) break;
                connMon.wait(Math.min(left, 100));
            }
        }
        if (outbound == null) return false;
        // 先 ping 一下：主进程回 S_PONG 说明服务真的在听（最多再等 2 秒，没回也不算失败）
        long end = clock.elapsedMs() + Math.min(2000, Math.max(0, waitMs));
        while (!pong && state == null && clock.elapsedMs() < end) Thread.sleep(50);
        return true;
    }

    /** 服务连上了（系统回调，也给测试直接调）：记下对端、登记死亡通知、重发 HELLO、ping 一下。 */
    void onConnected(IBinder service) {
        synchronized (connMon) {
            startThread();
            outbound = new Messenger(service);
            try {
                service.linkToDeath(death, 0);
                linked = service;
            } catch (RemoteException | RuntimeException e) {
                linked = null;
            }
            connMon.notifyAll();
        }
        Bundle h = lastHello;
        if (h != null) sendMsg(LabProtocol.C_HELLO, h);
        sendMsg(LabProtocol.C_PING, new Bundle());
    }

    private void rebind() {
        synchronized (connMon) {
            if (!wanted) return;
            try {
                if (bound) app.unbindService(conn);
            } catch (RuntimeException e) {
                // 已经解绑了
            }
            bound = false;
            try {
                bound = app.bindService(target(), conn, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
            } catch (RuntimeException e) {
                bound = false;
            }
        }
    }

    void onLost() {
        synchronized (connMon) {
            outbound = null;
            if (linked != null) {
                try {
                    linked.unlinkToDeath(death, 0);
                } catch (RuntimeException e) {
                    // 无所谓
                }
                linked = null;
            }
        }
        state = null;
        for (Slot s : pending.values()) s.die();
    }

    @Override
    public void hello(LabWire.Hello h) {
        Bundle b = LabWire.hello(h);
        lastHello = b;
        sendMsg(LabProtocol.C_HELLO, b);
    }

    @Override
    public void sessionEnd(String reason) {
        Bundle b = new Bundle();
        b.putString(LabProtocol.K_REASON, reason == null ? "" : reason);
        lastHello = null;   // 会话结束后不留复活路径：主进程被杀后重连不会再把整套档位的 HELLO 发一遍
        sendMsg(LabProtocol.C_SESSION_END, b);
    }

    @Override
    public void disconnect() {
        wanted = false;
        lastHello = null;
        synchronized (connMon) {
            try {
                if (bound) app.unbindService(conn);
            } catch (RuntimeException e) {
                // 已经解绑了
            }
            bound = false;
        }
        onLost();
        synchronized (connMon) {
            if (thread != null) {
                thread.quitSafely();
                thread = null;
                handler = null;
                inbound = null;
            }
        }
    }

    @Override
    public boolean isLinked() {
        return outbound != null && fresh();
    }

    private boolean fresh() {
        return state != null && clock.elapsedMs() - stateAtMs <= LabProtocol.STATE_STALE_MS;
    }

    // ---------------------------------------------------------------- 收发

    /** 成功发出返回 true；对端死了 / 没连上返回 false。 */
    private boolean sendMsg(int what, Bundle data) {
        Messenger out = outbound;
        if (out == null) return false;
        Message m = Message.obtain(null, what);
        m.setData(data);
        m.replyTo = inbound;
        try {
            out.send(m);
            return true;
        } catch (DeadObjectException e) {
            onLost();
            return false;
        } catch (RemoteException | RuntimeException e) {
            return false;
        }
    }

    private void onMessage(Message m) {
        Bundle b = m.getData();
        switch (m.what) {
            case LabProtocol.S_STATE:
                state = LabWire.state(b);
                stateAtMs = clock.elapsedMs();
                pong = true;
                break;
            case LabProtocol.S_PONG:
                pong = true;
                break;
            case LabProtocol.S_STARTED: {
                Slot s = slotOf(b);
                if (s != null) s.started = true;
                break;
            }
            case LabProtocol.S_RESULT: {
                Slot s = slotOf(b);
                if (s == null) break;
                s.done(decode(b));
                break;
            }
            case LabProtocol.S_ERROR: {
                Slot s = slotOf(b);
                if (s == null) break;
                String c = b == null ? null : b.getString(LabProtocol.K_ERR);
                s.done(errorResult(c));
                break;
            }
            default:
                break;
        }
    }

    private static EngineLink.Result decode(Bundle b) {
        try {
            return LabWire.result(b);
        } catch (LabWire.ProtocolException e) {
            return EngineLink.Result.failed("bad_result", e.getMessage() == null ? "" : e.getMessage());
        }
    }

    static EngineLink.Result errorResult(String code) {
        if ("busy_calls".equals(code)) return EngineLink.Result.failed(LabProtocol.B_BUSY, "busy_calls");
        if ("dup_call".equals(code)) return EngineLink.Result.failed("dup_call", "");
        return EngineLink.Result.failed("engine_error", "");
    }

    private Slot slotOf(Bundle b) {
        String id = LabWire.callId(b);
        return id == null ? null : pending.get(id);
    }

    // ---------------------------------------------------------------- EngineLink

    @Override
    public Result run(Request req, Cancel cancel) throws EngineDiedException, InterruptedException {
        if (cancel.isCancelled()) return new Result("cancelled", "cancelled_early", "", null, null);
        Slot slot = new Slot();
        pending.put(req.id, slot);
        try {
            Bundle call = LabWire.call(req);
            call.putString(LabProtocol.K_CID, req.id);
            if (outbound == null) throw new EngineDiedException("not_connected");
            if (!sendMsg(LabProtocol.C_CALL, call)) throw new EngineDiedException("binder_died");
            long t0 = clock.elapsedMs();
            long total = req.spec.timeoutS * 1000L + LabProtocol.CALL_NO_REPLY_GRACE_MS;
            boolean cancelSent = false;
            while (true) {
                synchronized (slot.mon) {
                    if (slot.result == null && !slot.died) slot.mon.wait(SLICE_MS);
                }
                Result r = slot.result;
                if (r != null) return r;
                if (slot.died) throw new EngineDiedException("binder_died");
                if (cancel.isCancelled() && !cancelSent) {
                    cancelSent = true;
                    cancel(req.id);
                }
                long age = clock.elapsedMs() - t0;
                if (!slot.started && age > LabProtocol.CALL_NO_REPLY_GRACE_MS) throw new EngineDiedException("no_reply");
                if (age > total) throw new EngineDiedException("no_reply");
            }
        } catch (InterruptedException e) {
            cancel(req.id);
            throw e;
        } finally {
            pending.remove(req.id);
        }
    }

    @Override
    public void cancel(String id) {
        try {
            Bundle b = new Bundle();
            b.putString(LabProtocol.K_CID, id);
            sendMsg(LabProtocol.C_CANCEL, b);
        } catch (RuntimeException e) {
            // 不阻塞、不抛
        }
    }

    @Override
    public boolean foreground() {
        LabWire.EngineState s = state;
        return s != null && fresh() && s.fg && s.interactive;
    }

    @Override
    public String mutexBusy(String group) {
        if ("root".equals(group) || group == null || "none".equals(group)) return null;
        LabWire.EngineState s = state;
        if (s == null || !fresh()) return UNREACHABLE;
        if ("vm".equals(group)) return s.uiBusyVm;
        if ("gpu".equals(group)) return s.uiBusyGpu;
        return null;
    }

    @Override
    public Device device() {
        return null;   // 设备摘要由外层的 LabEngineLink 直接读本机，不走主进程
    }

    /** 测试用：当前缓存的引擎状态（可能为 null）。 */
    LabWire.EngineState cachedState() {
        return state;
    }
}
