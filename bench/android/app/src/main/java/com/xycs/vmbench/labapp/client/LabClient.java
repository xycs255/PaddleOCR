package com.xycs.vmbench.labapp.client;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import com.xycs.vmbench.labapp.LabControl;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.LabSettings;
import com.xycs.vmbench.labapp.LabWire;
import com.xycs.vmbench.labapp.SessionInfo;
import com.xycs.vmbench.labapp.UiWire;
import com.xycs.vmbench.labapp.proc.LabService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 界面进程里的 :lab 客户端（{@link LabControl} 的实现）。
 * connect() 绑 LabService（BIND_AUTO_CREATE，不起前台服务）并登记；请求用请求号和应答对上，10 秒没应答回调 "timeout"；
 * 断线时所有等待中的请求回调 "disconnected"，系统会自动重连，重连后重新登记。所有回调都在主线程。
 * start() 是整个包里唯一调 startForegroundService 的地方，只能在界面前台的点击回调里用（系统限制）。
 */
public final class LabClient implements LabControl {
    public static final long TIMEOUT_MS = 10_000;

    private static LabClient inst;

    /** 取单例；不自动连接（页面经 connect / watch 连，没进过页面就不会拉起 :lab）。 */
    public static synchronized LabControl get(Context c) {
        if (inst == null) inst = new LabClient(c.getApplicationContext());
        return inst;
    }

    private interface Parser<T> {
        T parse(Bundle b);
    }

    private static final class Pending<T> {
        final Callback<T> cb;
        final Parser<T> parser;
        Runnable timeout;

        Pending(Callback<T> cb, Parser<T> parser) {
            this.cb = cb;
            this.parser = parser;
        }
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Messenger inbound;
    private final List<Listener> listeners = new CopyOnWriteArrayList<Listener>();
    private final Map<Integer, Pending<?>> pending = new HashMap<Integer, Pending<?>>();
    private final List<Runnable> queued = new ArrayList<Runnable>();
    private int seq;
    private boolean bound;
    /** 当前的绑定是旁观（不带 BIND_AUTO_CREATE）的 */
    private boolean passive;
    private Messenger outbound;
    private volatile SessionInfo info = SessionInfo.off();
    private volatile LabSettings settings = LabSettings.defaults();

    LabClient(Context app) {
        this.app = app;
        this.inbound = new Messenger(new Handler(Looper.getMainLooper()) {
            @Override
            public void handleMessage(Message m) {
                onMessage(m);
            }
        });
    }

