package com.xycs.vmbench.lab;

import java.security.SecureRandom;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Random;
import java.util.Set;

/**
 * 一次实验室会话的状态机（纯 Java，时钟可注入）。
 *
 * - 上限 60 分钟写死（{@link #MAX_SESSION_MS}），UI 只能选 15/30/60；用单调时钟计时，改手机墙钟延不了会话；
 * - 不能续期：想继续只能结束后重开，重开换新 session id；
 * - 档位在 start 时定下，之后不可升；T0 永远包含；TR（root）最多 15 分钟，过了自动失效，会话本身继续；
 * - 单次会话最多处理 100 条命令，重型（T2）动作累计最多 20 分钟；
 * - 没有「远程开启/延长」的入口：start 只能由本地用户的 UI 调用。
 * 测试里可以用带 maxSessionMs 的构造函数把 60 分钟缩成几秒（不能比 60 分钟更长）。
 */
public final class LabSession {
    public enum State { OFF, ON, ENDED }

    public enum EndReason {
        USER_OFF("user_off"), EXPIRED("expired"), REMOTE("remote"), TOKEN_INVALID("token_invalid"),
        RATE_LIMITED("rate_limited"), REPO_GONE("repo_gone"), LOW_BATTERY("low_battery"), THERMAL("thermal"),
        ENGINE_STUCK("engine_stuck"), PROCESS_DIED("process_died"), WRITE_BLOCKED("write_blocked"), ERROR("error");

        public final String code;

        EndReason(String code) {
            this.code = code;
        }
    }

    /** 生成会话 id（s- + 6 个小写十六进制）的来源，测试里可以注入固定序列。 */
    public interface IdSource {
        String next();
    }

    public static final long MAX_SESSION_MS = 60L * 60 * 1000;
    public static final long ROOT_MAX_MS = 15L * 60 * 1000;
    public static final int MAX_COMMANDS = 100;
    public static final long MAX_HEAVY_MS = 20L * 60 * 1000;

    private final LabClock clock;
    private final IdSource ids;
    private final long maxSessionMs;
    private final long rootMaxMs;

    private State state = State.OFF;
    private EndReason endReason;
    private String id;
    private Set<String> tiers = Collections.emptySet();
    private long durationMs;
    private long startElapsedMs;
    private long startWallSec;
    private int commands;
    private long heavyMs;

    public LabSession(LabClock clock, IdSource ids) {
        this(clock, ids, MAX_SESSION_MS, ROOT_MAX_MS);
    }

    public LabSession(LabClock clock, IdSource ids, long maxSessionMs, long rootMaxMs) {
        if (maxSessionMs <= 0 || maxSessionMs > MAX_SESSION_MS) throw new IllegalArgumentException("会话上限不能超过 60 分钟");
        if (rootMaxMs <= 0 || rootMaxMs > ROOT_MAX_MS) throw new IllegalArgumentException("root 档上限不能超过 15 分钟");
        this.clock = clock;
        this.ids = ids;
        this.maxSessionMs = maxSessionMs;
        this.rootMaxMs = rootMaxMs;
    }

    public static IdSource randomIds() {
        final Random r = new SecureRandom();
        return new IdSource() {
            @Override
            public String next() {
                return String.format("s-%06x", r.nextInt(1 << 24));
            }
        };
    }

    /**
     * 开启会话。minutes 只能是 15/30/60；tiers 里 T0 自动包含，未知档位报错。
     * 已在运行且没到期时报 IllegalStateException（不能续期）。返回新的 session id（和上一个不同）。
     */
    public synchronized String start(int minutes, Set<String> wanted) {
        refresh();
        if (state == State.ON) throw new IllegalStateException("会话已在运行，不能续期；先结束再重开");
        if (minutes != 15 && minutes != 30 && minutes != 60) throw new IllegalArgumentException("时长只能是 15/30/60 分钟");
        Set<String> t = new LinkedHashSet<String>();
        t.add(ActionRegistry.T0);
        for (String x : wanted) {
            if (!ActionRegistry.TIERS.contains(x)) throw new IllegalArgumentException("未知档位: " + x);
            t.add(x);
        }
        String nid = ids.next();
        for (int i = 0; nid.equals(id) && i < 16; i++) nid = ids.next();
        if (nid.equals(id)) throw new IllegalStateException("无法生成新的会话 id");
        id = nid;
        tiers = Collections.unmodifiableSet(t);
        durationMs = Math.min(minutes * 60L * 1000L, maxSessionMs);
        startElapsedMs = clock.elapsedMs();
        startWallSec = clock.wallSec();
        commands = 0;
        heavyMs = 0;
        endReason = null;
        state = State.ON;
        return id;
    }

    private void refresh() {
        if (state == State.ON && clock.elapsedMs() - startElapsedMs >= durationMs) {
            state = State.ENDED;
            endReason = EndReason.EXPIRED;
        }
    }

    /** 结束会话（幂等，第一个原因算数）。返回这次调用是否真的结束了它。 */
    public synchronized boolean end(EndReason why) {
        refresh();
        if (state != State.ON) return false;
        state = State.ENDED;
        endReason = why;
        return true;
    }

    public synchronized boolean isActive() {
        refresh();
        return state == State.ON;
    }

    public synchronized State state() {
        refresh();
        return state;
    }

    public synchronized EndReason endReason() {
        refresh();
        return endReason;
    }

    /** 当前（或最近一次）会话的 id；从没开过为 null。 */
    public synchronized String id() {
        return id;
    }

    public synchronized Set<String> tiers() {
        return tiers;
    }

    public synchronized long remainingMs() {
        refresh();
        if (state != State.ON) return 0;
        return Math.max(0, durationMs - (clock.elapsedMs() - startElapsedMs));
    }

    /** 会话到期的墙钟秒（向上取整，对命令的 expires 上限判断宽松不到 1 秒）。 */
    public synchronized long expiresAtWallSec() {
        return clock.wallSec() + (remainingMs() + 999) / 1000;
    }

    public synchronized long startWallSec() {
        return startWallSec;
    }

    public synchronized long durationMs() {
        return durationMs;
    }

    /** 档位当前是否可用：会话开着、勾过，且 TR 没超过 15 分钟。 */
    public synchronized boolean tierEnabled(String tier) {
        refresh();
        if (state != State.ON || !tiers.contains(tier)) return false;
        if (ActionRegistry.TR.equals(tier)) return clock.elapsedMs() - startElapsedMs < Math.min(rootMaxMs, durationMs);
        return true;
    }

    /** 记一条处理中的命令；超过单次会话上限返回 false。 */
    public synchronized boolean countCommand() {
        if (commands >= MAX_COMMANDS) return false;
        commands++;
        return true;
    }

    public synchronized int commandsCounted() {
        return commands;
    }

    public synchronized void addHeavyMs(long ms) {
        if (ms > 0) heavyMs += ms;
    }

    public synchronized boolean heavyExhausted() {
        return heavyMs >= MAX_HEAVY_MS;
    }
}
