package com.xycs.vmbench.labapp;

import android.content.Context;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * 界面 -> :lab 的唯一 API（S 的 labapp.client.LabClient 实现；U 只依赖这个接口）。
 * 回调都在主线程；errorCode==null 表示成功，否则是 ASCII 码（界面自己翻成中文）。
 */
public interface LabControl {
  interface Callback<T> {
    void done(T value, String errorCode);
  }

  interface Listener {
    void onState(SessionInfo s);
  }

  /** 一项检查：name 是 ASCII 键（token_format / repo_private / name_match / token_scope / notifications / battery ...），code 是失败原因码（ok 时为 ""）。 */
  final class Check {
    public final String name;
    public final boolean ok;
    public final String code;

    public Check(String name, boolean ok, String code) {
      this.name = name;
      this.ok = ok;
      this.code = code == null ? "" : code;
    }
  }

  final class TestReport {
    public final List<Check> checks;

    public TestReport(List<Check> checks) {
      this.checks = Collections.unmodifiableList(new ArrayList<Check>(checks));
    }

    public boolean allOk() {
      for (Check c : checks) if (!c.ok) return false;
      return true;
    }
  }

  final class HistoryRow {
    public final long wallSec;
    public final String session, action, state, code;
    public final int ms;
    public final String first;

    public HistoryRow(long wallSec, String session, String action, String state, String code, int ms, String first) {
      this.wallSec = wallSec;
      this.session = session;
      this.action = action;
      this.state = state;
      this.code = code;
      this.ms = ms;
      this.first = first == null ? "" : first;
    }
  }

  /** 绑 LabService（BIND_AUTO_CREATE，不起前台服务）；幂等、可重复。已经在 {@link #watch} 时升级成正式连接。 */
  void connect(Context app);

  /**
   * 旁观：只在 :lab 本来就在跑（会话开着）时才连上，不会把它拉起来、不建通知渠道、不碰密钥库。
   * 开发者选项里的入口用它，只为在会话开着时显示「立即关闭」。幂等；已经是正式连接时什么也不做。
   */
  void watch(Context app);

  void disconnect();

  void addListener(Listener l);

  void removeListener(Listener l);

  /** 最近一次推送；未连上时是 off() 且 engineLinked=false */
  SessionInfo state();

  /** 本地缓存 */
  LabSettings settings();

  void saveSettings(LabSettings s, Callback<Void> cb);

  /** 先在 :lab 里做开启前检查（不起前台服务）：返回检查清单，全部 ok 才可调 start */
  void preflight(Callback<TestReport> cb);

  /** UI 点「开启」：先以前台服务方式启动 :lab 的服务（ACTION_START），它进入前台之后才开始检查/起会话；失败原因经 state().endReason / lastError 回来。minutes 取 15/30/60。 */
  void start(int minutes, Set<String> tiers, boolean rampOk, Callback<Void> cb);

  /** 关闭：所有来源（UI/通知/安全监控）最终都进 LabService.requestEnd */
  void stop();

  /** 成功值 = 末 4 位；码：bad_prefix / bad_format / store_failed */
  void saveToken(String token, Callback<String> cb);

  void clearToken(Callback<Void> cb);

  /** 成功值 = K（43 字符 base64url），只此一次；同时 kid 递增并保存 */
  void generateKey(Callback<String> cb);

  void clearKey(Callback<Void> cb);

  /** 重置全部：删令牌、K、加密文件和密钥库里的包装密钥，kid 回到 k1（密钥库坏了读不出来时的出路）。会话开着时码 session_active。 */
  void resetAll(Callback<Void> cb);

  /** GET repo(私有/名字)、/user/repos 数量（过宽提示）、速率头 */
  void testConnection(Callback<TestReport> cb);

  /** Keystore 加密->解密往返；成功值 "ok" */
  void selfCheck(Callback<String> cb);

  void history(int n, Callback<List<HistoryRow>> cb);

  void clearHistory(Callback<Void> cb);
}
