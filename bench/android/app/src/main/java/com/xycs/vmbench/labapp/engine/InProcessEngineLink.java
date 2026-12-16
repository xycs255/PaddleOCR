package com.xycs.vmbench.labapp.engine;

import android.content.Context;
import com.xycs.vmbench.lab.EngineDiedException;
import com.xycs.vmbench.lab.EngineLink;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本机试跑用的 EngineLink：和远程命令走同一段 LabBridge，只是不经 Messenger（主进程里直接调）。
 * lab.ping 在这里就地答（远程时它在 :lab 里答，不进引擎）。
 */
public final class InProcessEngineLink implements EngineLink {
  private final Context app;
  private final LabBridge bridge;
  private final Map<String, Cancel> inFlight = new ConcurrentHashMap<String, Cancel>();

  public InProcessEngineLink(Context app) {
    this(app, LabBridge.get(app.getApplicationContext()));
  }

  InProcessEngineLink(Context app, LabBridge bridge) {
    this.app = app.getApplicationContext();
    this.bridge = bridge;
  }

  @Override
  public Result run(Request req, Cancel cancel) throws EngineDiedException, InterruptedException {
    if ("lab.ping".equals(req.action)) {
      java.util.Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
      m.put("pong", Integer.valueOf(1));
      return Result.done(m, null);
    }
    boolean ramp = req.params.has("ramp") && req.params.getBool("ramp");
    inFlight.put(req.id, cancel);
    try {
      return bridge.run(req.id, req.spec, req.params, LabBridge.Origin.local(ramp), cancel);
    } finally {
      inFlight.remove(req.id);
    }
  }

  @Override
  public void cancel(String id) {
    Cancel c = inFlight.get(id);
    if (c != null) c.request("user");
  }

  @Override
  public boolean foreground() {
    return LabFg.isForeground(app);
  }

  @Override
  public String mutexBusy(String group) {
    return bridge.busyGroup(group);
  }

  @Override
  public Device device() {
    return null;
  }
}
