package com.xycs.vmbench;

import java.util.Map;

/**
 * GpuVerdict（GPU 直通 G0A 探路的判决）的测试：普通 main 程序，不用 JUnit，不用 Android。数据全是编的。
 *
 * <pre>
 * cd bench/android
 * javac -encoding UTF-8 -d /tmp/gpuverdict app/src/main/java/com/xycs/vmbench/GpuVerdict.java tools/GpuVerdictTest.java
 * java -cp /tmp/gpuverdict com.xycs.vmbench.GpuVerdictTest
 * </pre>
 */
public final class GpuVerdictTest {
  static int pass, fail;

  static void ok(boolean cond, String what) {
    if (cond) {
      pass++;
    } else {
      fail++;
      System.out.println("  失败：" + what);
    }
  }

  /** 编的假数据（全是编的），去掉最后的 done 行 */
  static final String[] BASE = {
    "G0 PASS env.page page=4096 kernel=6.1.99-fake arch=aarch64 selinux=u:r:untrusted_app:s0 seccomp=2 maps_max=65530 nofile=32768/32768 memtotal_kb=15900000 va_256g=ok va_64t=ok",
    "G0 PASS kgsl.open rdev=506:0 mode=0666",
    "G0 INFO kgsl.prop.device_info ok=1 size=40 chip_id=0x44050001 gpu_id=830 gmem_kb=3072",
    "G0 INFO kgsl.prop.gpu_model ok=1 size=32 model=Adreno_FAKE",
    "G0 INFO kgsl.prop.ubwc_mode ok=1 size=4 val=5",
    "G0 INFO kgsl.prop.vk_device_id err=EINVAL",
    "G0 PASS kgsl.prop devinfo=ok model=ok",
    "G0 INFO kgsl.xperm.1 GPUMEM_FREE_ID=EINVAL GPUOBJ_FREE=EINVAL GPUOBJ_INFO=EINVAL",
    "G0 INFO kgsl.xperm.2 PERFCOUNTER_QUERY=EACCES DRAWCTXT_DESTROY=EINVAL",
    "G0 PASS kgsl.xperm denied=PERFCOUNTER_QUERY(optional) notty=none allowed=11",
    "G0 PASS kgsl.ctx flags=0x00100000 ctx_id=3",
    "G0 PASS kgsl.mem alloc=ok map=ok rw=ok id=7 size=4096 mmapsize=4096 gpuaddr=0x1ff00000 addr=0x1ff00000 svm_identity=1 in_window=1 hint_honored=0 remap_same_addr=EBUSY remap_any=EBUSY free=ok",
    "G0 PASS lib.core unreadable=none absent=none mapper=mapper.qti.so",
    "G0 INFO lib.inventory total=34 readable=33 unreadable=1 bytes=96000000 closure_depth=3 maps_given=21",
    "G0 INFO lib.file name=libfake_denied.so size=1234 rd=EACCES elf=0 exec=EACCES sum=0000000000000000 src=needed",
    "G0 INFO lib.props ro.hardware.egl=adreno ro.hardware.vulkan=adreno ro.board.platform=fake8 ro.opengles.version=196610",
    "G0 INFO sys.inventory path=/sys/class/kgsl/kgsl-3d0/gpu_model rd=ok txt=Adreno_FAKE",
    "G0 PASS egl.info egl=1.5 gl_version=OpenGL_ES_3.2 renderer=Adreno_(TM)_FAKE es32=1 maxtex=16384",
    "G0 PASS vk.info inst=1.3.275 dev=Adreno_(TM)_FAKE api=1.3.0 vendor=0x5143",
    "G0 INFO ahb.support rgba8888=CGO rgbx8888=CGO rgb565=CG- fp16=CGO rgb10a2=CGO ycbcr=C-- blob=C--",
    "G0 PASS ahb.alloc w=1264 h=2780 stride=1280 pitch_eq=0",
    "G0 PASS ahb.dmabuf fds=1 ints=13 magic=GB01 fd0_dmabuf=1 fd0_size=14000000 row_match=1 sync=ok",
    "G0 PASS ahb.roundtrip same_desc=1 same_id=1 content=1",
    "G0 PASS ahb.kgsl_import import=ok info=ok map=ok content=1 free=ok",
    "G0 INFO display.modes hz=60,120 cur=120 size=1264x2780",
    "G0 PASS jni.stage ms=1200",
    "G0 PASS exe.stage exit=0 ms=3000",
    "G0 done checks=24 pass=19 fail=0 skip=0",
  };

