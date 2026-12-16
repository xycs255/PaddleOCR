package com.xycs.vmbench.labapp.proc;

import com.xycs.vmbench.lab.EngineLink;
import com.xycs.vmbench.labapp.LabWire;

/**
 * :lab 与主进程引擎服务之间的连接：既是核心要的 {@link EngineLink}，又带连接生命周期。
 * 真实现是 {@link MessengerEngineLink}；SessionController 的测试里换成假的。
 */
public interface EngineConn extends EngineLink {
    /** 绑定主进程的引擎服务并最多等 waitMs（等不到也不抛异常）。返回是否已连上。 */
    boolean connect(long waitMs) throws InterruptedException;

    /** 告诉主进程「会话开始」（会话 id、档位、开关）；重连后会自动再发一次。 */
    void hello(LabWire.Hello h);

    /** 告诉主进程「会话结束」：取消在跑的、还原、关由实验室起的虚拟机。可重复调用。 */
    void sessionEnd(String reason);

    void disconnect();

    /** 已连上、且最近 STATE_STALE_MS 内收到过引擎状态。 */
    boolean isLinked();
}