    /** 测试用：不走单例。 */
    public static LabClient forTest(Context c) {
        return new LabClient(c.getApplicationContext());
    }

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            outbound = new Messenger(service);
            send(LabProtocol.U_REGISTER, new Bundle());
            List<Runnable> run;
            synchronized (queued) {
                run = new ArrayList<Runnable>(queued);
                queued.clear();
            }
            for (Runnable r : run) r.run();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            outbound = null;
            info = SessionInfo.off();
            failAll("disconnected");
            notifyListeners();
        }
    };

    // ---------------------------------------------------------------- 连接

    @Override
    public void connect(Context ctx) {
        if (bound && !passive) return;
        if (bound) dropBinding();   // 旁观 -> 正式：先解掉旧的绑定再用 BIND_AUTO_CREATE 重绑
        try {
            bound = app.bindService(new Intent(app, LabService.class), conn, Context.BIND_AUTO_CREATE);
        } catch (RuntimeException e) {
            bound = false;
        }
        passive = false;
    }

    @Override
    public void watch(Context ctx) {
        if (bound) return;
        try {
            // flags = 0：服务没在跑就只是登记，等它被别处（开启会话）启动了才连上
            bound = app.bindService(new Intent(app, LabService.class), conn, 0);
        } catch (RuntimeException e) {
            bound = false;
        }
        passive = bound;
    }

    private void dropBinding() {
        if (outbound != null) send(LabProtocol.U_UNREGISTER, new Bundle());
        try {
            app.unbindService(conn);
        } catch (RuntimeException e) {
            // 已经解绑
        }
        bound = false;
        outbound = null;
    }

    @Override
    public void disconnect() {
        if (outbound != null) send(LabProtocol.U_UNREGISTER, new Bundle());
        if (bound) {
            try {
                app.unbindService(conn);
            } catch (RuntimeException e) {
                // 已经解绑
            }
        }
        bound = false;
        passive = false;
        outbound = null;
        failAll("disconnected");
    }

    @Override
    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    @Override
    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    @Override
    public SessionInfo state() {
        return info;
    }

    @Override
    public LabSettings settings() {
        return settings;
    }

    private void notifyListeners() {
        SessionInfo s = info;
        for (Listener l : listeners) l.onState(s);
    }

    // ---------------------------------------------------------------- 收发

    private boolean send(int what, Bundle data) {
        Messenger out = outbound;
        if (out == null) return false;
        Message m = Message.obtain(null, what);
        m.setData(data);
        m.replyTo = inbound;
        try {
            out.send(m);
            return true;
        } catch (RemoteException | RuntimeException e) {
            return false;
        }
    }

    private <T> void request(final int what, final Bundle data, Callback<T> cb, Parser<T> parser) {
        final int req;
        final Pending<T> p = new Pending<T>(cb, parser);
        synchronized (pending) {
            req = ++seq;
            pending.put(req, p);
        }
        data.putInt(LabProtocol.K_REQ, req);
        p.timeout = new Runnable() {
            @Override
            public void run() {
                complete(req, null, "timeout");
            }
        };
        main.postDelayed(p.timeout, TIMEOUT_MS);
        Runnable go = new Runnable() {
            @Override
            public void run() {
                if (!send(what, data)) complete(req, null, "disconnected");
            }
        };
        if (outbound != null) {
            go.run();
            return;
        }
        connect(app);
        synchronized (queued) {
            queued.add(go);
        }
        if (outbound != null) {   // 排队的同时刚好连上了
            List<Runnable> run;
            synchronized (queued) {
                run = new ArrayList<Runnable>(queued);
                queued.clear();
            }
            for (Runnable r : run) r.run();
        }
    }

    @SuppressWarnings("unchecked")
    private void complete(int req, Bundle reply, String error) {
        Pending<Object> p;
        synchronized (pending) {
            p = (Pending<Object>) pending.remove(req);
        }
        if (p == null) return;
        if (p.timeout != null) main.removeCallbacks(p.timeout);
        if (p.cb == null) return;
        Object v = null;
        if (error == null && p.parser != null && reply != null) {
            try {
                v = p.parser.parse(reply);
            } catch (RuntimeException e) {
                error = "bad_reply";
            }
        }
        p.cb.done(v, error);
    }

    private void failAll(String code) {
        List<Integer> ids;
        synchronized (pending) {
            ids = new ArrayList<Integer>(pending.keySet());
        }
        for (Integer i : ids) complete(i.intValue(), null, code);
    }

    private void onMessage(Message m) {
        Bundle b = m.getData();
        if (m.what == LabProtocol.L_STATE) {
            info = LabWire.sessionInfo(b);
            LabSettings s = UiWire.settings(b);
            if (s != null) settings = s;
            notifyListeners();
        } else if (m.what == LabProtocol.L_REPLY && b != null) {
            complete(b.getInt(LabProtocol.K_REQ, -1), b, b.getString(LabProtocol.K_ERR));
        }
    }

    // ---------------------------------------------------------------- LabControl

    private static final Parser<Void> NONE = new Parser<Void>() {
        @Override
        public Void parse(Bundle b) {
            return null;
        }
    };
    private static final Parser<String> VALUE = new Parser<String>() {
        @Override
        public String parse(Bundle b) {
            return b.getString(UiWire.V, "");
        }
    };
    private static final Parser<TestReport> REPORT = new Parser<TestReport>() {
        @Override
        public TestReport parse(Bundle b) {
            return UiWire.report(b);
        }
    };

    @Override
    public void saveSettings(LabSettings s, Callback<Void> cb) {
        request(LabProtocol.U_SET_SETTINGS, UiWire.putSettings(new Bundle(), s), cb, NONE);
    }

    @Override
    public void preflight(Callback<TestReport> cb) {
        request(LabProtocol.U_PREFLIGHT, new Bundle(), cb, REPORT);
    }

    @Override
    public void start(int minutes, Set<String> tiers, boolean rampOk, Callback<Void> cb) {
        Intent i = new Intent(app, LabService.class).setAction(LabProtocol.ACTION_START);
        i.putExtra(LabProtocol.EXTRA_MINUTES, minutes);
        i.putExtra(LabProtocol.EXTRA_TIERS, tiers.toArray(new String[0]));
        i.putExtra(LabProtocol.EXTRA_RAMP, rampOk);
        try {
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(i);
            else app.startService(i);
        } catch (RuntimeException e) {
            // 系统不让起前台服务（比如不在前台）：不开始，原因码给界面
            if (cb != null) cb.done(null, "fgs_failed");
            return;
        }
        connect(app);
        if (cb != null) cb.done(null, null);
    }

    @Override
    public void stop() {
        if (outbound != null && send(LabProtocol.U_STOP, new Bundle())) return;
        try {
            app.startService(new Intent(app, LabService.class).setAction(LabProtocol.ACTION_STOP));
        } catch (RuntimeException e) {
            // 服务没起来也就没有会话
        }
    }

    @Override
    public void saveToken(String token, Callback<String> cb) {
        Bundle b = new Bundle();
        b.putString(UiWire.K_TOKEN, token);
        request(LabProtocol.U_SET_TOKEN, b, cb, VALUE);
    }

    @Override
    public void clearToken(Callback<Void> cb) {
        request(LabProtocol.U_CLEAR_TOKEN, new Bundle(), cb, NONE);
    }

    @Override
    public void generateKey(Callback<String> cb) {
        request(LabProtocol.U_GEN_KEY, new Bundle(), cb, VALUE);
    }

    @Override
    public void clearKey(Callback<Void> cb) {
        request(LabProtocol.U_CLEAR_KEY, new Bundle(), cb, NONE);
    }

    @Override
    public void resetAll(Callback<Void> cb) {
        request(LabProtocol.U_RESET_ALL, new Bundle(), cb, NONE);
    }

    @Override
    public void testConnection(Callback<TestReport> cb) {
        request(LabProtocol.U_TEST_CONN, new Bundle(), cb, REPORT);
    }

    @Override
    public void selfCheck(Callback<String> cb) {
        request(LabProtocol.U_SELF_CHECK, new Bundle(), cb, VALUE);
    }

    @Override
    public void history(int n, Callback<List<HistoryRow>> cb) {
        Bundle b = new Bundle();
        b.putInt(UiWire.K_N, n);
        request(LabProtocol.U_HISTORY, b, cb, new Parser<List<HistoryRow>>() {
            @Override
            public List<HistoryRow> parse(Bundle r) {
                return UiWire.history(r);
            }
        });
    }

    @Override
    public void clearHistory(Callback<Void> cb) {
        request(LabProtocol.U_CLEAR_HISTORY, new Bundle(), cb, NONE);
    }
}