  static String join(String... extra) {
    StringBuilder b = new StringBuilder();
    for (String l : BASE) b.append(l).append('\n');
    for (String l : extra) b.append(l).append('\n');
    return b.toString();
  }

  /** 把以 prefix 开头的那行换成 repl（repl 为 null = 删掉） */
  static String swap(String prefix, String repl) {
    StringBuilder b = new StringBuilder();
    boolean hit = false;
    for (String l : BASE) {
      if (l.startsWith(prefix)) {
        hit = true;
        if (repl != null) b.append(repl).append('\n');
      } else {
        b.append(l).append('\n');
      }
    }
    if (!hit) throw new IllegalStateException("基准数据里没有 " + prefix);
    return b.toString();
  }

  static GpuVerdict.Decision dec(String text) {
    return GpuVerdict.decide(GpuVerdict.parse(text));
  }

  static void decisions() {
    GpuVerdict.Decision d = dec(join());
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE"), "全通过 → PASSTHROUGH_CANDIDATE，实际 " + d.gate);
    ok(d.routeH.equals("OK"), "全通过 routeH=OK，实际 " + d.routeH);
    ok(d.complete, "全通过是完整的");

    d = dec(swap("G0 PASS kgsl.open", "G0 FAIL kgsl.open err=EACCES stat=ok"));
    ok(d.gate.equals("NO_GO") && d.reason.contains("EACCES"), "kgsl.open EACCES → NO_GO，实际 " + d.gate + " " + d.reason);
    d = dec(swap("G0 PASS kgsl.open", "G0 FAIL kgsl.open err=ENOENT stat=ENOENT"));
    ok(d.gate.equals("NO_GO"), "kgsl.open ENOENT → NO_GO");
    d = dec(swap("G0 PASS kgsl.open", "G0 FAIL kgsl.open reason=timeout ms=3000"));
    ok(!d.gate.equals("NO_GO") && !d.complete, "kgsl.open 只是超时不能当 NO_GO，实际 " + d.gate);

    d = dec(swap("G0 PASS kgsl.xperm", "G0 FAIL kgsl.xperm denied=GPUOBJ_INFO notty=none allowed=10"));
    ok(d.gate.equals("NO_GO") && d.reason.contains("GPUOBJ_INFO"), "xperm denied=GPUOBJ_INFO → NO_GO，实际 " + d.gate + " " + d.reason);
    d = dec(swap("G0 PASS kgsl.xperm", "G0 PASS kgsl.xperm denied=PERFCOUNTER_QUERY(optional) notty=none allowed=12"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE"), "denied=PERFCOUNTER_QUERY(optional) 不 NO_GO，实际 " + d.gate);
    d = dec(swap("G0 PASS kgsl.xperm", "G0 PASS kgsl.xperm denied=PERFCOUNTER_QUERY(optional),GPUMEM_FREE_ID notty=none allowed=10"));
    ok(d.gate.equals("NO_GO"), "optional 和必需的一起被拒 → NO_GO");
    d = dec(swap("G0 PASS kgsl.xperm", "G0 PASS kgsl.xperm denied=none notty=TIMELINE_DESTROY allowed=12"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE"), "ENOTTY 不算被拒");

    d = dec(swap("G0 PASS lib.core", "G0 FAIL lib.core unreadable=libgsl.so absent=none mapper=mapper.qti.so"));
    ok(d.gate.equals("NO_GO") && d.reason.contains("libgsl.so"), "lib.core unreadable=libgsl.so → NO_GO，实际 " + d.gate + " " + d.reason);
    d = dec(swap("G0 PASS lib.core", "G0 PASS lib.core unreadable=none absent=libgsl.so mapper=none"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE"), "absent 不算 NO_GO，实际 " + d.gate);
    boolean warned = false;
    for (String w : d.warnings) if (w.contains("libgsl.so")) warned = true;
    ok(warned, "absent 要在 warnings 里提示");

    d = dec(swap("G0 PASS kgsl.mem", "G0 PASS kgsl.mem alloc=ok map=ok rw=ok id=7 size=4096 mmapsize=4096 free=ok\nG0 INFO kgsl.mem gpuaddr=0x1ff00000 addr=0x2000000000 svm_identity=0 in_window=1"));
    ok(d.gate.equals("GFXSTREAM_ONLY") && d.reason.contains("svm_identity"), "svm_identity=0 → GFXSTREAM_ONLY，实际 " + d.gate + " " + d.reason);
    d = dec(swap("G0 PASS kgsl.mem", "G0 PASS kgsl.mem alloc=ok map=ok rw=ok id=7 size=4096 mmapsize=4096 gpuaddr=0x0 svm_identity=na free=ok"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE") && !d.complete, "svm_identity=na → 不能判 GFXSTREAM_ONLY，只标不完整，实际 " + d.gate + " complete=" + d.complete);
    d = dec(swap("G0 PASS kgsl.mem", "G0 PASS kgsl.mem alloc=ok map=ok rw=ok id=7 size=4096 mmapsize=4096 gpuaddr=0x0 svm_identity=0 free=ok"));
    ok(!d.gate.equals("GFXSTREAM_ONLY"), "gpuaddr=0 时 svm_identity=0 不可信，不判 GFXSTREAM_ONLY，实际 " + d.gate);
    d = dec(swap("G0 PASS kgsl.mem", "G0 PASS kgsl.mem alloc=ok map=ok rw=ok id=7 size=4096 mmapsize=4096 cpumap_kept=0 svm_identity=unsupp free=ok"));
    ok(d.gate.equals("GFXSTREAM_ONLY") && d.reason.contains("svm_unsupported"), "内核清掉 USE_CPU_MAP → GFXSTREAM_ONLY，实际 " + d.gate + " " + d.reason);
    d = dec(swap("G0 PASS kgsl.mem", "G0 FAIL kgsl.mem stage=map alloc=ok map=EINVAL id=7 svm_identity=0"));
    ok(d.gate.equals("GFXSTREAM_ONLY") && d.reason.contains("map"), "mmap 失败（带 svm_identity=0）→ GFXSTREAM_ONLY 且原因是 mmap，实际 " + d.reason);
    d = dec(swap("G0 PASS kgsl.mem", "G0 FAIL kgsl.mem stage=alloc alloc=EACCES"));
    ok(d.gate.equals("NO_GO") && d.reason.contains("EACCES"), "alloc=EACCES → NO_GO，实际 " + d.gate);
    d = dec(swap("G0 PASS kgsl.mem", "G0 FAIL kgsl.mem stage=alloc alloc=ENOMEM"));
    ok(d.gate.equals("GFXSTREAM_ONLY"), "alloc=ENOMEM → GFXSTREAM_ONLY，实际 " + d.gate);

    d = dec(swap("G0 PASS kgsl.ctx", "G0 FAIL kgsl.ctx err=EPERM flags=0x00100000"));
    ok(d.gate.equals("NO_GO"), "ctx EPERM → NO_GO");
    d = dec(swap("G0 PASS kgsl.ctx", "G0 FAIL kgsl.ctx err=EINVAL flags=0x00100000"));
    ok(d.gate.equals("GFXSTREAM_ONLY") && d.reason.equals("kgsl.ctx_EINVAL"), "ctx EINVAL（非权限）→ GFXSTREAM_ONLY，实际 " + d.gate + " " + d.reason);
    d = dec(swap("G0 PASS kgsl.ctx", "G0 FAIL kgsl.ctx reason=timeout ms=4000"));
    ok(d.gate.equals("UNKNOWN") && !d.complete, "ctx 超时 → UNKNOWN 且不完整，实际 " + d.gate);
    d = dec(swap("G0 PASS kgsl.ctx", "G0 SKIP kgsl.ctx reason=prior_hang"));
    ok(d.gate.equals("UNKNOWN") && d.reason.equals("no_evidence_kgsl.ctx"), "ctx SKIP prior_hang → UNKNOWN，实际 " + d.gate + " " + d.reason);
    d = dec(swap("G0 PASS kgsl.ctx", "G0 FAIL kgsl.ctx flags=0x00100000 ctx_id=3 destroy=EINVAL"));
    ok(d.gate.equals("GFXSTREAM_ONLY"), "ctx destroy 失败 → GFXSTREAM_ONLY，实际 " + d.gate);
    d = dec(swap("G0 PASS kgsl.prop ", "G0 FAIL kgsl.prop devinfo=ok model=EINVAL"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE"), "GPU_MODEL 读不到只是警告，实际 " + d.gate);
    d = dec(swap("G0 PASS env.page", "G0 FAIL env.page exit=1"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE") && !d.complete && !d.reasonZh.contains("4 KB"), "env.page exit=1 不是页大小错，实际 " + d.gate + " " + d.reason);
    d = dec(swap("G0 PASS kgsl.open", "G0 FAIL kgsl.open reason=timeout ms=3000").replace("G0 PASS kgsl.prop devinfo=ok model=ok", "G0 SKIP kgsl.prop reason=prior_hang"));
    ok(d.gate.equals("UNKNOWN") && !d.complete, "kgsl.open 超时 → UNKNOWN，实际 " + d.gate);
    d = dec(swap("G0 PASS lib.core", "G0 SKIP lib.core reason=not_found egl=0 gles=0 vulkan=0 mapper_ok=0 mapper=none absent=libEGL_adreno.so"));
    ok(d.gate.equals("UNKNOWN") && !d.complete, "lib.core 一个都没找到 → UNKNOWN，实际 " + d.gate);
    d = dec(swap("G0 PASS kgsl.prop ", "G0 FAIL kgsl.prop devinfo=EINVAL model=ok"));
    ok(d.gate.equals("NO_GO"), "devinfo 读不到 → NO_GO");
    d = dec(swap("G0 PASS env.page", "G0 FAIL env.page page=16384"));
    ok(d.gate.equals("NO_GO"), "页大小 16384 → NO_GO");
  }

  static void route() {
    GpuVerdict.Decision d = dec(swap("G0 PASS ahb.dmabuf", "G0 FAIL ahb.dmabuf fds=1 row_match=0"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE") && d.routeH.equals("OK"), "dmabuf 内容对不上不能否决 routeH（import 成功就是 OK），实际 " + d.gate + " " + d.routeH);
    d = dec(swap("G0 PASS ahb.kgsl_import", "G0 FAIL ahb.kgsl_import import=ok info=ok map=EINVAL content=0 free=ok size=14000000"));
    ok(d.routeH.equals("OK"), "import 成功但 CPU 映射失败 → routeH 仍 OK，实际 " + d.routeH);
    d = dec(swap("G0 PASS ahb.kgsl_import", "G0 FAIL ahb.kgsl_import stage=child signal=SIGSYS"));
    ok(d.routeH.equals("UNKNOWN"), "import 子进程 SIGSYS → UNKNOWN，实际 " + d.routeH);
    d = dec(swap("G0 PASS ahb.kgsl_import", "G0 FAIL ahb.kgsl_import stage=child reason=timeout got=0"));
    ok(d.routeH.equals("UNKNOWN"), "import 子进程超时 → UNKNOWN，实际 " + d.routeH);
    d = dec(swap("G0 PASS ahb.dmabuf", "G0 FAIL ahb.dmabuf stage=recv err=EAGAIN").replace("G0 PASS ahb.kgsl_import import=ok info=ok map=ok content=1 free=ok", "G0 SKIP ahb.kgsl_import reason=no_dmabuf"));
    ok(d.routeH.equals("UNKNOWN"), "dmabuf 收不到 → UNKNOWN，实际 " + d.routeH);
    d = dec(swap("G0 PASS ahb.kgsl_import", "G0 SKIP ahb.kgsl_import reason=no_dmabuf"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE") && d.routeH.equals("UNKNOWN"), "kgsl_import SKIP → routeH=UNKNOWN，实际 " + d.routeH);
    d = dec(swap("G0 PASS ahb.kgsl_import", "G0 FAIL ahb.kgsl_import import=EINVAL info=na map=na content=0 free=na"));
    ok(d.routeH.equals("NO"), "kgsl_import import=EINVAL（子进程跑完）→ routeH=NO，实际 " + d.routeH);
    d = dec(swap("G0 PASS egl.info", "G0 FAIL egl.info stage=dlopen"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE"), "egl 失败不能 NO_GO，实际 " + d.gate);
    d = dec(swap("G0 PASS vk.info", "G0 FAIL vk.info stage=createinst vkresult=-9"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE"), "vk 失败不能 NO_GO");
  }

  static void incomplete() {
    GpuVerdict.Decision d = dec(swap("G0 done", null));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE") && !d.complete, "缺 G0 done → gate 仍是纯枚举，complete=false，实际 " + d.gate);
    d = dec(swap("G0 PASS exe.stage", "G0 FAIL exe.stage reason=timeout ms=45000"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE") && !d.complete, "exe.stage FAIL → complete=false，实际 " + d.gate);
    d = dec(swap("G0 PASS jni.stage", "G0 FAIL jni.stage reason=timeout ms=20000"));
    ok(!d.complete && !d.gate.contains("(") && !d.warnings.isEmpty(), "jni.stage FAIL → complete=false 并有警告");
    d = dec(swap("G0 PASS kgsl.xperm", "G0 FAIL kgsl.xperm denied=GPUOBJ_FREE notty=none allowed=10").replace("G0 done", "G0 xdone"));
    ok(d.gate.equals("NO_GO"), "命中 NO_GO 条件时不管完整与否都是 NO_GO，实际 " + d.gate);
    d = dec(swap("G0 PASS kgsl.mem", "G0 FAIL kgsl.mem stage=map alloc=ok map=EINVAL").replace("G0 PASS exe.stage", "G0 FAIL exe.stage exit=9"));
    ok(d.gate.equals("GFXSTREAM_ONLY") && !d.complete, "GFXSTREAM_ONLY 也 complete=false，实际 " + d.gate);
    d = dec("");
    ok(d.gate.equals("UNKNOWN"), "空输入 → UNKNOWN，实际 " + d.gate);
    d = dec("G0 PASS env.page page=4096\nG0 done checks=1 pass=1 fail=0 skip=0\n");
    ok(d.gate.equals("UNKNOWN"), "只有页大小、没有 kgsl 数据 → UNKNOWN，实际 " + d.gate);
  }

  static void sigsys() {
    GpuVerdict.Decision d = dec(swap("G0 PASS kgsl.ctx", "G0 FAIL kgsl.ctx signal=SIGSYS nr=29 via=child"));
    ok(d.gate.equals("NO_GO") && d.reason.contains("SIGSYS"), "kgsl.* SIGSYS → NO_GO 且 reason 含 SIGSYS，实际 " + d.gate + " " + d.reason);
    d = dec(swap("G0 PASS env.page", "G0 FAIL env.page signal=SIGSYS nr=99 via=child"));
    ok(!d.gate.equals("NO_GO"), "env.page 的 SIGSYS 只进警告，实际 " + d.gate);
    ok(!d.warnings.isEmpty() && !d.complete, "env.page SIGSYS 有警告且不完整");
    d = dec(swap("G0 PASS egl.info", "G0 FAIL egl.info signal=SIGSEGV"));
    boolean restart = false;
    for (String w : d.warnings) if (w.contains("重启")) restart = true;
    ok(restart, "进程内探针出信号，警告里要建议重启 App");
  }

  static void parsing() {
    Map<String, GpuVerdict.Rec> m = GpuVerdict.parse("G0 PASS kgsl.mem alloc=ok\nG0 INFO kgsl.mem addr=0x1 alloc=bad\nG0 FAIL kgsl.mem stage=rw\nG0 SKIP kgsl.mem x=1\n");
    GpuVerdict.Rec r = m.get("kgsl.mem");
    ok(r != null && r.status.equals("FAIL"), "同 id 多行状态取最差");
    ok(r != null && r.get("addr").equals("0x1") && r.get("alloc").equals("bad") && r.get("stage").equals("rw"), "kv 合并，后面覆盖前面");
    m = GpuVerdict.parse("G0 PASS a\nG0 SKIP a\n");
    ok(m.get("a").status.equals("SKIP"), "SKIP 比 PASS 差");
    m = GpuVerdict.parse("G0 INFO a\nG0 PASS a\n");
    ok(m.get("a").status.equals("PASS"), "PASS 比 INFO 差");
    m = GpuVerdict.parse("G0 INFO sys.inventory path=/x txt==启动信息==伪造\n");
    ok(!m.get("sys.inventory").line.contains("=="), "解析后的行里没有 ==");
    ok(GpuVerdict.parse("G0 BOGUS x y=1\nG0\nG0 \nxx\n\n").isEmpty(), "未知行忽略");

    // 乱码 / 空 / 超大不抛异常
    String[] odd = {null, "", "\0\0\0", "G0 ", "G0 PASS", "G0 PASS x =", "G0 FAIL " + "z".repeat(5000), "\n\n\n", "G0 PASS a b=c=d e= =f"};
    for (String s : odd) {
      try {
        Map<String, GpuVerdict.Rec> mm = GpuVerdict.parse(s);
        GpuVerdict.Decision d = GpuVerdict.decide(mm);
        GpuVerdict.verdictLine(d);
        GpuVerdict.summary(mm, d, null);
        ok(true, "");
      } catch (Throwable t) {
        ok(false, "乱码输入不应抛异常：" + t);
      }
    }
    StringBuilder big = new StringBuilder();
    for (int i = 0; i < 5000; i++) big.append("G0 INFO lib.file name=libfake").append(i).append(".so size=1 rd=ok\n");
    try {
      Map<String, GpuVerdict.Rec> mm = GpuVerdict.parse(big.toString());
      ok(mm.size() <= GpuVerdict.MAX_LINES, "5000 行只看前 " + GpuVerdict.MAX_LINES + " 行，实际 " + mm.size());
      GpuVerdict.summary(mm, GpuVerdict.decide(mm), "dev");
      ok(true, "");
    } catch (Throwable t) {
      ok(false, "5000 行不应抛异常：" + t);
    }
    ok(GpuVerdict.parse("G0 PASS kgsl.mem alloc=ok svm_identity=1\n").get("kgsl.mem").get("nothing").isEmpty(), "没有的 key 读出空串");
  }

  static void sanitize() {
    ok(GpuVerdict.sanitize("a==b").equals("a= =b"), "== 变 = =，实际 " + GpuVerdict.sanitize("a==b"));
    ok(!GpuVerdict.sanitize("====").contains("=="), "连续的 = 也不留 ==");
    ok(GpuVerdict.sanitize("中文\u0001x\ty").equals("?? x y"), "非 ASCII 变 ?，控制字符变空格，实际 [" + GpuVerdict.sanitize("中文\u0001x\ty") + "]");
    ok(GpuVerdict.sanitize("x".repeat(3000)).length() <= 200, "截到 200 字");
    ok(GpuVerdict.sanitize(null).isEmpty(), "null 变空串");
    String s = GpuVerdict.sanitize("G0 INFO x v=中文\u0007");
    boolean clean = true;
    for (char c : s.toCharArray()) if (c < 0x20 || c > 0x7e) clean = false;
    ok(clean, "清洗后只有可见 ASCII，实际 [" + s + "]");
  }

  static void composeAndSummary() {
    String jni = "G0 INFO jni.env sdk=34 abi=arm64-v8a screen=1264x2780\nG0 PASS egl.info egl=1.5 es32=1\nG0 done checks=1 pass=1 fail=0 skip=0\n";
    String exe = "G0 PASS kgsl.open rdev=506:0\nnot a g0 line\nG0 done checks=1 pass=1 fail=0 skip=0\n";
    String c = GpuVerdict.compose(jni, exe, "G0 INFO display.modes hz=60,120", null);
    int dones = 0;
    for (String l : c.split("\n")) if (l.startsWith("G0 done")) dones++;
    ok(dones == 1 && c.trim().endsWith("skip=0"), "compose 只留一行总的 G0 done，实际 " + dones);
    ok(c.contains("G0 PASS kgsl.open") && c.contains("display.modes") && !c.contains("not a g0"), "compose 合并各来源，丢掉非 G0 行");
    ok(c.contains("G0 done checks=2 pass=2 fail=0 skip=0"), "compose 的总数，实际 " + c);

    GpuVerdict.Decision d = dec(join());
    String line = GpuVerdict.verdictLine(d);
    ok(line.equals("G0 INFO verdict gate=PASSTHROUGH_CANDIDATE complete=1 scope=G0A routeH=OK display=unmeasured reason=none"), "判决行格式，实际 " + line);
    GpuVerdict.Decision inc = dec(swap("G0 done", null));
    String il = GpuVerdict.verdictLine(inc);
    ok(il.contains("gate=PASSTHROUGH_CANDIDATE complete=0") && il.matches("[ -~]+"), "不完整时判决行仍是纯 ASCII，实际 " + il);
    ok(GpuVerdict.summary(GpuVerdict.parse(swap("G0 done", null)), inc, null).contains("（不完整）"), "总结里中文标不完整");
    String sm = GpuVerdict.summary(GpuVerdict.parse(join()), d, "App 版本 0（测试）");
    ok(sm.startsWith("GPU 直通 G0A 探路：PASSTHROUGH_CANDIDATE"), "总结第一行");
    ok(sm.contains("未测（G0B）") && sm.contains("没做的（G0B）") && sm.contains("App 版本 0（测试）"), "总结里有没做的和设备行");
    ok(sm.contains("✓ 4 KB GPU 内存") && sm.contains("svm_identity=1") && sm.contains("remap_same_addr=EBUSY") && sm.contains("in_window=1"), "总结里 kgsl.mem 一行含 svm_identity / in_window / remap_same_addr");
    ok(sm.length() <= 3500, "总结 ≤ 3500 字，实际 " + sm.length());
    d = dec(swap("G0 PASS kgsl.open", "G0 FAIL kgsl.open err=EACCES"));
    sm = GpuVerdict.summary(GpuVerdict.parse(swap("G0 PASS kgsl.open", "G0 FAIL kgsl.open err=EACCES")), d, null);
    ok(sm.contains("✗ 打开 /dev/kgsl-3d0") && sm.contains("NO_GO") && sm.contains("原因："), "NO_GO 的总结有 ✗ 和原因");
    ok(GpuVerdict.verdictLine(d).contains("reason=kgsl.open_EACCES") && !GpuVerdict.verdictLine(d).contains(" reason= "), "判决行 reason 是 ASCII 单词");
  }

  public static void main(String[] args) throws Exception {
    System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8"));
    decisions();
    route();
    incomplete();
    sigsys();
    parsing();
    sanitize();
    composeAndSummary();
    System.out.println((fail == 0 ? "全部通过：" : "有失败：") + pass + " 条通过，" + fail + " 条失败");
    if (fail != 0) System.exit(1);
  }
}
