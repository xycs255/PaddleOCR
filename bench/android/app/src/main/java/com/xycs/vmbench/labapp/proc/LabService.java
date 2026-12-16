package com.xycs.vmbench.labapp.proc;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.PowerManager;
import android.os.Process;
import android.os.RemoteException;
import com.xycs.vmbench.lab.ActionRegistry;
import com.xycs.vmbench.lab.LabClock;
import com.xycs.vmbench.lab.LabHold;
import com.xycs.vmbench.lab.LabSession;
import com.xycs.vmbench.labapp.LabControl;
import com.xycs.vmbench.labapp.LabProtocol;
import com.xycs.vmbench.labapp.LabSettings;
import com.xycs.vmbench.labapp.LabWire;
import com.xycs.vmbench.labapp.SessionInfo;
import com.xycs.vmbench.labapp.UiWire;
import java.io.File;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 远程测试通道的服务（独立进程 :lab）。会话开着时是前台服务（specialUse）；默认关，从不自己启动，开机什么都不跑。
 *
 * - 唯一的开始入口：ACTION_START（界面用 startForegroundService 发来，只带分钟数、档位、ramp，不带任何密钥）；
 *   onStartCommand 的第一件事是 startForeground，失败（含系统不让开前台服务）就不开始会话并发「已结束」通知。
 * - 唯一的关闭入口：{@link SessionController#requestEnd}（通知按钮 ACTION_STOP、界面 U_STOP、安全监控都到那里）。
 * - 重建 / 无 action 的 Intent：什么都不做，不复活（进程被杀 = 会话结束）。
 * - 界面经 Messenger 控制本服务（U_* 消息）；会联网或读写文件的请求都在单线程的 lab-misc 里跑，不占 Messenger 线程。
 * - 本进程不引用任何引擎类；整个 labapp 里只有这个类可以结束进程（35 秒看门狗）。
 */
public final class LabService extends Service {
    static final long STATE_PUSH_MS = 1000;

    private HandlerThread uiThread;
    private Handler uiHandler;
    private Messenger uiMessenger;
    private final List<Messenger> clients = new CopyOnWriteArrayList<Messenger>();
    private ExecutorService misc;
    private ScheduledExecutorService timer;
    private final Handler main = new Handler(Looper.getMainLooper());

    private LabNotifier notifier;
    private SessionController controller;
    private LabAdmin admin;
    private DeviceProbe probe;
    private PowerManager.WakeLock sessionLock;
    private final LabClock clock = new AndroidClock();
    private volatile LabSettings settingsCache = LabSettings.defaults();
    /** 测试接缝：Robolectric 里没有 AndroidKeyStore，测试注入软件密钥。生产里恒为 null。 */
    static volatile KeyProvider testKeyProvider;

    // ---------------------------------------------------------------- 生命周期

    @Override
    public void onCreate() {
        super.onCreate();
        File dir = new File(getNoBackupFilesDir(), "lab");
        dir.mkdirs();
        LabNotifier.ensureChannels(this);
        notifier = new LabNotifier(this);
        probe = new DeviceProbe(this);
        uiThread = new HandlerThread("lab-ctl-ui");
        uiThread.start();
        uiHandler = new Handler(uiThread.getLooper()) {
            @Override
            public void handleMessage(Message m) {
                onUiMessage(m);
            }
        };
        uiMessenger = new Messenger(uiHandler);
        misc = Executors.newSingleThreadExecutor(daemon("lab-misc"));
        timer = Executors.newSingleThreadScheduledExecutor(daemon("lab-timer"));

        KeyProvider kp = testKeyProvider != null ? testKeyProvider : new AndroidKeyProvider();
        SecretStore secrets = new KeystoreSecretStore(dir, kp);
        LabConfigStore config = new LabConfigStore(dir);
        LabHistory history = new LabHistory(dir);
        LabLogSink log = new LabLogSink();
        MessengerEngineLink conn = new MessengerEngineLink(this, clock);
        controller = new SessionController(new AndroidEnv(), secrets, config, new SessionController.LoopFactory() {
            @Override
            public Loop create(LabSettings s, String token, byte[] key, File ledgerFile, com.xycs.vmbench.lab.EngineLink link,
                    com.xycs.vmbench.lab.LabSleeper sleeper, LabHold hold, com.xycs.vmbench.lab.LabLog lg, com.xycs.vmbench.lab.Redactor red) {
                return new RunnerLoop(s, token, key, ledgerFile, clock, sleeper, link, hold, lg, red);
            }
        }, conn, new LabEngineLink.RootRunner() {
            @Override
            public com.xycs.vmbench.lab.EngineLink.Result run(com.xycs.vmbench.lab.ActionSpec spec, com.xycs.vmbench.lab.Params p,
                    com.xycs.vmbench.lab.EngineLink.Cancel cancel) throws InterruptedException {
                return RootProbe.run(spec, p, cancel);
            }
        }, new LabEngineLink.DeviceReader() {
            @Override
            public com.xycs.vmbench.lab.EngineLink.Device read() {
                return probe.read();
            }
        }, history, new ActiveMarker(dir), log, clock, new File(dir, "ledger"));
        admin = new LabAdmin(secrets, config, history, kp, probe, Build.VERSION.SDK_INT, new GithubProbe(), new LabAdmin.Activity() {
            @Override
            public boolean sessionActive() {
                return controller.isActive();
            }
        });
        settingsCache = admin.settings();
        // 密钥库解密（令牌 / K 的「已设置」状态）不在 onCreate 里做：ACTION_START 的 startForeground 之前不该有任何慢操作；
        // 开始会话、U_REGISTER、U_GET_STATE 各自会刷新。
        controller.recoverFromDeath();
    }

    /** Android 14+ 前台服务超时（specialUse 文档里没有超时，这是保险）：按用户关闭走统一的结束路径，不让系统因超时报错。 */
    @Override
    public void onTimeout(int startId) {
        onFgsTimeout();
    }

    /** Android 15+ 的两参数版本。 */
    @Override
    public void onTimeout(int startId, int fgsType) {
        onFgsTimeout();
    }

    private void onFgsTimeout() {
        try {
            controller.requestEnd(LabSession.EndReason.ERROR, "fgs_timeout");
        } catch (RuntimeException e) {
            // 尽力
        }
        if (!controller.isActive()) stopSelf();
    }

    private static ThreadFactory daemon(final String name) {
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, name);
                t.setDaemon(true);
                return t;
            }
        };
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (LabProtocol.ACTION_START.equals(action)) {
            onStart(intent);
        } else if (LabProtocol.ACTION_STOP.equals(action)) {
            controller.requestEnd(LabSession.EndReason.USER_OFF, "notif");
            if (!controller.isActive()) stopSelf();
        } else if (!controller.isActive()) {
            stopSelf();   // 系统重建 / 没有 action：什么都不做，不复活
        }
        return START_NOT_STICKY;
    }

    private void onStart(Intent intent) {
        // startForegroundService 之后 5 秒内必须 startForeground：这是第一件事
        try {
            Notification n = notifier.buildSession(startingInfo());
            if (Build.VERSION.SDK_INT >= 34) startForeground(LabProtocol.NOTIF_SESSION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(LabProtocol.NOTIF_SESSION, n);
        } catch (Throwable t) {
            controller.noteStartFailure("fgs_failed");
            notifier.postEnded("fgs_failed", t.getClass().getSimpleName());
            if (!controller.isActive()) stopSelf();
            return;
        }
        int minutes = intent.getIntExtra(LabProtocol.EXTRA_MINUTES, 0);
        String[] t = intent.getStringArrayExtra(LabProtocol.EXTRA_TIERS);
        Set<String> tiers = new LinkedHashSet<String>();
        if (t != null) for (String x : t) if (x != null) tiers.add(x);
        boolean ramp = intent.getBooleanExtra(LabProtocol.EXTRA_RAMP, false);
        settingsCache = admin.settings();
        controller.refreshSecrets();
        controller.begin(minutes, tiers, ramp);
    }

    private SessionInfo startingInfo() {
        SessionInfo.Builder b = new SessionInfo.Builder();
        b.phase = SessionInfo.Phase.STARTING;
        return b.build();
    }

    @Override
    public void onDestroy() {
        try {
            if (controller != null && controller.isActive()) controller.requestEnd(LabSession.EndReason.ERROR, "destroy");
        } catch (RuntimeException e) {
            // 尽力而为
        }
        if (misc != null) misc.shutdownNow();
        if (timer != null) timer.shutdownNow();
        if (uiThread != null) uiThread.quitSafely();
        releaseSessionLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return uiMessenger.getBinder();
    }

    // ---------------------------------------------------------------- 外壳能力（给 SessionController）

    private final class AndroidEnv implements SessionController.Env {
        @Override
        public int sdk() {
            return Build.VERSION.SDK_INT;
        }

        @Override
        public int batteryPct() {
            return probe.batteryPct();
        }

        @Override
        public boolean charging() {
            return probe.charging();
        }

        @Override
        public int thermalStatus() {
            return probe.thermalStatus();
        }

        @Override
        public boolean notificationsOk() {
            return probe.notificationsOk();
        }

        @Override
        public void acquireWake(long timeoutMs) {
            synchronized (LabService.this) {
                releaseSessionLock();
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                sessionLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vmbench:lab-session");
                sessionLock.setReferenceCounted(false);
                sessionLock.acquire(timeoutMs);   // 带超时：忘了释放也会自己放掉
            }
        }

        @Override
        public void releaseWake() {
            releaseSessionLock();
        }

        @Override
        public LabHold execHold() {
            return new WakeLockHold(LabService.this, "vmbench:lab-exec", 15 * 60_000L);
        }

        @Override
        public void publish(SessionInfo info) {
            long now = clock.elapsedMs();
            boolean live = info.phase == SessionInfo.Phase.ON || info.phase == SessionInfo.Phase.ENDING || info.phase == SessionInfo.Phase.STARTING;
            if (live) notifier.update(info, info.phase != SessionInfo.Phase.ON, now);
            pushState(info);
        }

        @Override
        public void finished(final String endCode) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (Build.VERSION.SDK_INT >= 24) stopForeground(Service.STOP_FOREGROUND_REMOVE);
                        else stopForeground(true);
                    } catch (RuntimeException e) {
                        // 没在前台
                    }
                    notifier.postEnded(endCode, "");
                    stopSelf();
                }
            });
        }

        @Override
        public Runnable schedule(long delayMs, Runnable r) {
            final ScheduledFuture<?> f = timer.schedule(r, delayMs, TimeUnit.MILLISECONDS);
            return new Runnable() {
                @Override
                public void run() {
                    f.cancel(false);
                }
            };
        }

        @Override
        public void hardKill() {
            Process.killProcess(Process.myPid());
        }

        @Override
        public int pid() {
            return Process.myPid();
        }
    }

    private synchronized void releaseSessionLock() {
        try {
            if (sessionLock != null && sessionLock.isHeld()) sessionLock.release();
        } catch (RuntimeException e) {
            // 已经超时释放
        }
        sessionLock = null;
    }

    // ---------------------------------------------------------------- 界面控制（Messenger）

    private void pushState(SessionInfo info) {
        if (clients.isEmpty()) return;
        for (Messenger c : clients) sendTo(c, LabProtocol.L_STATE, stateBundle(info));
    }

    private Bundle stateBundle(SessionInfo info) {
        Bundle b = LabWire.sessionInfo(info);
        UiWire.putSettings(b, settingsCache);
        return b;
    }

    private void sendTo(Messenger to, int what, Bundle data) {
        if (to == null) return;
        Message m = Message.obtain(null, what);
        m.setData(data);
        try {
            to.send(m);
        } catch (RemoteException | RuntimeException e) {
            clients.remove(to);
        }
    }

    private void reply(Messenger to, int req, Bundle data, String error) {
        data.putInt(LabProtocol.K_REQ, req);
        if (error != null) data.putString(LabProtocol.K_ERR, error);
        sendTo(to, LabProtocol.L_REPLY, data);
    }

    private void onUiMessage(final Message m) {
        // 纵深防御：服务 exported=false（同 UID 才绑得上），这里再认一次调用方 UID
        if (m.sendingUid != Process.myUid()) return;
        // Message 在 handleMessage 返回后会被回收（what 清零），异步部分只能用这里拷下来的值。
        final int what = m.what;
        final Messenger from = m.replyTo;
        final Bundle b = m.getData() == null ? new Bundle() : new Bundle(m.getData());
        final int req = b.getInt(LabProtocol.K_REQ, 0);
        try {
            switch (what) {
                case LabProtocol.U_REGISTER:
                    if (from != null && !clients.contains(from)) clients.add(from);
                    controller.recoverFromDeath();
                    controller.refreshSecrets();
                    sendTo(from, LabProtocol.L_STATE, stateBundle(controller.info()));
                    break;
                case LabProtocol.U_UNREGISTER:
                    clients.remove(from);
                    break;
                case LabProtocol.U_STOP:
                    controller.requestEnd(LabSession.EndReason.USER_OFF, "ui");
                    break;
                case LabProtocol.U_GET_STATE:
                    controller.recoverFromDeath();
                    controller.refreshSecrets();
                    sendTo(from, LabProtocol.L_STATE, stateBundle(controller.info()));
                    break;
                default:
                    misc.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                onMiscMessage(what, from, req, b);
                            } catch (RuntimeException e) {
                                reply(from, req, new Bundle(), "internal");
                            }
                        }
                    });
            }
        } catch (RuntimeException e) {
            reply(from, req, new Bundle(), "internal");
        }
    }

    /** 会联网 / 读写文件的请求：在 lab-misc 单线程里串行执行。 */
    private void onMiscMessage(int what, Messenger from, int req, Bundle b) {
        Bundle out = new Bundle();
        String err = null;
        switch (what) {
            case LabProtocol.U_SET_TOKEN: {
                LabAdmin.R<String> r = admin.saveToken(b.getString(UiWire.K_TOKEN));
                err = r.error;
                if (err == null) out.putString(UiWire.V, r.value);
                afterSecrets();
                break;
            }
            case LabProtocol.U_CLEAR_TOKEN:
                err = admin.clearToken().error;
                afterSecrets();
                break;
            case LabProtocol.U_GEN_KEY: {
                LabAdmin.R<String> r = admin.generateKey();
                err = r.error;
                if (err == null) out.putString(UiWire.V, r.value);
                settingsCache = admin.settings();
                afterSecrets();
                break;
            }
            case LabProtocol.U_CLEAR_KEY:
                err = admin.clearKey().error;
                settingsCache = admin.settings();
                afterSecrets();
                break;
            case LabProtocol.U_RESET_ALL:
                err = admin.resetAll().error;
                settingsCache = admin.settings();
                afterSecrets();
                break;
            case LabProtocol.U_SET_SETTINGS: {
                LabSettings s = UiWire.settings(b);
                if (s == null) {
                    err = "bad_settings";
                } else {
                    err = admin.saveSettings(s).error;
                    settingsCache = admin.settings();
                    afterSecrets();
                }
                break;
            }
            case LabProtocol.U_PREFLIGHT:
                UiWire.putReport(out, admin.preflight());
                break;
            case LabProtocol.U_TEST_CONN:
                UiWire.putReport(out, admin.testConnection());
                break;
            case LabProtocol.U_SELF_CHECK: {
                LabAdmin.R<String> r = admin.selfCheck();
                err = r.error;
                if (err == null) out.putString(UiWire.V, r.value);
                break;
            }
            case LabProtocol.U_HISTORY:
                UiWire.putHistory(out, admin.history(b.getInt(UiWire.K_N, 20)));
                break;
            case LabProtocol.U_CLEAR_HISTORY:
                admin.clearHistory();
                break;
            default:
                err = "unknown";
        }
        reply(from, req, out, err);
    }

    private void afterSecrets() {
        controller.refreshSecrets();
        pushState(controller.info());
    }
}
