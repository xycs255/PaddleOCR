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


  // ---------------------------------------------------------------- G0B（数据全是编的；真机 G0A 那份是用户贴的屏幕结果里的键）

  /** G0B 追加的行（编的）：接在 BASE 后面，一份完整、全通过的 G0B 输出 */
  static final String[] G0B = {
    "G0 PASS exe.g0b.stage exit=0 ms=9000",
    "G0 INFO kgsl.prop.gpu_va64_size ok=1 size=8 val=0x4000000000 expected_256g=1",
    "G0 INFO kgsl.prop.g0b ok=7 err=0 va64=0x4000000000 va64_expected=1",
    "G0 INFO kgsl.xperm.cal READ_CALIBRATED_TIMESTAMPS=EINVAL optional=1 denied=0",
    "G0 INFO kgsl.ctx.vk result=ok flags=0x00500000 ctx_id=5 destroy=ok",
    "G0 INFO kgsl.mem.matrix.4k_cpu wc=ok wb=ok uc=ok",
    "G0 PASS kgsl.mem.matrix ok=12/12 cpu_wb_4k=ok nocpu_ok=1",
    "G0 PASS kgsl.svm in_ok=5/5 id_ok=5 lo=0x1000000000 hi=0x4000000000 va64=0x4000000000 bis_exact=11 allocs=60",
    "G0 INFO kgsl.svm out_below=ENOMEM out_above=ENOMEM cross=ENOMEM unaligned=EINVAL len_mismatch=ERANGE partial=ENOMEM",
    "G0 INFO kgsl.svm align4k=ok align64k=ok align1m=ok align2m=ok remap_same=EBUSY remap_any=EBUSY",
    "G0 PASS kgsl.sync src_create=ok fence=ok signal=ok poll_p50_us=2.1 poll_p99_us=5.0 n=200 pre_signaled=0 poll_timeouts=0",
    "G0 INFO kgsl.sync tl_create=ok tl_fence=ok tl_signal=ok tl_poll_p50_us=2.0 tl_poll_p99_us=4.0 tl_n=200 tl_pre=0 tl_destroy=ok src_destroy=ok",
    "G0 INFO kgsl.wait to1_p50_ms=1.1 to1_p99_ms=1.4 to5_p50_ms=5.1 to5_p99_ms=5.5 tv0=EBUSY wake_p50_us=60 n1=20 n5=20 nw=20",
    "G0 INFO kgsl.wait.restart_a sa_restart=1 ret=EINTR elapsed_ms=20 handler=3 retimed=1",
    "G0 INFO heap.matrix.dev_dma_heap_system open=ok alloc=ok mmap=ok sync=ok seek=ok import=ok info_va=in_256_512G cpumap=0 free=ok",
    "G0 INFO heap.matrix nodes=3 alloc_ok=2 import_ok=2 shim_backend=system",
    "G0 INFO ahb.alloc.gpu w=1264 h=2780 stride=1280 usage_ok=1 stride_mod64=1",
    "G0 INFO ahb.dmabuf.gpu fds=2 num_ints=13 fd0_size=14000000 fd1_size=4096 payload=ok",
    "G0 INFO ahb.kgsl_import.gpu import=ok info=ok free=ok gpuaddr_in_va=1 size=14000000 cpumap=0",
    "G0 PASS trace.stage via=msg ms=26000",
    "G0 PASS trace.real proc=ok filt=ok kgsl_calls=420 total_calls=900 threads=5 dur_ms=22000 events_dropped=0 gl_gpucmd=30 vk_gpucmd=25",
    "G0 PASS trace.gl result=ok ver=OpenGL_ES_3.2_FAKE draws=21 readback=ok csum=00ff00ff",
    "G0 PASS trace.vk result=ok ver=Adreno_FAKE_1.3 draws=21 readback=ok csum=00ff00ff",
    "G0 INFO trace.vk timeline=ok",
    "G0 PASS trace.ahb result=ok ver=FAKE draws=2 readback=ok csum=00ff00ff gpu=ok",
    "G0 PASS ahb.egl_import cpu=ok gpu=ok",
    "G0 INFO trace.cost trap_p50_ns=1500 trap_p99_ns=3200 svc_p50_ns=900 svc_p99_ns=2100 calib_n=2000 via=seccomp",
    "G0 INFO trace.fwd est_p50_us=3.2 est_p99_us=6.1 model=v1 basis=getppid_min_path gate_proxy=ok iter_kgsl_p50=40 frame_est_ms=0.13 frame_gate_proxy=ok review=0",
    "G0 INFO trace.verdict fwd=OK unknown=0 denied=0 useaddr=0 heap_direct=0 map_user_mem=0 reason=none",
    "G0 INFO trace.cmd.01 cmd=GPU_COMMAND cls=kgsl val=c040094a n=240 err=0 sz=64 dir=rw p50_us=3.1 p99_us=21.0 max_us=40.0 shape=ptr@8,24,40 fdout=none",
    "G0 INFO trace.phase.gl_iter n=20 kgsl=800 ioctls=700 mmaps=3 kgsl_p50=40 kgsl_max=44 ms_p50=4.2",
    "G0 PASS surf.stage ms=14000",
    "G0 PASS surf.loop default=ok",
    "G0 INFO surf.loop fps60=ok",
    "G0 INFO surf.loop.default hz=120 frames=300 submitted=300 completes=300 releases=297 latch_p50_ms=8.3 latch_p95_ms=8.6 latch_p99_ms=9.0 over2x=0 p2r_p50_ms=17.0 p2r_p99_ms=25.0 fr_ret=na eff_hz=120",
    "G0 INFO surf.loop.fps60 hz=60 frames=300 latch_p50_ms=16.6 latch_p95_ms=16.9 over2x=0 fr_ret=0 eff_hz=60 pass60=1",
  };

  /** 完整 G0B：BASE（去掉 done）+ G0B 行 */
  static String g0b(String... extra) {
    StringBuilder b = new StringBuilder(join());
    for (String l : G0B) b.append(l).append('\n');
    for (String l : extra) b.append(l).append('\n');
    return b.toString();
  }

  /** 把 G0B 里以 prefix 开头的行换成 repl（null = 删掉） */
  static String g0bSwap(String prefix, String repl) {
    StringBuilder b = new StringBuilder();
    boolean hit = false;
    for (String l : join().split("\n")) b.append(l).append('\n');
    for (String l : G0B) {
      if (l.startsWith(prefix)) {
        hit = true;
        if (repl != null) b.append(repl).append('\n');
      } else {
        b.append(l).append('\n');
      }
    }
    if (!hit) throw new IllegalStateException("G0B 数据里没有 " + prefix);
    return b.toString();
  }

  /** 用户 v113 真机 G0A 结果里的键（屏幕摘要原样；其余键是编的）。ahb.kgsl_import 是旧版判据 bug 的 FAIL */
  static final String G0A_PHONE =
      "G0 PASS env.page page=4096 kernel=6.6.0-android15-0-gdeadbeef selinux=u:r:untrusted_app:s0 seccomp=2\n"
    + "G0 PASS kgsl.open rdev=462:0 mode=0666\n"
    + "G0 INFO kgsl.prop.gpu_model ok=1 size=32 model=Adreno830v2\n"
    + "G0 PASS kgsl.prop devinfo=ok model=ok\n"
    + "G0 PASS kgsl.xperm denied=none notty=none allowed=12 covered=12\n"
    + "G0 PASS kgsl.ctx flags=0x00100000 ctx_id=14 destroy=ok\n"
    + "G0 PASS kgsl.mem alloc=ok map=ok rw=ok svm_identity=1 gpuaddr=0x2000000000 addr=0x2000000000 in_window=1 hint_honored=1 remap_same_addr=EBUSY remap_any=EBUSY free=ok\n"
    + "G0 PASS lib.core unreadable=none absent=none mapper=mapper.qti.so\n"
    + "G0 PASS egl.info gl_version=OpenGL_ES_3.2_V@0800.72_(GIT@3967b80d3b,... renderer=Adreno_(TM)_830 es32=1\n"
    + "G0 PASS vk.info inst=1.4.0 dev=Adreno_(TM)_830 api=1.3.284\n"
    + "G0 PASS asurf.api createFromWindow=1 setBuffer=1 setBufferWithRelease=1\n"
    + "G0 PASS ahb.alloc w=1440 h=3168 stride=1472 pitch_eq=0 overlay=1\n"
    + "G0 PASS ahb.dmabuf fds=2 fd0_dmabuf=1 row_match=1 sync=ok\n"
    + "G0 PASS ahb.roundtrip same_desc=1 same_id=1 content=1\n"
    + "G0 FAIL ahb.kgsl_import import=ok info=ok map=EINVAL content=0 free=ok\n"
    + "G0 PASS jni.stage ms=1200\nG0 PASS exe.stage exit=0 ms=3000\n"
    + "G0 done checks=15 pass=14 fail=1 skip=0\n";

  static void g0bFull() {
    String text = g0b();
    GpuVerdict.Decision d = dec(text);
    ok(d.scope.equals("G0B") && d.gate.equals("PASSTHROUGH_CANDIDATE") && d.complete, "完整 G0B → scope=G0B CANDIDATE complete，实际 " + d.scope + " " + d.gate + " " + d.complete + " " + d.warnings);
    ok(d.g0b.equals("PASS") && d.g0bMissing.isEmpty(), "完整 G0B → g0b=PASS，实际 " + d.g0b + " " + d.g0bMissing);
    ok(d.display.equals("P1") && d.fwd.equals("OK") && d.routeH.equals("OK"), "display=P1 fwd=OK routeH=OK，实际 " + d.display + d.fwd + d.routeH);
    String line = GpuVerdict.verdictLine(d);
    ok(line.equals("G0 INFO verdict gate=PASSTHROUGH_CANDIDATE complete=1 scope=G0B routeH=OK display=P1 g0b=PASS fwd=OK reason=none"), "G0B 判决行格式，实际 " + line);
    ok(line.matches("[ -~]+") && line.length() <= 200, "G0B 判决行纯 ASCII ≤ 200");
    // G0A 范围的判决行没变
    GpuVerdict.Decision a = dec(join());
    ok(a.scope.equals("G0A") && a.g0b.equals("NA") && a.fwd.equals("NA") && a.display.equals("unmeasured"), "只有 G0A 行 → scope=G0A g0b=NA");
    ok(GpuVerdict.verdictLine(a).contains("scope=G0A") && GpuVerdict.verdictLine(a).contains("display=unmeasured") && !GpuVerdict.verdictLine(a).contains("g0b="), "G0A 判决行不带 g0b=");
    // 摘要
    String sm = GpuVerdict.summary(GpuVerdict.parse(text), d, "App 版本 0（测试）");
    ok(sm.startsWith("GPU 直通 G0B 探路：PASSTHROUGH_CANDIDATE"), "G0B 总结第一行，实际 " + sm.split("\n")[0]);
    ok(sm.contains("显示面：P1") && sm.contains("G0 门槛（14.8.6 的硬项）：PASS") && sm.contains("转发初判：OK"), "总结里有 display / g0b / fwd");
    ok(!sm.contains("没做的（G0B）") && !sm.contains("未测（G0B）"), "G0B 跑过后去掉「没做的（G0B）」（勘误 5）");
    ok(sm.contains("✓ 真实 ioctl 追踪") && sm.contains("kgsl_calls=420") && sm.contains("✓ SVM 窗口") && sm.contains("in_ok=5/5") && sm.contains("va64=0x4000000000"), "总结里 trace.real / svm 的数字");
    ok(sm.contains("est_p50_us=3.2") && sm.contains("frame_est_ms=0.13") && sm.contains("latch_p50_ms=8.3") && sm.contains("releases=297"), "总结里转发估计和出图数字");
    ok(sm.contains("系数是占位") && sm.contains("人工评审"), "总结说明估计是占位、要人工评审");
    ok(sm.length() <= 6000, "G0B 总结 ≤ 6000，实际 " + sm.length());
    ok(!sm.contains("✗"), "全通过没有 ✗，实际\n" + sm);
    boolean note = false;
    for (String n : d.notes) if (n.contains("放行由追踪回答")) note = true;
    ok(note, "trace.real 有 kgsl 事件 → xperm 警告改成「由追踪回答」（勘误 4）");
    for (String w : d.warnings) ok(!w.contains("xperm 只覆盖"), "G0B 跑过不再警告 xperm 只覆盖");
    for (String w : d.warnings) ok(!w.contains("被信号 ok"), "kgsl.sync 的 signal=ok 不是信号：" + w);
    // ahb.alloc 的新键进摘要，而且不写 UBWC
    String sm2 = GpuVerdict.summary(GpuVerdict.parse(text.replace("G0 PASS ahb.alloc w=1264 h=2780 stride=1280 pitch_eq=0", "G0 PASS ahb.alloc variant=cpu w=1264 h=2780 stride=1280 pitch_eq=0 stride_mod64=1 overlay_usage_ok=1 cpu_read=ok")), d, null);
    ok(sm2.contains("overlay_usage_ok=1") && sm2.contains("stride_mod64=1") && !sm2.contains("UBWC"), "ahb.alloc 新键进摘要，不写 UBWC");
    // 总数与合成
    String c = GpuVerdict.compose("G0 PASS egl.info es32=1\nG0 done checks=1 pass=1 fail=0 skip=0\n", "G0 PASS kgsl.open rdev=1:0\nG0 done checks=1 pass=1 fail=0 skip=0\n",
        "G0 PASS kgsl.svm in_ok=5/5\nG0 done checks=1 pass=1 fail=0 skip=0\n", "G0 PASS trace.real proc=ok\n", "G0 PASS surf.loop default=ok\nG0 INFO surf.loop fps60=ok\n", "", "G0 PASS surf.stage ms=1");
    int dones = 0;
    for (String l : c.split("\n")) if (l.startsWith("G0 done")) dones++;
    ok(dones == 1 && c.contains("G0 done checks=6 pass=6 fail=0 skip=0"), "G0B 的六路输出合成一份、只有一行 G0 done，实际 " + c);
  }

  static void g0bGates() {
    GpuVerdict.Decision d;
    // BLOCKER
    d = dec(g0bSwap("G0 INFO trace.verdict", "G0 INFO trace.verdict fwd=BLOCKER unknown=1 denied=0 useaddr=0 heap_direct=0 map_user_mem=1 reason=map_user_mem"));
    ok(d.gate.equals("GFXSTREAM_ONLY") && d.reason.equals("trace.verdict_BLOCKER") && d.fwd.equals("BLOCKER"), "fwd=BLOCKER → GFXSTREAM_ONLY，实际 " + d.gate + " " + d.reason);
    ok(d.g0b.equals("PARTIAL") && !d.g0bMissing.isEmpty(), "BLOCKER 时 g0b=PARTIAL（做完但没达标），实际 " + d.g0b);
    ok(GpuVerdict.verdictLine(d).contains("gate=GFXSTREAM_ONLY") && GpuVerdict.verdictLine(d).contains("fwd=BLOCKER"), "判决行带 BLOCKER");
    // NEEDS_RULES 不改 gate
    d = dec(g0bSwap("G0 INFO trace.verdict", "G0 INFO trace.verdict fwd=NEEDS_RULES unknown=2 denied=0 useaddr=1 heap_direct=0 map_user_mem=0 reason=unknown_cmd"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE") && d.fwd.equals("NEEDS_RULES") && d.g0b.equals("PASS"), "NEEDS_RULES 不改 gate，g0b 仍 PASS（unknown 要人审），实际 " + d.gate + d.g0b);
    // 被拒
    d = dec(g0bSwap("G0 INFO trace.verdict", "G0 INFO trace.verdict fwd=OK unknown=0 denied=1 useaddr=0 heap_direct=0 map_user_mem=0 reason=denied\nG0 INFO trace.denied.1 cmd=GPU_COMMAND err=EACCES n=3"));
    ok(d.gate.equals("NO_GO") && d.reason.equals("trace.denied_GPU_COMMAND"), "GPU_COMMAND 被 EACCES → NO_GO，实际 " + d.gate + " " + d.reason);
    d = dec(g0bSwap("G0 INFO trace.verdict", "G0 INFO trace.verdict fwd=OK unknown=0 denied=1 useaddr=0 heap_direct=0 map_user_mem=0 reason=denied\nG0 INFO trace.denied.1 cmd=PERFCOUNTER_GET err=EPERM n=2"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE"), "可选的 PERFCOUNTER_GET 被拒不 NO_GO，实际 " + d.gate);
    d = dec(g0bSwap("G0 INFO trace.verdict", "G0 INFO trace.verdict fwd=OK unknown=0 denied=1 useaddr=0 heap_direct=0 map_user_mem=0 reason=denied\nG0 INFO trace.denied.1 cmd=UNK_09_77 err=EACCES n=2"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE"), "未知号被拒只记录（要人审），不 NO_GO，实际 " + d.gate);
    // EPERM 不一定是 SELinux：必需的号 EPERM 只记 note，不 NO_GO
    d = dec(g0bSwap("G0 INFO trace.verdict", "G0 INFO trace.verdict fwd=OK unknown=0 denied=1 useaddr=0 heap_direct=0 map_user_mem=0 reason=denied\nG0 INFO trace.denied.1 cmd=GETPROPERTY err=EPERM n=1"));
    boolean epermNote = false;
    for (String n : d.notes) if (n.contains("GETPROPERTY") && n.contains("EPERM")) epermNote = true;
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE") && epermNote, "必需的号 EPERM → 只记 note 要人看，不 NO_GO，实际 " + d.gate + " " + d.notes);
    // svm 的上下界 / va64 是 na（二分或 GETPROPERTY 没出结果）→ svm_bounds 缺项，不能 g0b=PASS
    d = dec(g0bSwap("G0 PASS kgsl.svm", "G0 PASS kgsl.svm in_ok=5/5 id_ok=5 lo=na hi=na va64=na bis_exact=00 allocs=60"));
    ok(d.g0b.equals("PARTIAL") && d.g0bMissing.contains("svm_bounds"), "lo=hi=va64=na → PARTIAL 缺 svm_bounds，实际 " + d.g0b + d.g0bMissing);
    d = dec(g0bSwap("G0 PASS kgsl.svm", "G0 PASS kgsl.svm in_ok=5/5 id_ok=5 lo=0x1000000000 hi=ge_0x4800000000 va64=0x4000000000 bis_exact=10 allocs=60"));
    ok(d.g0b.equals("PASS"), "hi=ge_0x4800000000（越界起点，一侧已知）算已记录，实际 " + d.g0b + d.g0bMissing);
    d = dec(g0bSwap("G0 PASS kgsl.svm", "G0 PASS kgsl.svm in_ok=5/5 id_ok=5 lo=0x1000000000 hi=0x4000000000 va64=na bis_exact=11 allocs=60"));
    ok(d.g0b.equals("PARTIAL") && d.g0bMissing.contains("svm_bounds"), "va64=na → 缺 svm_bounds");
    // 绘制自己必须成功：trace.gl / trace.vk FAIL 时 g0b 不能是 PASS，哪怕看到过 GPU_COMMAND
    d = dec(g0bSwap("G0 PASS trace.gl", "G0 FAIL trace.gl result=fail ver=x draws=0 readback=bad csum=00000000 reason=gl_error"));
    ok(d.g0b.equals("PARTIAL") && d.g0bMissing.contains("trace.gl"), "trace.gl FAIL → PARTIAL 缺 trace.gl，实际 " + d.g0b + d.g0bMissing);
    d = dec(g0bSwap("G0 PASS trace.vk result", "G0 FAIL trace.vk result=fail ver=x draws=0 readback=bad csum=00000000 reason=vk_error"));
    ok(d.g0b.equals("PARTIAL") && d.g0bMissing.contains("trace.vk"), "trace.vk FAIL → PARTIAL 缺 trace.vk，实际 " + d.g0b + d.g0bMissing);
    // CANDIDATE 但追踪没跑成：不能说「追踪和出图循环也跑了」
    {
      String t = g0bSwap("G0 PASS trace.real", "G0 SKIP trace.real reason=prior_hang").replace("G0 PASS surf.loop default=ok", "G0 SKIP surf.loop reason=prior_hang");
      d = dec(t);
      ok(d.gate.equals("PASSTHROUGH_CANDIDATE") && d.g0b.equals("FAIL") && !d.reasonZh.contains("也跑了") && d.reasonZh.contains("没跑全"), "追踪 SKIP 时不写「也跑了」，实际 " + d.reasonZh);
      String sm = GpuVerdict.summary(GpuVerdict.parse(t), d, null);
      ok(!sm.contains("追踪和出图循环也跑了"), "摘要里也不出现「也跑了」");
    }
    // 追踪失败：崩溃 / 看门狗 / 缺库 / 没结果
    d = dec(g0bSwap("G0 PASS trace.real", "G0 FAIL trace.real proc=ok filt=ok kgsl_calls=3 total_calls=9 threads=2 dur_ms=900 events_dropped=0 reason=crash signal=SIGSEGV"));
    ok(d.g0b.equals("FAIL") && d.scope.equals("G0B") && !d.complete, "trace.real 崩溃 → g0b=FAIL 且不完整，实际 " + d.g0b + d.complete);
    boolean sig = false, restart = false;
    for (String w : d.warnings) {
      if (w.contains("trace.real") && w.contains("SIGSEGV")) sig = true;
      if (w.contains("重启")) restart = true;
    }
    ok(sig && !restart, "trace.real 的信号进警告，但不建议重启 App（它在 :gputrace 进程里），实际 " + d.warnings);
    d = dec(g0bSwap("G0 PASS trace.real", "G0 SKIP trace.real reason=no_lib detail=x"));
    ok(d.g0b.equals("FAIL") && d.gate.equals("PASSTHROUGH_CANDIDATE"), "旧 APK 没有 libgputrace → g0b=FAIL，G0A 的 gate 照旧，实际 " + d.g0b + d.gate);
    d = dec(g0bSwap("G0 PASS trace.real", "G0 FAIL trace.real reason=no_result_timeout"));
    ok(d.g0b.equals("FAIL") && d.fwd.equals("OK"), "没结果 → FAIL");
    d = dec(g0bSwap("G0 PASS trace.stage", "G0 FAIL trace.stage reason=timeout ms=30000"));
    ok(!d.complete, "trace.stage FAIL → complete=false");
    // 各个门槛
    d = dec(g0bSwap("G0 PASS trace.real", "G0 PASS trace.real proc=ok filt=ok kgsl_calls=60 total_calls=90 threads=5 dur_ms=2000 events_dropped=0 gl_gpucmd=3 vk_gpucmd=2"));
    ok(d.g0b.equals("PARTIAL") && d.g0bMissing.contains("kgsl_calls<100"), "kgsl_calls < 100 → PARTIAL，实际 " + d.g0b + d.g0bMissing);
    d = dec(g0bSwap("G0 PASS trace.real", "G0 PASS trace.real proc=ok filt=ok kgsl_calls=420 total_calls=900 threads=5 dur_ms=2000 events_dropped=7 gl_gpucmd=3 vk_gpucmd=2"));
    ok(d.g0b.equals("PARTIAL") && d.g0bMissing.contains("events_dropped"), "events_dropped ≠ 0 → PARTIAL，实际 " + d.g0bMissing);
    d = dec(g0bSwap("G0 PASS trace.real", "G0 PASS trace.real proc=ok filt=ok kgsl_calls=420 total_calls=900 threads=5 dur_ms=2000 events_dropped=0 gl_gpucmd=3 vk_gpucmd=0"));
    ok(d.g0b.equals("PARTIAL") && d.g0bMissing.contains("vk_gpucmd") && !d.g0bMissing.contains("gl_gpucmd"), "Vulkan 没出现 GPU_COMMAND → PARTIAL，实际 " + d.g0bMissing);
    d = dec(g0bSwap("G0 PASS kgsl.svm", "G0 FAIL kgsl.svm in_ok=4/5 id_ok=4 lo=0x1000000000 hi=0x4000000000 va64=0x4000000000 allocs=60"));
    ok(d.g0b.equals("PARTIAL") && d.g0bMissing.contains("kgsl.svm"), "svm 没 5/5 → PARTIAL，实际 " + d.g0bMissing);
    d = dec(g0bSwap("G0 PASS kgsl.svm", null));
    ok(d.g0b.equals("PARTIAL") && d.g0bMissing.contains("kgsl.svm"), "没有 svm 行 → PARTIAL");
    d = dec(g0bSwap("G0 PASS surf.loop", "G0 FAIL surf.loop default=fail reason=no_surface_control"));
    ok(d.g0b.equals("PARTIAL") && d.g0bMissing.contains("surf.loop") && d.display.equals("P2"), "出图环路失败但 egl_import cpu=ok → PARTIAL + display=P2，实际 " + d.g0bMissing + d.display);
    d = dec(g0bSwap("G0 PASS surf.loop", "G0 SKIP surf.loop reason=no_surface"));
    ok(d.g0b.equals("PARTIAL") && d.display.equals("P2"), "没拿到 Surface → SKIP，display 靠 egl_import → P2");
    d = dec(g0bSwap("G0 PASS trace.stage", "G0 PASS trace.stage via=msg ms=26000").replace("G0 INFO trace.fwd est_p50_us=3.2 est_p99_us=6.1 model=v1 basis=getppid_min_path gate_proxy=ok iter_kgsl_p50=40 frame_est_ms=0.13 frame_gate_proxy=ok review=0", ""));
    ok(d.g0b.equals("PARTIAL") && d.g0bMissing.contains("trace.fwd"), "trace.fwd 没数 → PARTIAL");
    d = dec(g0bSwap("G0 INFO trace.fwd", "G0 INFO trace.fwd est_p50_us=14.2 est_p99_us=20.1 model=v1 basis=getppid_min_path gate_proxy=over iter_kgsl_p50=40 frame_est_ms=0.6 frame_gate_proxy=ok review=1"));
    ok(d.g0b.equals("PASS"), "est_p50 > 10 us 不设通过线（review=1），g0b 仍 PASS，实际 " + d.g0b);
    boolean rv = false;
    for (String n : d.notes) if (n.contains("G2 开工前")) rv = true;
    ok(rv, "review=1 要有一条记录");
    d = dec(g0b().replace("G0 PASS kgsl.open rdev=506:0 mode=0666", "G0 FAIL kgsl.open err=EACCES"));
    ok(d.gate.equals("NO_GO") && d.g0b.equals("PARTIAL") && d.g0bMissing.get(0).startsWith("gate_"), "G0A 的 NO_GO 照样成立，g0b=PARTIAL，实际 " + d.gate + d.g0bMissing);
    // 缺 done / 子进程挂了
    d = dec(g0bSwap("G0 PASS exe.g0b.stage", "G0 FAIL exe.g0b.stage reason=timeout ms=46000"));
    ok(!d.complete && d.g0b.equals("PARTIAL"), "exe.g0b.stage FAIL → 不完整，g0b 不是 PASS");
    d = dec(g0bSwap("G0 PASS kgsl.svm", "G0 SKIP kgsl.svm reason=prior_hang"));
    ok(!d.complete, "G0B 的 kgsl.svm SKIP prior_hang → 不完整");
    String trunc = g0b().replace("G0 PASS surf.loop default=ok\n", "").replace("G0 INFO surf.loop fps60=ok\n", "");
    d = dec(trunc);
    ok(d.g0b.equals("PARTIAL") && d.display.equals("P2"), "截断（没有 surf.loop）→ PARTIAL / P2");
    // display
    d = dec(g0bSwap("G0 PASS ahb.egl_import", "G0 FAIL ahb.egl_import cpu=bad gpu=na").replace("G0 PASS surf.loop default=ok", "G0 FAIL surf.loop default=fail"));
    ok(d.display.equals("NONE"), "surf 失败 + egl_import bad → NONE，实际 " + d.display);
    d = dec(g0bSwap("G0 PASS ahb.egl_import", "G0 SKIP ahb.egl_import reason=no_symbols").replace("G0 PASS surf.loop default=ok", "G0 SKIP surf.loop reason=no_surface"));
    ok(d.display.equals("UNKNOWN"), "两个都没测到 → UNKNOWN，实际 " + d.display);
  }

  static void g0bSignals() {
    GpuVerdict.Decision d = dec(g0bSwap("G0 PASS surf.loop", "G0 FAIL surf.loop signal=SIGSEGV via=parent"));
    boolean restart = false;
    for (String w : d.warnings) if (w.contains("重启")) restart = true;
    ok(restart && !d.complete, "surf.loop 在主进程里，信号要建议重启 App，实际 " + d.warnings);
    d = dec(g0bSwap("G0 PASS ahb.egl_import", "G0 FAIL ahb.egl_import signal=SIGSEGV"));
    restart = false;
    for (String w : d.warnings) if (w.contains("重启")) restart = true;
    ok(!restart && !d.complete, "ahb.egl_import 在追踪进程里，不建议重启 App");
    // kgsl.* 在子进程里被 seccomp 的 SIGSYS 拦下：NO_GO（沿用）
    d = dec(g0bSwap("G0 PASS kgsl.sync", "G0 FAIL kgsl.sync signal=SIGSYS nr=29 via=child"));
    ok(d.gate.equals("NO_GO") && d.reason.contains("SIGSYS"), "kgsl.sync SIGSYS → NO_GO，实际 " + d.gate + d.reason);
    // signal=<errno> 键不是信号
    d = dec(g0bSwap("G0 PASS kgsl.sync", "G0 FAIL kgsl.sync src_create=ok fence=ok signal=EINVAL poll_p50_us=0"));
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE") && d.complete, "signal=EINVAL 不是信号：不 NO_GO、不标不完整，实际 " + d.gate + d.complete + d.warnings);
  }

  static void g0bErrata() {
    // 真机 G0A 数据：ahb.kgsl_import 旧版 FAIL（判据 bug），不能再显示 ✗，路线 H 仍 OK
    GpuVerdict.Decision d = dec(G0A_PHONE);
    ok(d.gate.equals("PASSTHROUGH_CANDIDATE") && d.routeH.equals("OK") && d.scope.equals("G0A"), "真机 G0A 数据 → CANDIDATE / routeH=OK / G0A，实际 " + d.gate + d.routeH + d.scope);
    String sm = GpuVerdict.summary(GpuVerdict.parse(G0A_PHONE), d, "App 版本 999，Android 99（API 99），TestPhone X1，qcom");
    ok(sm.contains("✓ dma-buf 导入 kgsl") && !sm.contains("✗"), "勘误：真机那份摘要里不再有 ✗，实际\n" + sm);
    ok(sm.contains("没做的（G0B）") && sm.contains("显示面：未测（G0B）"), "G0A 范围保留「没做的（G0B）」");
    ok(sm.contains("kgsl 不支持对导入对象做 CPU mmap（预期，V10") && sm.contains("map=EINVAL"), "CPU mmap 失败改成一条记录，实际\n" + sm);
    ok(!sm.contains("内容对比没过"), "不再有「CPU 侧映射 / 内容对比没过」警告");
    ok(sm.contains("✓ 图形缓冲分配") && !sm.contains("UBWC"), "ahb.alloc 摘要里不写 UBWC");
    ok(sm.contains("GPU 型号") && sm.contains("model=Adreno830v2"), "GPU 型号行");
    ok(sm.contains("xperm 只覆盖") , "G0A 范围仍有 xperm 警告");
    ok(GpuVerdict.verdictLine(d).equals("G0 INFO verdict gate=PASSTHROUGH_CANDIDATE complete=1 scope=G0A routeH=OK display=unmeasured reason=none"), "G0A 判决行没变，实际 " + GpuVerdict.verdictLine(d));
    // 新版（PASS + INFO 另一行）合并后同样
    String neu = G0A_PHONE.replace("G0 FAIL ahb.kgsl_import import=ok info=ok map=EINVAL content=0 free=ok",
        "G0 PASS ahb.kgsl_import import=ok info=ok free=ok\nG0 INFO ahb.kgsl_import map=EINVAL content=0 expected=1 gpuaddr_in_va=1 cpumap=EINVAL");
    d = dec(neu);
    ok(d.routeH.equals("OK") && !GpuVerdict.summary(GpuVerdict.parse(neu), d, null).contains("✗"), "新版 kgsl_import（PASS + INFO）→ routeH=OK 无 ✗");
    // import 真失败仍然是 ✗
    String bad = G0A_PHONE.replace("G0 FAIL ahb.kgsl_import import=ok info=ok map=EINVAL content=0 free=ok", "G0 FAIL ahb.kgsl_import import=EINVAL info=na map=na content=0 free=na");
    d = dec(bad);
    ok(d.routeH.equals("NO") && GpuVerdict.summary(GpuVerdict.parse(bad), d, null).contains("✗ dma-buf 导入 kgsl"), "import 失败仍是 ✗ 且 routeH=NO");
  }

  static void g0bParsing() {
    // 各种乱码 / 截断的 G0B 输入不抛异常
    String[] odd = {"G0 PASS trace.real", "G0 FAIL trace.real kgsl_calls=abc gl_gpucmd=99999999999999999999 events_dropped=-", "G0 INFO trace.fwd est_p50_us=NaN frame_est_ms=",
        "G0 PASS trace.real kgsl_calls=420\nG0 INFO trace.denied.1\nG0 INFO trace.denied.2 cmd= err=", "G0 PASS surf.loop default=ok\nG0 PASS kgsl.svm in_ok=5/5 id_ok=x"};
    for (String s : odd) {
      try {
        Map<String, GpuVerdict.Rec> mm = GpuVerdict.parse(s);
        GpuVerdict.Decision d = GpuVerdict.decide(mm);
        GpuVerdict.verdictLine(d);
        GpuVerdict.summary(mm, d, null);
        ok(true, "");
      } catch (Throwable t) {
        ok(false, "G0B 乱码输入不应抛异常：" + t + " 输入 " + s);
      }
    }
    // 1000 行上限
    StringBuilder big = new StringBuilder();
    for (int i = 0; i < 3000; i++) big.append("G0 INFO trace.cmd.").append(i).append(" cmd=X n=1\n");
    ok(GpuVerdict.parse(big.toString()).size() <= GpuVerdict.MAX_LINES && GpuVerdict.MAX_LINES >= 1000, "行数上限 ≥ 1000 且生效");
    // 一份 G0B 的真实行数（约 750 行）不被截断
    StringBuilder real = new StringBuilder(g0b());
    for (int i = 0; i < 600; i++) real.append("G0 INFO lib.file name=libfake").append(i).append(".so size=1 rd=ok\n");
    real.append("G0 INFO verdict gate=X\n");
    ok(GpuVerdict.parse(real.toString()).containsKey("verdict"), "700+ 行的输出末尾的 verdict 行不被截掉");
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
    g0bFull();
    g0bGates();
    g0bSignals();
    g0bErrata();
    g0bParsing();
    System.out.println((fail == 0 ? "全部通过：" : "有失败：") + pass + " 条通过，" + fail + " 条失败");
    if (fail != 0) System.exit(1);
  }
}
