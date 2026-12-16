package com.xycs.vmbench.labapp;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** 一次远程测试会话的只读快照（:lab 推给界面）。纯 Java 不可变。 */
public final class SessionInfo {
  public enum Phase { OFF, STARTING, ON, ENDING }

  public final Phase phase;
  /** "" 当 OFF */
  public final String sessionId;
  /** 本次勾选的档位（含 T0） */
  public final Set<String> tiers;
  /** 本次是否允许 gpu.g0b ramp=true */
  public final boolean rampOk;
  public final long remainingMs, durationMs;
  /** 最近一次结束的 LabSession.EndReason.code，或 "process_died"，没有则 "" */
  public final String endReason;
  /** "" 表示空闲 */
  public final String currentAction;
  public final int queued, handled, badCmds, pendingWrites;
  /** 纯 ASCII 码，如 "rate_limited" */
  public final String lastError;
  /** :lab 与主进程的 Messenger 通着（最近 STATE_STALE_MS 内收到过 S_STATE） */
  public final boolean engineLinked;
  public final boolean tokenSet, keySet;
  public final String tokenLast4, kid;
  /** 权限 + 总开关 + 渠道未屏蔽 */
  public final boolean notificationsOk;

  /** 可变的构造器（给 S 和 LabWire 用）；默认值就是「关着」。 */
  public static final class Builder {
    public Phase phase = Phase.OFF;
    public String sessionId = "";
    public Set<String> tiers = Collections.emptySet();
    public boolean rampOk;
    public long remainingMs, durationMs;
    public String endReason = "", currentAction = "", lastError = "", tokenLast4 = "", kid = "";
    public int queued, handled, badCmds, pendingWrites;
    public boolean engineLinked, tokenSet, keySet, notificationsOk;

    public SessionInfo build() {
      return new SessionInfo(this);
    }
  }

  private SessionInfo(Builder b) {
    this.phase = b.phase == null ? Phase.OFF : b.phase;
    this.sessionId = nz(b.sessionId);
    this.tiers = Collections.unmodifiableSet(new LinkedHashSet<String>(b.tiers == null ? Collections.<String>emptySet() : b.tiers));
    this.rampOk = b.rampOk;
    this.remainingMs = Math.max(0, b.remainingMs);
    this.durationMs = Math.max(0, b.durationMs);
    this.endReason = nz(b.endReason);
    this.currentAction = nz(b.currentAction);
    this.queued = b.queued;
    this.handled = b.handled;
    this.badCmds = b.badCmds;
    this.pendingWrites = b.pendingWrites;
    this.lastError = nz(b.lastError);
    this.engineLinked = b.engineLinked;
    this.tokenSet = b.tokenSet;
    this.keySet = b.keySet;
    this.tokenLast4 = nz(b.tokenLast4);
    this.kid = nz(b.kid);
    this.notificationsOk = b.notificationsOk;
  }

  private static String nz(String s) {
    return s == null ? "" : s;
  }

  /** 关着、什么都没配置、没连上引擎。 */
  public static SessionInfo off() {
    return new Builder().build();
  }

  public static SessionInfo off(boolean tokenSet, boolean keySet, String tokenLast4, String kid, boolean notificationsOk, boolean engineLinked) {
    Builder b = new Builder();
    b.tokenSet = tokenSet;
    b.keySet = keySet;
    b.tokenLast4 = tokenLast4;
    b.kid = kid;
    b.notificationsOk = notificationsOk;
    b.engineLinked = engineLinked;
    return b.build();
  }

  public boolean isOn() {
    return phase == Phase.ON;
  }

  @Override
  public String toString() {
    // 不含令牌末位：日志里只留阶段和会话 id
    return "SessionInfo{" + phase + "," + sessionId + ",tiers=" + tiers + ",remain=" + remainingMs + ",end=" + endReason + "}";
  }
}
