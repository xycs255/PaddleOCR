package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.LabSession;
import com.xycs.vmbench.lab.LabSleeper;
import java.util.Set;

/** 核心 LabRunner 的窄适配器（SessionController 只认它，测试里换成假的）。 */
public interface Loop {
    /** 开始会话：返回 null=成功，否则核心的原因码（not_private / name_mismatch / unauthorized / rate_limited / ...）。 */
    String start(int minutes, Set<String> tiers);

    /** 阻塞到会话结束且收尾（最终 status、待写结果）做完；只能在一条线程里调。 */
    void runUntilFinished(LabSleeper sleeper) throws InterruptedException;

    /** 立刻结束会话（原因由调用方给）并取消在跑 / 排队的动作。幂等。 */
    void endNow(LabSession.EndReason why);

    boolean isFinished();

    /** 关闭执行器线程。 */
    void close();

    LabSession session();

    int pendingWrites();

    int queued();

    String lastError();
}
