package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.lab.FileReplayLedger;
import com.xycs.vmbench.lab.GithubApi;
import com.xycs.vmbench.lab.GithubChannel;
import com.xycs.vmbench.lab.LabClock;
import com.xycs.vmbench.lab.LabHold;
import com.xycs.vmbench.lab.LabLog;
import com.xycs.vmbench.lab.LabRunner;
import com.xycs.vmbench.lab.LabSession;
import com.xycs.vmbench.lab.LabSleeper;
import com.xycs.vmbench.lab.Redactor;
import com.xycs.vmbench.labapp.LabSettings;
import java.io.File;
import java.util.Set;

/**
 * 真实的 {@link Loop}：把令牌、仓库、K、账本、会话、引擎连接接成一个核心 LabRunner。
 * 构造本身不联网、不读写文件之外的东西；令牌格式不对抛 IllegalArgumentException（消息固定，不含令牌）。
 */
public final class RunnerLoop implements Loop {
    private final LabSession session;
    private final LabRunner runner;

    public RunnerLoop(LabSettings s, String token, byte[] key, File ledgerFile, LabClock clock, LabSleeper sleeper,
            EngineLink link, LabHold hold, LabLog log, Redactor redactor) {
        GithubApi api;
        try {
            api = new GithubApi(token);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("bad_token");
        }
        GithubChannel ch = new GithubChannel(api, s.owner, s.repo, s.cmdBranch, s.resBranch, sleeper, log);
        this.session = new LabSession(clock, LabSession.randomIds());
        LabRunner.Options o = new LabRunner.Options();
        o.hold = hold;
        o.log = log;
        o.redactor = redactor;
        this.runner = new LabRunner(s.kid, key, clock, session, new FileReplayLedger(ledgerFile, clock.wallSec()), ch, link, o);
    }

    @Override
    public String start(int minutes, Set<String> tiers) {
        return runner.start(minutes, tiers);
    }

    @Override
    public void runUntilFinished(LabSleeper sleeper) throws InterruptedException {
        runner.runUntilFinished(sleeper);
    }

    @Override
    public void endNow(LabSession.EndReason why) {
        session.end(why);
        runner.executor().cancelAll("session_end");
    }

    @Override
    public boolean isFinished() {
        return runner.isFinished();
    }

    @Override
    public void close() {
        runner.close();
    }

    @Override
    public LabSession session() {
        return session;
    }

    @Override
    public int pendingWrites() {
        return runner.pendingWrites();
    }

    @Override
    public int queued() {
        return runner.executor().queued();
    }

    @Override
    public String lastError() {
        return runner.lastError();
    }
}
