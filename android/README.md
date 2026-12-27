# 第 2 步：在用户态内核里启动 Android

目标：Android 14（arm64）不带图形界面，启动到 init → servicemanager → zygote → system_server。

## v169：虚拟机能震动（只在电脑上测过，没有在手机上跑过）

### 震动（只在电脑上测过，没有在手机上跑过）

- **原因**：底座自带的振动服务是谷歌的样品，系统叫它振，它只记一行日志。
- **做法**：开机时 `vinit` 用自己的小服务 `vmvib` 把它换掉（`vinit/vmvib.c`，约 16 KB，照安卓公开的 `IVibrator` 第 2 版接口写），
  它把每一下经渲染器的通道说给 App，App 叫手机的马达振。手机的马达会什么（能不能调强弱、有哪些现成的效果和触感）由启动参数 `vm.vib=` 告诉它，
  照实报给安卓；不会的安卓自己换成一段一段的振。
- **能用的系统**：底座是安卓 13、14、15 的都换得上，也就是原版 14、安卓 11 到 17 的 GSI、导入的厂商系统。安卓 10 的振动服务是另一种接口，自带 vendor 的 16、17 官方镜像把它放在 APEX 里，
  这两种不换，和以前一样不会振。换上的起不来时，`vinit` 在 init.rc 里加的几行会把它揭掉，init 过 5 秒重开的就是原来的样品，不影响开机。
- **一加的系统（ColorOS）只有一部分会振**：走安卓标准接口的有，从代码和 PLR110 的日志看，长按、打字、滚轮这些是；一加自己调的那一套（`linearmotor`，
  日志里 `vibration absent for constant 307` 就是它）没有。它要系统登记 `oplus.software.vibrator_lmvibrator` 这个功能才发，我们的虚拟机里没有登记；游戏用的 `richtap` 要一加自己的驱动，也没有。
  所以在一加的系统里有些地方真机有触感、虚拟机没有，不算这次没修好，是还没做。
- **什么时候振**：只在这台的画面开着、App 在眼前时振。画面关掉、切到别的 App、关机时马上停。画面没开着时，来电、闹钟、通知也不振：
  虚拟机的振动服务收到的话里没有说是为了什么，分不出来；手机的安卓也不让后台的 App 随便振。
- **听手机的**：0.1 秒以内的当触感，手机关了触感反馈就不振；长的在手机静音时不振。单次最长 5 秒，一秒最多 40 下，一直振会停下来歇。
- **开关**在这台的「设置 → 屏幕 → 震动」，默认开，当场生效。「开发与测试 → 测试 → 试震动」先从虚拟机里震一下、再直接从手机震一下，写明断在哪一段。诊断摘要有「震动」一段。
- **快不快没有量过**：从安卓叫振到手机收到，估计几毫秒（两次进程切换、一次 socket），加上马达自己起来的时间。摘要里写的是后半段，从 App 收到到叫手机振。

**请你这样看**：开机后先点「试震动」；再在画面里点返回键、长按图标、打字，看有没有触感、慢不慢（一加的系统里返回手势可能本来就没有，见上面）；开着一台时把「震动」关掉再打开。没有感觉就把诊断摘要发来。

## v169：一加的系统，系统服务不再因为缺性能库崩，画面合成不再一直等颜色服务（只在电脑上测过，没有在手机上跑过）

### 系统服务崩（用户看到界面整个重来一次，Wi-Fi 也断一次）

- **日志里看到的**（v168，一加 13 的 16.0.7）：18:20:35 `system_server` 的线程 `O_dfd_1` 在 `com.qualcomm.qti.Performance$SendGameLaunchBroadcast.run` 里调 `native_perf_get_feedback_extn`，没有实现，没人接。
- **为什么没有实现**：不是缺库，也不是载入失败。`/system_ext/lib64/libqti_performance.so` 在 ROM 里，zygote 只在 `ro.boot.hardware` 以 `qcom` 开头时才载入它，我们是 `ranchu`，所以从来没有载入过
  （两份日志里都没有载入它的那一行；代码看的是公开的 16.0.10，16.0.7 当作一样）。
- **为什么偶尔才崩**：别的调用都是反射来的，接得住，返回失败。只有这条自己开线程直接调：前一个画面还没停好就冷启动下一个应用时才走到。厂商本来有一道「见到 `ro.soc.model=vsoc_arm64` 就返回」，
  可我们开完机后要把那个属性改掉（`romsoc`，不改网页内核起不来），这道就不挡了。v167 的 PLR110 有同样的毛病，只是那次没碰上。
- **做法**：自己写的小库 `vinit/vmqperf.c`，把那个类的 17 个本地函数都接上，全部老实答「没有性能服务」（失败、默认值）。它顶在 `libcompiler_rt.so` 的位置上，zygote 预加载时一定会载入（日志里有）；
  原来的那个挪到没人载入的 `libqti_performance.so` 上，当它的依赖，里面的函数照样找得到。一个函数一个函数地登记，别的版本里没有的就跳过，那几个和以前一样。
  类和两个库都在才换，有一样不对就不动。日志里是 `vinit: rom perf ok`；启动参数 `vm.rom.perf=0` 退回以前的样子。
- **还有没有别的「类在、本地函数没有」**：扫了 16.0.10 框架和系统服务的 20 个 jar，有本地函数的类 445 个。会让系统服务死的只找到这一个。另有四个类在 ROM 的库里找不到实现
  （`OplusTpCompLog`、`OplusAcmUtils`、`ProcBridgeUtils`、`HeartbeatService.nativeMyIpqCreateHandle`），反编译的框架和系统服务里也没有找到别的类用它们；这不等于证明没有。

### 画面合成一直等 IDisplayColorFeature

- **谁在等**：`surfaceflinger` 的一个后台线程（厂商自己的四个之一），不是主线程，也不是画图的线程。18:22:24.860 起每秒一回，到日志完一共 50 回；用的是「一直等到有」的找法，所以不会停。
- **什么触发**：不是放视频、HDR、色彩空间，是**离开** YouTube 的播放画面。「清晰度」（Sharpness）有一张应用名单，切走时不管之前开没开成（这块屏是 QHD，它自己说了不开），都要去找屏幕的颜色服务把它关掉。
- **挡不挡合成**：没有看到。主线程一直在记日志；滑动每 100 次刷新少的新画面，之前（系统服务重来以后的 15 次）40.5 次，之后（41 次）14.1 次，合成造成的从 7.1 降到 3.1。前后做的事不一样，只能说没有变差。
  代码里看，它等的时候没有拿着主线程要的锁；但排在同一个线程上的别的显示功能会跟着停，停的是哪几个没有查。
- **做法**：开机时把 `/my_product/vendor/etc/multimedia_display_feature_config.xml` 里 `Sharpness` 那一项的 `enable` 从 1 改成 0，别的一个字节不动。它调的是真机屏幕的硬件，关了没有损失。
  表里没有这一项的（PLR110 就没有）不动。启动参数 `vm.rom.feature=0` 不关。没有提供假的颜色服务：别的功能看到它在，会以为屏幕真能调。
- **没有证明的**：厂商会从云端下发同一张表，版本更高时会盖过我们改的，那样又会等。真看到再说。

**请你这样看**：一加的系统开机后连着快点几个没开过的应用，看还会不会整个重来；放一段 YouTube 再回桌面。然后把日志发来，里面不该再有 `native_perf_`，也不该有 `Waited one second for vendor.oplus.hardware.displaycolorfeature`。
**万一开机停在开机动画反复重来**，在启动参数里写 `vm.rom.perf=0`。

## v168：换成新界面，v167 的功能都在里面（只在电脑上测过、看过截图，没有在手机上看过）

功能一样不少，换的是摆法：常用的几下能点到，改了设置当场看得到，开发用的都收到一处。底层只修了一处：Wi-Fi 不再一分钟断一次（见下一节），图形、网络和 v167 一样。下面 v167 的测法照样要做，里面写的是老位置，对着表找。

**请你这样看**

1. 装上，先别改什么。从首页开机、进画面，点右边的细把手出按键条，打开「工具」，再退出来。看换页时画面有没有黑一下、闪一下，手机图放大成画面那一下顺不顺。
2. 在画面里按住把手往里拖，看会不会和手机自己的「侧滑返回」抢。用手势导航的话重点看这条。
3. 开着时进这台的「设置」，把内存换一档。底部应该滑出「重启后生效」，点「撤销」就没了；再改一次，点「重启」，重开以后看是不是新的内存。
4. 还是这一页，点上面的「连接」，看「Wi-Fi」那几行。开着时把「联网方式」换成以太网，底部也应该滑出来，点「撤销」变回去。
5. 在底栏「设置」里搜「120Hz」，点第一条，应该到刷新率那一行，按返回还在搜索结果里。再搜「wifi」试一次。
6. 「设置 → 开发与测试」里随便开一项，退出来看「改动过的」有没有它，点「改回」。
7. 手机换成深色、把系统字号调到最大，各翻一遍首页、这台的页面、工具、设置、新建，看有没有挤在一起、被截掉的字。

哪一页不对，截个图发来就行。有空再试：导入一个刷机包、下载一个系统、把日志发给开发者。

**原来的东西现在在哪**（v167 和更早的测法里写的是老位置）

| 原来 | 现在 |
|---|---|
| 系统库 | 底栏「系统」 |
| ROM 检查、导入 GSI | 系统 → 导入系统，选一个文件，App 自己认 |
| 开发者选项 | 设置 → 开发与测试 |
| 附加内核参数 | 开发与测试 → 内核与启动 →「启动参数」（日志里还写「附加内核参数」，是同一个） |
| 跳过 bpf 加载、bpf JIT、详细开机日志、KernelSU 安全模式、虚拟电池、「不带写死的停用名单」 | 开发与测试 → 内核与启动 |
| 同址加速（七项）、同址逐项测试、厂商系统的新加速、收广播减半、fork 实验 | 开发与测试 → 加速 |
| 系统文件直接映射、多给内存、按余量丢缓存和先关后台应用 | 开发与测试 → 内存 |
| 渲染方式、触摸两项、跟着手机的屏幕刷新、锁定刷新率、**「厂商系统：跟上实际的刷新率」**（`fpsAdopt`） | 开发与测试 → 图形 |
| 测流畅度、记下每次滑动、**「滑动时推后诊断」**（`diagWait`） | 开发与测试 → 图形 → 测流畅度 |
| 实验室里的对比和基准，滑动测试、和真机对比、GPU 直通测试、内核能力、磁盘加密测速、网络诊断、性能探针 | 开发与测试 → 测试 |
| 远程实验室 | 开发与测试 → 远程测试 |
| 引擎与性能（运行方式） | 设置 → 运行方式 |
| 引擎与性能（GPU 直通、Vulkan） | 这台的设置 → 性能 |
| 归还内存、厂商系统减负、声音、电量 | 设置 → 更多 |
| **联网方式、Wi-Fi 名字、密码、按流量计费** | 这台的设置 → 连接 → Wi-Fi |
| SELinux（宽容、严格） | 这台的设置 → 系统 |
| 画面大小、清晰度 | 这台的设置 → 屏幕 |
| App 自己改的地方（自己试停掉的，一项一个开关） | 这台的页面 →「App 自己改的地方」；设置里搜「停用名单」也能到 |
| 自检（v167 起有 Wi-Fi 一项）、发日志 | 这台的页面 → 出问题了；自检在画面的「工具」里也有 |

**改了什么**

- **底栏三项**：设备、系统、设置。「实验室」和「引擎与性能」两页没有了。
- **首页**：一眼看到这台的画面、开没开着、它拿得到什么（定位、相机、传感器），下面一个大按钮。关着点图进它的页面，开着点图直接进画面。开着时圆按钮弹小面板：重启、关机。
- **第一次打开**：先写清要多少空间、下载多大、要不要停用子进程限制，再点「建第一台虚拟手机」，一路自己做到桌面。
- **画面**：右边一条细把手，点一下出按键条（返回、主页、多任务、截图、工具、重启关机），按住往里拖直接收起画面。别的都在「工具」面板里。
- **这台的设置**：屏幕、性能、系统、连接、数据，一页五段，上面点了就跳过去。**开着也能改**：要重启才生效的，底部滑出一条「重启后生效」，写着改了什么，能撤销。正在用的那份不动，重启时一起换上。改联网方式、Wi-Fi 名字和密码，连不上以后点「再试一次」，也在这一条里；「按流量计费」当场就改，不用重启。
- **新建**：一页选完系统、屏幕、内存、处理器，别的收在「更多设置」。「别的系统」能直接下载或导入，弄好回来，填过的都在。
- **导入系统**：通用系统和厂商刷机包都从一个地方选。「ROM 检查」查出来的三栏和报告就在导入页里。不能导入的写明原因，能复制。
- **没开起来**：先说停在第几步、可能是什么，再给「再开一次」「把日志发给开发者」，下面是停用模块、换个方式、回到快照、以前没开成的。
- **设置里能搜**：比如搜「120Hz」「省内存」「通知」，点了直接到那一行，那一行闪一下。
- **开发与测试**：分内核与启动、加速、内存、图形、测试五组。最上面列着「改动过的」，能一项一项改回，也能全部改回。
- 换页、面板、开关都有动效；手机系统里关了动画，这里也不动。

**没在手机上看过的**

- 全部动效；画面和页面切换时会不会闪；把手和侧滑返回会不会抢。
- 首页那张小图多久换一次、真画面接上时对不对得齐。
- 真下载、真导入、真关机卡住时的样子。电脑上开机用的是一段假程序，图是电脑画的。
- v167 的那些（电源键、Wi-Fi、网络、刷新率）装上以后也是头一回在新界面里用。

## v168 的另一半：模拟 Wi-Fi 不再一分钟断一次，日志不被刷屏冲掉（只在电脑上测过，没有在手机上跑过）

起因是 PLR110 的 v167 日志：Wi-Fi 连得上，但每次连上约 61 秒就断，过 0.4–2 秒自己连回来，一次开机断了四次。

**原因在我们自己的内核里**，不是安卓，也不是厂商的系统。`um_wifi` 说自己占着 36、40、44、48 四个频道（80 MHz），频道表里却只登记了 36。cfg80211 第一次看到一个频道 60 秒后，会检查正用着的频道合不合规，缺三个就不合规，于是自己断开（reason 3）；再连又算「第一次看到」，所以一直循环。
- 证据：照代码必然这样走；把内核原样的检查函数单独编出来，原来的频道表不过，补齐就过；日志里四次断开都落在内核定时器能到期的时刻，差不到 0.1 秒。日志没有直接写是谁断的。
- 推测：安卓 14、17 上也一样断（整个过程都在内核里），还没有日志。

**改了什么**

- **内核补丁 0192**：四个频道都登记上；断开那行多写是谁断的：`um_wifi: disconnected, reason 3, by kworker/…`，`kworker` 是内核自己，`wpa_supplicant` 是安卓。`check-wifi.sh` 加了这项检查，拿旧代码跑过不了。`net_device` 的布局没变。
- **断开时存一小段系统日志**：过 3 秒（正在滑最多再让 20 秒）取和 Wi-Fi 有关的那些行，最多 200 行（开头 140、最后 60），从断开前 5 秒起。每次开机存前三次，以后十分钟最多一次，关机重启时不存。名字、热点地址先遮掉。在完整日志的「Wi-Fi 断开时的系统日志」一节。
- **摘要多一节「Wi-Fi 断开」**：几次、每次连了多久、谁断的。
- **刷屏的不再冲掉别的**：那份日志最后一段有一半是一个应用的一个线程不停重试，最多一秒 8772 行。现在分享厂商系统的日志时，同一个线程一秒里同样的话只留 50 行，写明略去多少，前后各 5 MB 是略去以后再算的。摘要多一节「谁在空转」，点名一秒刷 500 行以上的线程。只管会写日志的，不写日志的空转看不出来。
- 摘要的「虚拟机整台停住」改叫「虚拟机有核停住」：内核一次记的是一个核，别的核照走。

**请这样测**：用 Wi-Fi 开机，到桌面后放着不动 5 分钟，存一份完整日志。里面不该再有「um_wifi: disconnected」（自己关 Wi-Fi、关机时有一条是正常的）；有的话看后面的 `by`。

**哪样不对，这样退回**：「联网方式」选以太网，就完全不走这块代码。没换新内核以前，也可以先这样避开断线。

**没做的**：让那个应用少空转。查域名失败后手机系统记 2 秒，这 2 秒里它不停重试，网络这边拦不住。要改得同时改两处（重复失败的域名慢慢答、发给别的 DNS 服务器的也由我们答），只改一处会让它几乎一直转。

## v167：电源键不再卡 5 秒，模拟 Wi-Fi，网络提速，刷新率记对，安卓 17 放视频（主力机的安卓 17 和 ColorOS 16 上都跑过，结果见 CLAUDE.md）

**请你这样测**（一加的系统最要紧；原版安卓 14 做第 2 到第 5 步，看看有没有变坏）

1. **电源键**：照常开机，附加内核参数留空，等虚拟机自己息屏。按工具栏的电源键，应当马上亮；亮着时按一下，应当马上灭。再连按 4 次，边按边点屏幕，看按键和触摸停不停。
2. **滑动**：关机再开。开完机先别进画面，等半分钟再进去，在桌面和应用列表里滑两分钟。
3. **Wi-Fi**：看状态栏有没有 Wi-Fi 图标、有没有感叹号，打开网页用一会儿；再把手机从 Wi-Fi 换成流量，等一分钟看还能不能上网。
4. **自检和日志**：在画面里点「工具」→「自检」，看「网络」和「Wi-Fi」两项；然后存一份完整日志。
5. **网速**：先就这样跑一次「和真机对比」（快速），关机，附加内核参数写 `vm.net=2` 再开，再跑一次，用十分钟网、下载一个大文件，再存一份完整日志。
6. 两份完整日志发来，写上哪一步不对。测完把附加内核参数清空。
7. **安卓 17**（有这一台再做）：放一个本地视频，再放一个网页里的视频，看画面、声音、会不会闪退。

有空再试的：SELinux 选「严格」开一次，重复第 1 步；虚拟机设置里「联网方式」选以太网开一次，和 v166 比一比；`vm.net=0` 开一次，再跑「和真机对比」。

**哪样不对，这样退回**（附加内核参数都是下次开机生效）

| 改了什么 | 退回 |
|---|---|
| 电源键不再等 5 秒（厂商系统） | 附加内核参数 `vm.prop.persist.sys.saupwk_test=false` |
| 模拟 Wi-Fi | 虚拟机的「设置」→「Wi-Fi」→「联网方式」选以太网 |
| 网络攒批收发 | `vm.net=0`（`1` 和不写一样，`2` 是网卡也一次收发一大段） |
| 跟上系统实际的刷新率（厂商系统） | 开关「厂商系统：跟上实际的刷新率」（`fpsAdopt`） |
| 滑动时推后诊断和 Wi-Fi 的定时检查 | 开关「滑动时推后诊断」（`diagWait`，0 = 到点就跑） |
| 只读的共享内存管得更严（补丁 0189） | `memfd_ashmem_ro=0` |
| 记下长停顿（补丁 0190，只记录） | `cohost_stall_log=0` |
| 安卓 17 媒体模块里的 libui | `vm.swcodec.ui=0` |

**电源键**（厂商系统）

- 系统的输入线程每次都要给厂商的诊断服务记一笔，那个服务我们没有，它等满 5 秒才放手，按键、触摸都排在它后面；连着按就一次接一次地等。厂商自己留了一个开关 `persist.sys.saupwk_test`，为真就跳过这一步，开机清单里替厂商系统写上 `true`，少的只有这笔记录。旧的导入不用重新导入。
- 看生效没有：日志里有 `[theia_saupwk] test return, don't write POWERKEY_InputReaderProcessKey`，摘要「我们缺的」里没有「按电源键要等 5 秒」那行（这次开机没按过电源键的不算数）。没生效是 `[theia_saupwk] prepare send key event by hidl`；`start saupwkProcessKey` 每次都有，不说明什么。生效了还是慢，是别的原因。
- 「我们缺的」里还会有一行「网络助手的服务（那个应用我们停了，一直有人找）」：停掉 `com.oplus.nas` 造成的，很轻，这一版没有处理。
- 开关是反汇编相近的公开包（16.0.10 的移植包）看到的，用户那份包里的库没有直接看，只对过日志里的字样一致。

**模拟 Wi-Fi**

- 虚拟机里看到的 Wi-Fi 是模拟的，走的还是手机现在的网络。名字随机（`Home-3F7A` 这样），不读手机自己连着哪个；没有无线信号，也不加密。
- **谁用：** 原版安卓 14、安卓 14 以上的厂商系统默认用；别的导入系统默认以太网，可以自己选。安卓 10 只能用以太网。
- **怎么做：** `vec0` 加 `wifi=1`，内核（`um_wifi`，补丁 0186–0188）把那块网卡变成 `wlan0`；到桌面以后 `GuestWifi.java` 用 `cmd wifi connect-network` 连上，以后系统自己连，App 每次开机核对，必要时再连。连上以后接着看着：手机换网络时、每隔十分钟、设置页开着时看一眼，断了又没自己连回来就再连。定时的那几眼给滑动让路（最多一分钟），也等别的测试跑完（最多十分钟）；开完机头一回连、手机换了网络不让。
- **连不上：** 再连一次 → 关开一次 Wi-Fi → 关掉 Wi-Fi、内核多给一块以太网卡 `eth2`。连续两次开机没连上，或者有一次连 `eth2` 都没接上，以后用以太网，设置页写原因、能点「再试一次」。整个过程可能要两三分钟。虚拟机里自己关了 Wi-Fi、开了飞行模式的，不去打开，你再打开时会认得；自检这时说「跳过」，不算网络坏了。虚拟机里开着 VPN 的，看的是 `wlan0` 有没有地址，不当成断了；开着 VPN 时不替你点「仍然使用」，关了再补。
- **带着它没开到桌面：** 先怪它：只去掉 Wi-Fi 自动再开一次，别的（GPU 直通、加速、直接映射）照带、也不记账。不带也开不到，就不是它的错，接着按原来的办法恢复；直到开到过一次桌面才再带上。用户等了 90 秒以上、或者已经看得出反复崩才停的也算；手机杀的、系统自己要重启的不算。到了桌面、正在连的时候虚拟机自己停了，也只记它一次。自己试、GPU 自检、两种模式对比这些测试用的开机不带 Wi-Fi。
- **手机用流量时：** 虚拟机里的 Wi-Fi 标成按流量计费（设置里能改）。vmnet 分配地址时就带标记，中途变了用 `cmd netpolicy` 改；从不计费变成计费，系统会断开重连一次。
- **安卓说「没有互联网」时：** 小助手 `KeepNet`（vmclip.jar）替用户点「仍然使用」，没有命令能做这件事。
- vmnet 的 DHCP 不再看网卡地址，一律给 `192.168.127.2`（`net/dhcp_patch.go`）：Wi-Fi 会换网卡地址，端口转发不能跟着断。以太网也一样。
- 看日志：`Wi-Fi：`（App）、`um_wifi: `（内核）、`vmnet: … DHCP：`（网络程序）。名字常见的几种写法、密码、热点地址写进日志前会隐去；少于 3 个字节的名字不隐，会和日志自己的词混在一起的名字不让用。

**网络**（原理和各档的数见下面「网络」）

- **手机 → 虚拟机慢**（真机上 v166 只有 24 MB/s）：平常开机就是网络程序自己攒批；`vm.net=2` 再让网卡一次收发一大段（内核补丁 0191，没开过机，所以默认不开）。电脑上下载 70 → 116 → 1238 MB/s；把信号和收包调到手机那么贵以后是 24 → 31 → 792，所以默认那一档在手机上多半只快一点。`vm.net=2` 那次日志里要有「网卡：和虚拟机说好一次收发一大段（vnet=1）」，没有就不算数。
- **一加的系统一直说没有互联网**（原因照代码和真机日志查到）：停掉厂商写死检测地址的那份资源包，改用手机当场试通的地址。虚拟机还是自己真的去连，手机没网时照样显示没网。原版安卓没有这一条。
- **手机网络解析不了的域名**记 10–30 秒，期间马上答「查不了」，不再每次等 4.5 秒；换网络就忘掉。它们本来连不上，现在也还是连不上。

**刷新率、诊断、日志**

- 起因是 PLR110（一加 Ace 6T，v166）那份日志：系统按 120 画，App 记成 60；我们自己的诊断撞在滑动上；丢帧率按 60 算，偏小。
- **刷新率，只管一加、OPPO、realme 的系统**：读不出系统实际的刷新率时，换显示服务再读，还读不出就把原文记一行。开完机画面不在前台时只读不写，不再把系统压到 60。没换成当场记一行，2 秒后再试，再不行等 30 秒，一共 3 次；还不行就让渲染器跟着系统的，回到画面时再试。没锁定时系统后来自己换了，不去改它，渲染器跟着它。原版安卓发的命令一字没变。看滑动记录里 `hz=` 第一个和最后一个数是不是 120。
- **诊断给滑动让路**：桌面诊断、网络诊断、第二次自动诊断，手指按着或离开不到 3 秒就往后推，最多推一分钟；自己点的照样马上跑。推后的网络诊断撞上自检或别的测试，这次就不做了。网络诊断只从已经收着的系统日志里挑联网检测那几行，不再把整份打印出来筛。
- **摘要多几节**：「手机的网络」是手机自己对 7 个网站各试一遍查域名、连接、加密握手，说出断在哪一步、手机上是不是开着 VPN 或代理，只写是谁家的，不写网址（路由器上的代理不一定看得出来）；「手机网络解析不了的域名」只写后缀和次数；「虚拟机整台停住」（后来改叫「虚拟机有核停住」）列内核记下的最长 5 次停顿。「滑动」一节发现刷新率记得不对时写明「不可信」，并给两个丢帧率：按记下的、按手机屏幕的（v166 那 13 次是 25.8 和 42–44）。
- **摘要放不下时**先缩这几节和时间空档、里程碑这类，「出错行」和「最后」一定留着。
- 桌面诊断的「内存」多了匿名内存最多的 15 个进程，只写进程名和 MB。
- **内核补丁 0189（默认开）**：封成只读的共享内存，私有的可写映射也拒绝，和真机的 ashmem 一样。旧网页内核（全局搜索带的那个）靠这个判断只读，判错了就自己退出。
- **内核补丁 0190（默认开，只记录）**：某个核停了 100 毫秒以上，过后记一行 `cohost: stall`，每秒最多 2 行，满 200 行后每分钟最多 2 行。

**安卓 17 放不了视频**

安卓 17 自带一份解码视频的模块（`com.android.media.swcodec`），里面也有一份 `libui`，和 v139 改过的系统那份一样：看到系统版本大于 35 就不认 gralloc 3，中止并报「gralloc-mapper is missing」。我们的底座只有 gralloc 3，所以一放视频，解码服务一申请画面缓冲就崩。安卓 14 的没有这个判断。**这是读镜像、反汇编得出的，还没有手机日志对上。**

- **改法**：开机时，等系统把模块挂好、解码服务和应用都还没起来，由 init 跑一个小程序（`vinit/swcodecui.c`）：拷一份、把那几处判断改掉、盖在原来的上面。镜像和模块文件不动。看的是正在用的那一份，所以压缩的模块、被应用商店更新过的模块也管得到。关机时先摘掉，不然模块卸不掉。
- **看过的版本**：17 的首个正式版改 3 处，QPR1、QPR2 各改 2 处，带不带谷歌套件都一样。15、16（首个正式版、QPR2）和一加 16.0.10 移植包里的都没有这个判断，不用改。
- **15 和更老的系统**什么也不加。16 会去看一眼，因为它以后可能装上 17 时代的模块更新。
- **日志**：`vinit: swcodec libui patch ok (改了几处)`，或者 `skipped (原因)`；认不出就一处也不改。诊断摘要会留住这一行。附加内核参数 `vm.swcodec.ui=0` 不改，和 v166 一样。
- **自检和诊断摘要**：放视频要用的服务（解码、读文件、播放）崩过会单独说一句；是上面这个原因时直接说明。
- **顺着软件解码这条路又看了一遍**（17 的三个版本，都是读代码）：沙箱放行的系统调用、内存分配用的 `/dev/dma_heap/system`、解码服务的登记方式、gralloc 3 上取 YUV 画面的办法，没找到别的会断的地方。真放一次视频才算数。
- **又拿真文件核对了三处**（17 QPR2）：
  - 加载路径：用官方 x86_64 镜像里它自己的 `linkerconfig` 配我们的 vendor 跑出来的配置，解码服务能从 `/vendor/lib64/hw` 加载 gralloc 3 的 mapper，也连得到安卓 14 的 VNDK。
  - 走哪条接口：框架清单里解码服务的 HIDL 接口只给 `target-level` 不高于 8 的 vendor，我们的是 7，所以会登记；默认也选 HIDL。**以后把 vendor 换成 9 以上的，这条要重看。**
  - 声音：mp4 里的 AAC，还有 MP3、FLAC，17 优先在应用自己的进程里解码，不走解码服务。所以有画面没声音、或者应用一放就闪退时，要看应用自己的崩溃，不是 `media.swcodec`。
- **请这样测**：开安卓 17，日志里应有 `swcodec libui patch ok`；放一个本地视频，再放一个网页里的视频。还不行就复制诊断摘要，看「原生崩溃」那一节。
- 离线测试（要 root，不开虚拟机）：`bash android/vinit/swcodecui-test.sh <17 模块里的 libui.so> [没有这个判断的…]`；`libui-test.sh` 现在能一次测几份 17 的，后面接 `--` 和没有判断的。两个都带改坏的反例。
- `sel-test.sh` 拿 17 的系统跑时，有两处不过，v166 也一样：电脑上的 `secilc` 太老，不认 17 策略里的 `nlmsg`；测试还在找 17 已经没有的一行 `sys.use_memfd`。所以 17 的严格模式整套规则没编过，只查了这个小程序的标签和域。

**还不知道的**

- 写这一节时都没在手机上跑过。后来在 PLR110 上开过一次（没带 `vm.net=2`）：Wi-Fi 能自己连上，但每分钟断一次，见上一节；补丁 0191 仍没有开过机。
- 一加两个系统上能不能自己连上 Wi-Fi；它们的「WLAN 助手」、Wi-Fi 自愈会不会弹窗或者断开它（反编译 OxygenOS 16.0.10 只看到没有别的网络可换时不断开，设备上没看过）；`eth2` 会不会被系统接管；5 GHz 那个频道系统肯不肯用。
- 选以太网开机时，新内核也不是和 v166 完全一样（见 `kernel/android.config`），要在手机上开一次比一比。
- PLR110 为什么从合成服务那里读不出刷新率，要等这次记下的原文。诊断拖慢了滑动多少，没有量过。

**更正**：PLR110 是一加 Ace 6T（系统自己报的名字），以前几节写成了「一加 15」，v165、v166 两节已经改过来。

## 组成

| 文件 | 作用 |
|---|---|
| `kernel/android.config` | 在 UML arm64 默认配置上加的选项：4K 页、binder、SELinux、cgroup v1、命名空间、userfaultfd、eBPF、netfilter…… |
| `kernel/build.sh` | 编译内核：`glibc`（云端 QEMU 测试）或 `bionic`（手机） |
| `tools/lpunpack.py` | 从模拟器镜像的 super 分区里拆出 system、vendor、product、system_ext、system_dlkm |
| `vinit/vinit.c` | 第一阶段启动程序：挂载各个分区（每个分区一个 ubd 磁盘），准备 /dev、/proc、/sys，换掉 vendor 的 fstab，交给 `/system/bin/init selinux_setup` |
| `tools/qemu-test.sh` | 云端测试：arm64 QEMU 模拟机里跑 UML 内核，启动安卓，记录日志 |
| `tools/pull-logcat.sh` | 从云端测试的工作盘里取出探针存的完整 logcat |
| `kernel/cloud-test.config` | 云端测试备选：单核 + UML 时间旅行（inf-cpu）。实测太慢，没用上 |
| `gfx/` | 图形通道的主机端：`vmgfx` 把官方渲染器 gfxstream 包起来，提供客户机 pipe 服务（见下面「图形」） |
| `net/` | 网络：`vmnet`（gvisor-tap-vsock 的用户态网络栈）当带 NAT 的路由器，见下面「网络」 |
| `kernel/ksu/` | KernelSU 的 UML 移植：`setup.sh` 编进内核（`ksu.config`，默认）；`KSU=lkm build.sh …` 编成各家的 `kernelsu.ko`（`family.sh`、`lkm.config`）；`KSU=0` 不要 |
| `vinit/sdcard.c` | 安卓 10 的 `/system/bin/sdcard` 的替身：用标准 FUSE 做 /sdcard（只在安卓 10 上用） |
| `vinit/bpfmaps.c` | 安卓 15 起接在 bpfloader 后面跑，把缺了会让系统程序 abort 的 BPF 表补成空的 |
| `vinit/swcodecui.c` | 安卓 17 放视频：媒体模块挂好以后，改掉它的 libui 不认 gralloc 3 的那个判断 |
| `vinit/mkstock.sh`、`tools/mkinitboot.py` | 原厂 init_boot 镜像（boot 镜像头 v4，ramdisk 里只有 `/init → vinit`） |
| `build-app.sh` | 把手机版内核（`libumlandroid.so`，LKM 版）、渲染器（`libvmgfx.so`）、网络（`libvmnet.so`）、`vinit.cpio`、原厂 `init_boot.img` 和各家 `kernelsu.ko` 放进测试 App（`bench/android`） |

内核补丁在 `../bench/uml/patches/`（两边共用）。

内核命令行里的 `vm.prop.<名字>=<值>` 由 vinit 追加到 vendor 的 build.prop（不改镜像），用于按运行环境调属性。
手机 App 用它设屏幕密度 `ro.sf.lcd_density=320`（镜像没设时安卓按 160 算，720 像素宽成了平板布局）
和 `qemu.hw.mainkeys=0`（WindowManager 给模拟器留的开关，打开系统导航栏）。
云端测试脚本会定时通过控制台 shell 打印服务状态和崩溃日志（`==探针==`）。

## 镜像

用 Android SDK 的 `system-images;android-34;default;arm64-v8a`（userdebug、只有 64 位）。
原版 `fstab.ranchu` 要求 /data 做元数据加密（需要主线内核没有的 dm-default-key），所以 vinit 换成不加密的 fstab。

## 手机上

测试 App 的第二个桌面图标「虚拟安卓」（`bench/android/.../AndroidVmActivity.java`）：
1. 「下载系统」：从 Google 官方地址下载上面那个镜像的 zip（705 MB，断点续传，校验 SHA-1），
   边解压边拆 super 分区（`AndroidImage.java`，和 `lpunpack.py` 逐字节一致），zip 拆完删掉，约占 1.5 GB。
2. 「启动安卓」：/data 是一个 8 GB 的稀疏空文件，第一次启动时安卓自己格式化（fstab 里的 `formattable`）；
   没有 metadata 盘，vinit 给 /metadata 一个 tmpfs。
3. 运行中：状态卡第二行是「第几步 · 运行多久 · 占手机内存」。「关机」让安卓自己 `reboot -p`
   （30 秒没关掉再强制停止），按过以后变成「强制停止」；「重启」让安卓自己 reboot，内核以退出码 99 结束，
   App 重新读 init_boot 再开机（安卓还没起来时就是停掉再开）。
4. 「设置」：处理器（1/2/4/6 核）、内存（自动或 2–6 GB，最多手机内存一半）、分辨率（720×1280 /
   1080×1920 / 1080×2340，渲染器在进程里只起一次，所以改了要重开 App）、DPI、运行时屏幕常亮、网络。
   都存在 SharedPreferences「vm」里，虚拟机运行中改不了。
5. 「设置 → 开发与测试」：启动参数、加速、内存、渲染方式和各种测试入口（v168 以前叫「开发者选项」，原来的东西挪到哪见最上面 v168 的表）。
6. 控制台：内核和 init 的日志；启动后控制台上有 shell，输入框可以敲命令。

需要在手机系统的开发者选项里打开「停用子进程限制」：虚拟机里每个进程在手机上都是 App 的一个子进程，安卓默认超过 32 个就杀。

## 云端测试的限制

QEMU 纯软件模拟比真机慢几十倍。安卓一次拉起几十个服务时，一个空的 `su 0 true` 要 38 秒，
netd 等 `iptables-restore` 回应写死 5 秒，必然超时退出，并连带重启 zygote。这是模拟环境太慢造成的，
在真机上验证。（试过 UML 时间旅行 inf-cpu 让超时不按真实时间走，但单核太慢，二十多分钟没有进展。）

现在的办法（CloudBC）：内核参数 `time_dilate=10`（补丁 0056a，只给云端测试用）让客户机里的时钟和定时器比主机慢 10 倍，
模拟机在安卓看来就快了 10 倍，netd 的 5 秒成了主机上的 50 秒；再加 `GFX=1`（qemu-test.sh / c3-run.sh 在云端主机上
起渲染器 vmgfx，见下面「图形」），surfaceflinger 不再崩。两样都开，经典开机在云端约 50 分钟到 `sys.boot_completed=1`，
zygote 只起一次、没有崩溃循环。日志里的秒数是客户机的时间，乘 10 才是主机上的时间。

## 图形

模拟器镜像的 gralloc、EGL、hwcomposer 全部通过 **goldfish pipe** 和主机上的渲染器说话，
没有渲染器 surfaceflinger 会 abort，并连带重启 zygote。所以照模拟器的结构做了两半：

- **客户机内核**（补丁 `0004-um-goldfish-pipe.patch`）：`/dev/goldfish_pipe_dprctd` 等杂项设备，
  每次 open 是一条 pipe，客户机写入 `pipe:<服务名>\0` 后就是数据流。所有 pipe 复用一条到主机的 socket，
  帧头 `{id, type(OPEN/DATA/CLOSE), len}`。内核命令行 `goldfish_pipe=<地址>` 打开（unix 路径、`@抽象名`、`tcp:主机:端口`）。
- **主机端 `vmgfx`**（`gfx/vmgfx.cpp`）：收帧、按服务名分发——`opengles` 交给 gfxstream 的 RenderChannel，
  `GLProcessPipe` 分配进程 id，`refcount`，`qemud:sensors` 按用户在隐私权限里的选择回答有哪些传感器（默认一个都没有）；
  `qemud:gps` 一直接受，没有允许就不给位置；`qemud:vmsens` 是 `vmsens.so` 说哪个传感器有 App 在用（v146）；`qemud:vmvib` 是 `vmvib` 说要振哪一下（v168）。
  渲染器用 EGL-on-EGL：手机上就是手机自己的 GPU 驱动，云端用 Mesa llvmpipe。

App 里 `libvmgfx.so` 在 App 进程内起渲染器，监听 `cacheDir/vmgfx.sock`，UML 子进程连过去。
云端测试用 QEMU 的 `guestfwd` 把客户机 `10.0.2.100:7000` 接到主机渲染器（`GFX_SOCK=… tools/qemu-test.sh`，
或者 `GFX=1` 让脚本自己起 `gfx/build.sh host` 编的 vmgfx）。云端容器里没有显示和 /dev/dri，Mesa 的 EGL 要
`EGL_PLATFORM=surfaceless`，否则渲染器找不到 GLES2 配置、起不来（`GFX=1` 已经带上）。

`gfx/build.sh host|android` 拉取固定版本的 gfxstream、打上 `gfxstream-android.patch`（让 CMake 支持以 Android 为主机），编译。

## 网络

手机上没有 root，建不了 tap 网卡，所以和模拟器的 slirp 一样在用户态做 NAT：

- **客户机**：UML 的 vector 网卡驱动（`CONFIG_UML_NET_VECTOR`），bess 传输——每个以太网帧是 unix
  `SOCK_SEQPACKET` socket 上的一个包。内核参数 `vec0:transport=bess,dst=<socket>,mac=5a:94:ef:e4:0c:ee`，
  安卓里是 `eth1`（UML 原本叫 `vecN`，补丁 0007 改成从 `eth1` 起编号：EthernetService 只认 `eth\d`，
  而模拟器镜像的 connectivity overlay 把 `eth0` 配成受限网络 `eth0;11,12,14;;`——没有 NOT_RESTRICTED，
  安卓永远不会把它设成默认网络，也就不会去要地址）。vinit 声明 `android.hardware.ethernet` 功能，
  EthernetService 才会接管 eth1（DHCP、设成默认网络）。
- 联网检测：安卓默认连 `www.google.com` 检测（国内不通，网络会显示「部分连接」）。App 在开机时用
  `settings put global captive_portal_*_url`（用 setsid 放进新会话，否则控制台的后台任务会被终端停住）换成 `connectivitycheck.gstatic.cn` / `www.google.cn`。
- 联网检测，OPLUS 的系统（只在电脑上查过代码、测过名单，待真机验证）：上面写的设置它不看。`/system_ext/overlay/NetworkStackOverlayCHN.apk`
  （国际版叫 `NetworkStackOverlay.apk`，包名都是 `com.google.android.networkstack.overlay`）给 `config_captive_portal_http_urls`、`…https_urls` 写死了
  `conn-service-cn-0x.allawntech.com`、`www.google.cn`、`www.googleapis.cn`；`NetworkMonitor.getProbeUrlArrayConfig` 里资源不空就不看设置，
  地址多于一个时走 `sendMultiParallelHttpAndHttpsProbes`，备用地址也不试。这份资源包是 static 的，`cmd overlay disable` 关不掉。
  PLR110 真机日志：那个手机网络一个都解析不了这几个域名，虚拟机就一直是没有互联网。
  现在用厂商自己的停包名单（`com.vm.net.xml`，`RomSlot.PORTAL_OVERLAY`）让包管理跳过它，资源变回空的，`NetProbe` 写的设置就生效。
  虚拟机照样自己真的去连、验证书；手机没网时照样是没网。看有没有生效：桌面诊断「减负」一节的「厂商写死的联网检测地址」，
  系统日志里 `NetworkMonitor: Starting on network` 后面的地址应该是「网络：联网检测用」那一个。
- 手机网络就是解析不了的域名：每查一次要等 3–4.5 秒，程序又反复查。`dns_patch.go` 把这种名字记 10 秒，到期再查还不行记 30 秒，
  期间马上答「查不了」（SERVFAIL，不是「没有这个名字」）。开始查它以后手机网络答出来过别的名字才算数，所以整个网络断一下不会连累好的域名；
  App 送来新的 DNS 服务器（换网络）就全忘掉，手机系统迟到的答案来了也忘掉那一个。
  日志里 `域名查不了：.cn 12 次…` 是从开机累计的次数，只写后缀（厂商自己的几个写主域名），诊断摘要有一节说明。
- vmnet 会记录前 12 个收发帧和 gVisor 网络栈的丢包计数（`net/framelog.go`），排查网络问题时看 `vmnet:` 开头的日志。
- **主机端 `vmnet`**（`net/main.go`）：gvisor-tap-vsock 的 gVisor 网络栈，网关 `192.168.127.1` 同时是 DHCP 和
  DNS 服务器；客户机的 TCP/UDP 连接换成 App 自己的 socket 发出去，域名用手机系统的解析器（cgo）。
  App 把它当子进程跑（`libvmnet.so`），标准输入关闭时自己退出。
- **一次收发多少**（附加内核参数 `vm.net=`，**待真机验证**）。真机（一加 13，v166）上手机 → 虚拟机只有 24 MB/s，反方向 165。
  电脑上查到的原因：不是窗口、拥塞控制、`SO_SNDBUF` 或丢包（逐个换过，都不变），是每 1500 字节一帧，网络程序就写一次、
  虚拟机的 CPU 0 就收一个 SIGIO、走一遍收包和 TCP，那一个 CPU 先满。三档：
  - `vm.net=0`：和 v166 一样（网络程序带 `-gso 0 -vnet 0 -bulk 0`）。
  - 不写，或 `vm.net=1`：gVisor 一次交下来最多 64 KB 的一大段，`net/offload_patch.go` 切成一帧一帧、一次 `sendmmsg` 发完；
    两边对拷的块在数据多时从 32 KB 长到 256 KB（`net/bulk_patch.go`），闲下来还掉。内核不用变。
  - `vm.net=2`：再给 vec0 加 `vnet=1`（内核补丁 0191）：每帧前面多 10 字节的 `virtio_net_hdr`，一大段不切，整个交过去，
    校验和也不算，两个方向都是。网卡连上后内核先问一句 `UMVNET1`，网络程序答应了才这样；内核老、网络程序老或者不答应，都退回一帧一帧。
    网卡每次打开都重新问（模拟的 Wi-Fi 关了再开、备用的 `eth2` 也一样），所以这一行日志会有好几次。
  - 网卡的 MTU 一直是 1500。加大 MTU 也快，但不如 `vnet=1`，应用看得见，虚拟机发的大 UDP 包到了外网还得再分片。
  - 用上没有，看日志里的「网卡：和虚拟机说好一次收发一大段（vnet=1）」。
- **量网速不用开虚拟机**：`net/build.sh host`，再 `sudo bash net/bench/bench.sh`。真的网络程序，另一头 `net/bench/umvec.c` 照 vector 驱动的
  收包节奏顶替虚拟机的网卡，跑的是「和真机对比」那几项。电脑上（4 核的云主机，中位数，MB/s）：

  | | 下载 | 上传 | 下载，信号和收包按手机的价钱加贵 |
  |---|---|---|---|
  | v166 的网络程序 | 70 | 247 | 24 |
  | `vm.net=0` | 69 | 262 | 24 |
  | 只开大拷贝块 | 68 | 233 | |
  | 只开切段 | 105 | 264 | |
  | `vm.net=1`：两样都开 | 116 | 255 | 31 |
  | 上一行，再在忙的时候关掉 SIGIO（没有做进内核） | 151 | 284 | |
  | `vnet=1`，拷贝块仍是 32 KB | 834 | 1686 | |
  | `vm.net=2` | 1238 | 1725 | 792 |
  | 对照：两头 MTU 9000，不带 `vnet=1` | 262 | 914 | 125 |

  最后一列是 `SIG_NS=10000 FRAME_NS=22000`：给每个信号、每一帧加上这么多，`vm.net=0` 就落到真机那样的 24 / 134 MB/s。它没有把拷贝也调贵，
  所以 `vm.net=2` 在手机上到不了这个数，只能说明 `vm.net=1` 在手机上多半不够、要靠 `vm.net=2`。
  往返没有变（中位数都在 0.20–0.21 毫秒）；网络程序常驻内存 29–31 MB，`vm.net=2` 约 35 MB；网卡接着不传东西时 5 秒用的 CPU 不超过 10 毫秒。
  200 条连接各传 1.5 MB 后闲着，常驻 53 MB（v166 是 64 MB）：大拷贝块歇 1 秒就还，大家轮着用。
  丢帧时（`DROP=10`，每一千帧丢十帧）传的内容仍然对，但要一大段一大段重传，下载反而慢（试了一次，v166 25，后两档 13–14 MB/s）；照代码看这条线平时不丢帧，虚拟机内核一时要不到内存才会。
- `net/build.sh` 拉取固定提交，用 NDK 编成安卓 arm64 程序。ICMP 不转发，所以虚拟机里 `ping` 不通，但不影响上网。

## 流畅度

画面下面的「测流畅度」：清零前台应用的帧统计（`dumpsys gfxinfo <包名> reset`）和 SurfaceFlinger 的 timestats，
10 秒后把慢帧比例、帧耗时分位数、合成统计、各进程 CPU 占用，以及 framestats 按阶段拆开的平均耗时
（主线程布局绘制、同步上传、发绘制指令、交换缓冲）打到日志的 `==流畅度==` 一段。
滑动期间还记下整机 CPU 忙闲（`/proc/stat` 之差）、按线程的 top，以及渲染器这边 opengles pipe 的统计
（`vmgfx_stats`：收发条数和字节、往返次数，每次往返主机耗时和客户机耗时）。
应用自己的帧耗时就超标，说明是虚拟机 CPU 慢；帧耗时正常但看着卡，问题在显示通道。

v29/v30 实测（4 核，桌面滑动）：每帧约 45～48 ms（50% 分位），按阶段：起步 28.6（主线程迟迟没开始画）、
等渲染线程 15.2、发绘制指令 14.7，而布局绘制只有 3.5、SurfaceFlinger 合成 9～12 ms——
Java 代码本身不慢，慢在线程调度延迟和 GL 指令经 pipe 的往返。

v31 实测（6 核，滑动期间按线程的 top）找到调度延迟的主因：三个模拟器服务连不上主机端（摄像头、基带、指纹模拟），
不睡眠地重试——摄像头 HAL 86%、指纹 HAL 的 binder 线程 96%、libgoldfish-rild 52%，白占两个多核。
vinit 禁用 `vendor.ril-daemon`；没打开相机时也停掉 `vendor.camera-provider-ranchu` 和 `vendor.camera-provider-2-7-google`，并从 VINTF 清单里去掉
（v146 起，命令行有 `vm.camera=both/back/front` 时留着 ranchu 那个：它经 `qemud:camera` 向渲染器要画面，每句都要在一秒内答，不能断开连接；画面由 `camframe.cpp` 转好，
用内核的 `GFPIPE_BLOCK`（补丁 0132）写进 `/dev/goldfish_address_space` 的那一块再答 ok）；把 `android.hardware.fingerprint` 声明成不可用
（指纹 HAL 按需启动，disabled 拦不住，只能让 system_server 不去要它）。OPLUS 的系统不认这一条指纹声明，见 `vinit.c` 的 `setup_root()` 里的注释。

v32 实测（4 核）：帧耗时中位数 48 ms → 24 ms，90% 帧 89 ms → 57 ms，「起步」27 ms → 9.8 ms，
滑动期间整机空闲 41%。剩下最大的一段是「交换缓冲」12 ms（其中取缓冲 7.2 ms）。

v33：基带 HAL 停了以后，vendor VINTF 清单里还声明着 9 个基带接口，电话服务一直等 `IRadioModem/slot1`，
servicemanager 每秒去拉起一次、init 每次找不到，日志每秒刷 3 行。vinit 的 `strip_hals` 把这些 `<hal>` 段
从 `/vendor/etc/vintf/manifest.xml` 删掉再盖回去。测流畅度时不再在滑动期间跑 top（v32 里它自己占了 0.8 个核），
改成测完后看 4 秒空闲时的线程，专门找空转的服务。

v33 实测（4 核）：基带刷屏没了，停手后没有空转的服务（除 top 自己外都在 0.4% 以下）。帧耗时和 v32 一样
（中位数 25 ms、90% 帧 57 ms），滑动期间整机空闲 50%——现在不缺 CPU，是一条串行链路上在等：
起步 10.8 + 等渲染线程 6.3 + 发绘制指令 6.5 + 交换缓冲 11.3（取缓冲 5.8）。

v34：UML 在 `arch/um/Kconfig` 里把 HZ 写死成 100（补丁 0008 改成 250，和 GKI 一样），起步 10.8 ms 正好一个节拍；
渲染器统计加主机耗时分布、最长一次，以及栅栏（客户机等 GPU 完成）从发起到放行的耗时，看取缓冲是不是在等栅栏。

v34 实测（4 核，250 Hz）：中位数 25 → 22 ms，90% 帧 57 → 38 ms，95% 帧 81 → 53 ms，10 秒画了 372 帧（v33 是 283），
卡顿帧 18% → 11%，起步 10.8 → 7.4 ms。栅栏放行平均 0.06 ms、最长 0.3 ms，取缓冲不是在等栅栏；
主机每次处理平均 0.37 ms、最长 7 ms，不是瓶颈。

v35：时钟再提到 1000 Hz（补丁 0008）。实测 4 核：50% 帧 22 ms、90% 40 ms、95% 57 ms，10 秒 381 帧，
起步 8.5 ms，和 250 Hz 一样，滑动时 CPU 空闲却从 48% 降到 37%（6 核那次更差：90% 53 ms、329 帧，
手机上的渲染器和虚拟机抢 CPU）。

v36：时钟退回 250 Hz；虚拟机进程（含各 CPU 线程和客户机进程对应的宿主进程）和渲染器线程在手机上
调到 nice -8（启动时临时调高 fork 它的线程，子进程继承）；流畅度结果里「起步」再拆成 vsync 晚到、
主线程醒来、处理触摸三段，并列出最慢 3 帧各段耗时。

v36 实测 4 核：每帧平均总耗时 26.1 ms（v35 是 31.8），起步 5.9 ms，其中 vsync 晚到 0.8、主线程醒来 4.9、
处理触摸 0.2；但 50%/90%/95% 帧 23/40/61 ms、10 秒 371 帧，和之前持平。最慢 3 帧（53～55 ms）
起步都在 20 ms 左右。

v37：内核补丁 0009，cgroup v1 允许有 CAP_SYS_NICE 的进程移动别的用户的线程（和安卓通用内核一样），
修掉 system_server 一直报的 AddTidToCgroup Permission denied：之前前台应用进不了 top-app 等分组。
打开 CONFIG_SCHEDSTATS，测流畅度时报桌面主线程、RenderThread、surfaceflinger 被唤醒后排队等 CPU 的时间，
并打印桌面所在的 cgroup。

v37 结果（4 核，开机后约 75 秒就测，后台可能还在忙）：cgroup 修好了，桌面在 top-app，自动诊断里没有
AddTidToCgroup 报错；但这次 50%/90%/95% 是 25/53/105 ms，只画了 233 帧，比前几次差。调度等待：滑 10 秒里
桌面主线程排队等 CPU 共 1364 ms（平均每次 0.97 ms），RenderThread 988 ms（0.65 ms），而 surfaceflinger
只有 4 ms（它是实时调度，会被直接推到空闲核上）。滑动时 CPU 还有 39% 空闲，普通线程却在排队：说明唤醒时没去找空闲的核。

原因：UML 没有 SCHED_MC，默认调度拓扑只有一层 PKG，不带 SD_SHARE_LLC，于是 sd_llc 是空的，
select_idle_sibling() 直接返回唤醒者或上次所在的核，即使那个核正忙、别的核闲着，线程也只能排在后面，
等时钟中断或负载均衡才挪走。

v38：内核补丁 0010，UML 启动多核前用 set_sched_topology() 把所有虚拟核声明成共享缓存的一层（MC，带
SD_SHARE_LLC），唤醒时就会找空闲的核。测流畅度多打印一行调度域，应为 `domain0 MC`（以前是 `PKG`）。
云端 QEMU 里多核内核开机正常、调度域为 MC；软件模拟下唤醒延迟本身很大，看不出快慢差别，要看手机实测。
（云端安卓启动测试用的是单核内核，cpuset 挂载失败是因为单核没有 cpuset，和手机无关。）

v38 结果（4 核，开机后约 3 分钟测）：调度域确为 MC。排队等 CPU 明显少了：桌面主线程 1364→908 ms（平均每次
0.97→0.58 ms），RenderThread 988→684 ms（0.65→0.49 ms）。帧数 233→298，50%/90%/95%/99% 为 23/53/85/150 ms，
比 v37 好，但仍不如 v34～v36（约 370 帧、95% 53～61 ms）。最慢的几帧 160～270 ms，都卡在 RenderThread
（「等渲染线程」「发绘制指令」各 100 ms 以上）；渲染器主机端最长 8 ms、栅栏最长 0.3 ms，所以不是手机这边慢。

v39：查这些 100 ms 以上的卡顿，并确认 v37 起变差是不是 cgroup 补丁造成的。
- 补丁 0009 加开机参数 `cgroup1_cap_nice_migrate`（默认 1），App 上新增「分组修复开/关」按钮，关掉就恢复主线内核的行为，可以前后对比。
- 测流畅度时用 su 打开 `kernel.sched_schedstats`，把三个被测线程的 /proc/TID/sched 清零，测完打印每个线程
  单次最长的排队、阻塞（D 状态）、睡眠、连续运行时间；并对比所有线程的 schedstat，列出滑动期间跑得最多、排队最久的线程。

v39 结果（分组修复开）：308 帧，50%/90%/95%/99% 为 24/61/105/200 ms。su 能用。滑动期间桌面主线程和 RenderThread
单次排队最长 20～24 ms、D 状态阻塞最长 4 ms、一口气运行最长 8 ms，所以 100 ms 以上的卡顿既不是排队等 CPU，
也不是在算，而是在睡着等别人（等主机渲染器的回复或 GPU 栅栏）。全系统线程排行没出来：v39 的临时文件由 root
创建，shell 读不了。

v40：主机回复和 GPU 栅栏都经过 goldfish pipe 驱动里唯一的接收线程 gfpiped，它以前是普通优先级，
中断来了也要排在忙碌的应用线程后面。补丁 0011 把它设成实时优先级（开机参数 `gfpipe_rt=0` 可关），
并加 /proc/gfpipe_stats：中断到 gfpiped 开始运行、gfpiped 交出数据到读的线程醒来、一次阻塞读睡了多久、
写满 socket 等了多久，各自的次数、平均、最长和分布。测流畅度时清零并打印；临时文件改由 shell 创建。

v39 对照（分组修复关）：275 帧，50%/90%/95%/99% 为 24/69/129/300 ms，不比开着好（开着是 308 帧、24/61/105/200）；
关掉后 system_server 又报 AddTidToCgroup Permission denied，桌面落在 foreground 而不是 top-app。所以 v37 起变差
不是补丁 0009 造成的，默认保持开。滑动时整机空闲只剩 28%（v34～v36 约 48%），帧却更少：比 v36 多花的 CPU
还没找到去处，v37 剩下的另一处改动是打开 CONFIG_SCHEDSTATS，v39 起测量期间还会打开 sched_schedstats。

v40 结果（4 核，开机约 4 分钟后测，负载 0.95）：至今最好——344 帧，50%/90%/95%/99% 为 22/32/46/113 ms
（v34～v36 是 23/40/61、约 370 帧；v39 是 24/61/105/200），整机空闲 43%，最慢 3 帧 72～80 ms（以前 300 ms 以上）。
gfpiped 已是实时优先级，中断到它开始处理：2234 次里 2137 次不到 0.1 ms（唯一一次 1 秒是统计起点的残留，v41 修了）。
「wake」「read」两项是 0：gfxstream 的客户机库用非阻塞读加 poll()，从不走阻塞读，统计没打到点上。
另外测量本身在滑动开头扫全部线程的 schedstat 花了 3 秒多（sh 跑了 908 ms）。这次比 v39 好，
有 gfpiped 实时优先级的功劳，也可能有开机后等得更久、后台已经安静的原因。

v41：补丁 0012 把「数据到了→被读走」和「读的线程开始等→拿到数据」改在真正读走数据的地方统计，
poll() 发现没数据就算开始等；SIGIO 时间戳每次读之前清掉，不再留下旧值。App 先做完测量准备、
再清零帧统计并打出开始标记，按钮变成「滑动 10」才开始计时，准备工作不再算进滑动的 10 秒。

v41 结果（4 核，开机约 6 分钟后测，负载 0.43）：再创新高——395 帧，50%/90%/95%/99% 为 20/26/30/57 ms，
卡顿帧 4.8%，整机空闲 52%，最慢 3 帧 32～38 ms。显卡通道：中断到 gfpiped 平均 39 µs、最长 3 ms；
数据到了到被读走平均 109 µs、最长 8 ms。但「读的线程开始等」仍是 0 次：查 gfxstream 客户机源码
（QemuPipeStream.cpp、qemu_pipe_guest.cpp），图形管道用 `O_RDWR | O_NONBLOCK` 打开，read() 返回 EAGAIN
就立刻再 read()，既不阻塞也不 poll()——等主机回复的整段时间 RenderThread 都在空转系统调用，
UML 里每次系统调用都很贵，这就是它 10 秒里跑了 3.3 秒 CPU、还和主线程抢核的原因。

v42：补丁 0013，显卡管道的非阻塞读在没数据时也睡着等到数据来（客户机库反正会一直重试），
开机参数 `gfpipe_nonblock_wait=0` 恢复旧行为，/proc/gfpipe_stats 多一行返回 EAGAIN 的次数。
App 上「分组修复」按钮换成「读等待开/关」（cgroup 补丁已确认没有坏处，固定开着）。

v42 结果（读等待开，4 核，开机约 5 分钟后测）：EAGAIN 0 次，读的线程等主机回复 2963 次、平均 0.54 ms、
最长 10.5 ms（超过 10 ms 的只有 1 次），主机回复不是卡顿来源。省下的 CPU 很明显：RenderThread 10 秒里
跑 3316 → 2232 ms，桌面主线程排队 920 → 568 ms，整机空闲 52% → 62%。帧耗时和 v41 持平：326 帧，
50%/90%/95%/99% 为 21/28/32/61 ms，卡顿帧 6.8%，最慢 3 帧 41～66 ms（帧数少一些主要看滑得多快）。
每帧平均 24.3 ms 里最大的两块是交换缓冲 10.1（取缓冲 5.4）和起步 6.1（主线程醒来 4.9）。

## KernelSU

内核里编进了 KernelSU v3.3.1（`kernel/ksu/`，和 GitHub Releases 上的管理器 App 同一版，内核报的版本号 32680）。

KSU 官方只支持真机内核，要 kprobes，钩子也按真机 arm64 的寄存器结构写。UML 两样都不一样，移植做了这些：

- **系统调用钩子**（`hook/um/syscall_hook.c`）：真机的系统调用表每项收一个 `pt_regs`，UML 的表是直接收六个参数的 `sys_*`。
  这里做一层转接：KSU 看到的表照旧按 `pt_regs` 调，挂钩的那一项在 UML 表里换成转接函数。
  「特定进程的特定系统调用转给 KSU」照搬官方做法：`sys_enter` 跟踪点改调用号，转到表里一个空位上的分发函数。
- **seccomp 顺序**（`bench/uml/patches/0014`）：UML 原来先跑跟踪点、后查 seccomp，跟踪点改过的调用号会被 seccomp 当成未知调用，
  装了 seccomp 白名单的 App（所有普通 App）会被杀掉。改成和真机一样：ptrace → seccomp → 跟踪点。
- **kprobes**：UML 没有。KSU 用它挂 `reboot`（管理器拿驱动句柄的入口），改成直接挂 reboot 系统调用；
  开机按音量下键进安全模式改用 `input_handler`（只认 KEY_VOLUMEDOWN，开机阶段结束就注销），
  App 把手机的音量键转给虚拟机（v55 起）。
- **改只读内存**（`hook/um/patch_memory.c`）：系统调用表和 LSM 表在只读段，临时 mprotect 成可写再改回去。
- 打开 `CONFIG_KALLSYMS_ALL`：KSU 运行时按名字查几个数据符号。

`kernel/ksu/ksutest.c` 是自检程序：走管理器的同一条路拿驱动句柄、读版本号。云端测试时用
`PROBE_EXTRA=<文件> tools/qemu-test.sh …` 经控制台传进虚拟机运行。

### LKM 模式（v51 起手机版用这个）

`KSU=lkm kernel/build.sh <flavor>`：内核只开模块支持（`kernel/ksu/lkm.config`），KernelSU 编成可加载模块 `kernelsu.ko`，
每家一个（`kernel/ksu/family.sh`，树外编译，对着同一个内核编译目录）：

| 家族 | 源码 | 认的管理器 | 补丁 |
|---|---|---|---|
| `official` | tiann/KernelSU v3.3.1 | `me.weishu.kernelsu` | `uml.patch` |
| `nova` | SukiSU-Nova/SukiSU-Nova v3.0.0 | `com.sukisu.nova` | `uml-nova.patch`（同一套移植；cpu_spoof 的 arm64 寄存器部分在 UML 上跳过；版本号钉死，编译时不联网） |

模块用到很多没导出的内核符号，编的时候 modpost 只警告（`KBUILD_MODPOST_WARN=1`），加载时 ksuinit 按 `/proc/kallsyms` 补上，
这和官方 GKI 的 LKM 一样。

Nova 的另外几样（v55 起）：

- **KPM**：内核里编进 KernelPatch（SukiSU 的分支，`kernel/kp/`，见下面「KernelPatch」），
  `uml-nova-kpm.patch` 让 Nova 的 KPM 桥在 UML 上调内核导出的 `kpuml_sukisu_call`。
  App 里带了 KernelPatch 自带的 4 个示例 KPM（`demo-*.kpm`），管理器的 KPM 页可以直接加载。
  `kernel/kp/test/kpmtest.c` 是自检程序（和管理器走同一个 ioctl）。
- **preinit**：模块要内核的 UAPI 头文件（`usr/include`），UML 没法 `headers_install`，`build.sh` 用 arm64 的
  `make headers` 拷过来；runner 在 `/system/bin/init selinux_setup` 那一步接管，跑完再交回真 init。
- **CPU 伪装**：`/proc/cpuinfo` 按真机 arm64 的格式输出（MIDR、BogoMIPS 抄宿主的，`bench/uml/patches/0017`），
  Nova 的 CPU_SPOOF 扩展调内核导出的 `um_arm64_spoof_cpu` 改它。

#### KernelPatch

KernelPatch 原本是贴在真 arm64 内核镜像上的。这里把它不依赖 libc 地编成一个目标文件（`kernel/kp/build-blob.sh`，
符号统一加 `kpumlkp_` 前缀），链进 UML 内核，内核里的 `kpuml.c` 在 `late_initcall` 时把它需要的东西（查符号、printk、
改代码段、当前任务等）一次交给它（`kpuml_ops`）。KPM 里的特权指令在加载时改写。改动在 `kernel/kp/patches/kp-uml.patch`：

- 判断「坏地址」原来要求最高位是 1（真内核地址），UML 的内核地址在 0x60000000 附近，改成只拒绝低地址和错误码。
- 手机版内核链的是 bionic，和 libc 重名的内核函数被改名成 `kernel_<名>`（`arch/arm64/um/bionic-syms.redef`），
  不带前缀的是 bionic 的。KP 和 KPM 按名字找内核函数（比如 `snprintf`）时先找 `kernel_<名>`，
  否则会调到 libc 的版本（v55 在手机上就是这样崩的，见下面 v56）。
- KP 加载 KPM 时只在 KP 自己导出的符号里找（不查内核 kallsyms）。真内核开了栈保护（`CONFIG_STACKPROTECTOR_STRONG`），
  用默认编译选项编的 KPM 会引用 `__stack_chk_guard` / `__stack_chk_fail`，这里由 KP 定义并导出（`kpside/uml_start.c`），
  守卫值由 `kpuml.c` 开机随机填。
- KPM 用 BL（只能跳 ±128MB）直接调 KP 导出的函数，真机上 KP 的内存紧挨内核。UML 的模块区（vmalloc）在物理内存后面，
  离内核代码好几 GB，会报 `overflow in relocation type 283`。所以 KP 的 8MB 内存池在 `setup_arch` 里物理内存刚建好时
  从紧挨内核的低端物理内存预留（`kpuml_reserve_pool`，`kp/setup.sh` 往 `um_arch.c` 挂一行）。UML 的物理内存整段可执行。
- KP 的 `setup_header`（版本、编译时间）原来是贴镜像时写进去的，UML 上在 `uml_start.c` 里开机填好，`ksud kpm version` 才有日期。
- KP 的 `reloc_data` 检查 16/32 位溢出时用 `(1 << len) - 1`，len=32 是未定义行为，gcc 编出来会把负偏移都当溢出，补丁里改成 `1ULL`。
- KP 的模块加载器不支持 GOT 重定位（上游也一样），KPM 要用 `-fno-pic -fno-pie` 编（`kernel/kp/build-demos.sh` 已加）。
  自己编 KPM 时如果加载报 `unsupported RELA relocation: 311`，就是少了这两个选项。

安装流程和真手机一样，App 当 bootloader：

- **init_boot 分区**：App 数据目录里的 `init_boot.img`（32 MB，虚拟机里 `/dev/block/by-name/init_boot`，可写），
  标准安卓 boot 镜像（头 v4，只有 ramdisk，lz4 legacy）。原厂的 ramdisk 里只有 `/init → vinit` 一个链接（`vinit/mkstock.sh`）。
  vinit 不挂它，只建 by-name 链接。
- **开机**：App 读 init_boot 的头，取出 ramdisk，前面拼上 APK 里的 `vinit.cpio`（vinit 本体），作为 `initrd=` 交给内核；
  内核按顺序解开两段。vinit 跟着 App 升级，不管 init_boot 修补过没有。
- **修补**：管理器（或 ksud）把 `/init` 改名 `/init.real`、放进 ksuinit 和 `kernelsu.ko`。开机时 ksuinit 先加载模块，
  再执行 `/init.real`（→ vinit）。已用宿主编译的 ksud 验证它认这个镜像、输出格式不变。
- **重启**（`bench/uml/patches/0015`）：UML 重启时原本原地重新执行自己（用同一个 initrd 文件），刷完 init_boot 不生效。
  内核参数 `reboot_exit` 让它改成退出码 99，App 重新读 init_boot 再开机（没到桌面就重启的，最多自动再开 3 次，见 v141）。

- **App 自己修补**（v83 起）：新建虚拟手机时选了 KernelSU，App 在关机状态下直接改 init_boot，和 ksud 的 LKM 修补结果一样：
  `/init` → `/init.real`，放进 `/init`（ksuinit，0755）和 `/kernelsu.ko`（0644）。ramdisk 写成不压缩的 newc cpio，
  头页从原厂镜像拷、只改 ramdisk 大小（`BootLoader.patchKsu`）。ksuinit 是 KernelSU 仓库 `userspace/ksuinit` 的 Rust 程序，
  `kernel/ksu/build-ksuinit.sh` 编成 aarch64 musl 静态（NDK 30 的 libc.a 自带一份 Rust std，链接会重复，所以不用 android 目标），
  每家一个放进 APK。单元测试 `BootLoaderPatchTest` 检查结构；云端用 `INIT_BOOT=.work/init_boot-apppatch.img tools/qemu-test.sh ...`
  开机：`ksuinit: Hello, KernelSU!` → `KernelSU: welcome ... me.weishu.kernelsu` → `init is init.real` → `vinit: 第一阶段开始`。
  管理器 App 还是要自己用「导入 APK」装。

管理器的「直接安装」：ksud 判断 GKI 用的是版本号（第三位要大于 5，还要带 `-androidNN`），
所以内核版本写成 GKI 的格式 `7.2.99-rc4-android14-vm`，直接安装就能用（云端验证过官方和 Nova 两家）。
App 的「一键安装」（在虚拟机里用管理器自带的 ksud `boot-patch -b /dev/block/by-name/init_boot --flash -m <kernelsu.ko>`）也还在。

UI 里的提示（v120）：`RootScreen` 在「管理器已装但 KernelSU 没生效」时出现一条提示，**主推 App 的按钮**（用 App 自带、按家族选好的 kernelsu.ko 跑 ksud `boot-patch`，
这条路径云端验证过）；管理器自己的「安装 → 直接安装」只写成「可以试，没验证过」——它按 KMI 匹配管理器内置 / 手选的 LKM，而这个内核的版本串没有小版本号，能不能匹配上没人看过。
提示里用检测到的管理器所属家族（装的是 Nova 管理器就用 Nova 的 .ko），并提醒「开机时连按过三下音量下是安全模式，正常重启即可，不用刷」。
状态卡和「打开管理器」下面各补了一句，`HelpScreen` 的 KernelSU 条目里也有。前提：内核版本串是 GKI 格式（见上）；管理器要和选的家族一致；
刷完 init_boot 后（选了重启才会）虚拟机退出码 99，App 重新读 init_boot 再开机（3 次开机不足 2 分钟就停）。
**待手机实测**：管理器真实界面里的叫法（「安装」「直接安装」）和它能否匹配这个内核，云端没看过；不一致就改 `RootScreen.ManagerHint` / `HelpScreen` 的文字。

### zygote 偶发崩溃（#64）

- **症状**：v59 手机上出现过一次：zygote 的 `poll()` 返回 -1、errno 不是 EINTR，Java 层是 `ZygoteServer.runSelectLoop` 抛 `RuntimeException("poll failed")`，zygote 退出。之后再没复现。
- **假设 1**：内核内部码 `-ERESTART_RESTARTBLOCK`（516）等没有被 `do_signal` 转成重启或 `-EINTR` 就回到用户态，bionic 把它当 errno，于是「-1 + errno 5xx」，不是 EINTR。补丁 `bench/uml/patches/0035` 为此加了警告 `um: syscall N returned -5xx to user space (comm, pid)`；`0049` 修了同址入口里「restart 被跳过」的一个路径。
- **假设 2**：stale PTE（`0038` / `0041`，见 `docs/cohost.md`），zygote 自己的页错乱、间接崩溃；0041 之后 30 次开机 0 次 stale。
- **现状：只做监控，没有根因**。v120 起诊断摘要的「崩溃线索」认这两类行：`to user space (`（0035 的警告，正常开机一次都不该有）和 `RuntimeException: poll failed`（只认带 RuntimeException 的原文：`epoll failed` / `ppoll failed` 在正常开机里也有，不算）；自动诊断（`VmEngine.autoDiagnose`）会多打两段「内核警告」「zygote poll」。
- **下次出现时怎么看**：崩溃线索里有 `to user space (` 就是假设 1，行里的 syscall 号（poll = 73、ppoll = 73、epoll_pwait = 22）和 comm 就是答案；没有就看 stale 计数（假设 2）。
- **何时关闭**：连续 30 次手机开机没有 `to user space (` 也没有 `RuntimeException: poll failed`。
- **下一步（要重编内核，这次没做）**：`to user space (` 真的出现，就在 `arch/um/kernel/process.c` 同位置多打 `regs->syscall`、信号待处理状态、`TIF_SIGPENDING` 和是否在 cohost 路径。

云端测试：`tools/qemu-test.sh` 也按这个结构跑（init_boot 分区、每次开机取 ramdisk、`BOOTS=<次数>` 允许虚拟机里重启），
`INIT_BOOT=<镜像>` 直接用修补好的镜像开机。

## 进度

| 阶段 | 状态 |
|---|---|
| 第一阶段（vinit）挂载分区、换 fstab | ✅ |
| SELinux 策略加载（permissive） | ✅ |
| init 第二阶段、ueventd、apexd 引导、linkerconfig | ✅ |
| `SetMmapRndBits`：UML 缺 `vm.mmap_rnd_bits`，init 直接重启 | 已修（补丁 0002） |
| cgroup v1 的 memory、cpuset 控制器 | 已修（`MEMCG_V1`、`SMP` + `CPUSETS`） |
| servicemanager、logd、vold、keystore2，/data 挂载 | ✅ |
| bpfloader：UML 没有 BPF JIT，缺 `bpf_jit_enable`，init 直接重启 | 已修（补丁 0003；程序走解释器） |
| bpfloader（安卓 16 GSI）：netbpfload 要求 `jited_prog_len` 非 0，失败后 init 约 27 秒处反复重启 | v121 补丁 0074 + 诊断 + 应急开关，**待手机验证**（见文末 v121） |
| 同址 fork 慢（创建进程 7.27 ms，cohost spawn 平均 4.43 ms） | v121：补丁 0075 拆分仪器 + 0076 自旋 / 绑核 + 0077 批量映射（后两项默认关，内核命令行开关），**待手机验证**（见文末 v121 fork） |
| apexd：/data 里的 APEX（含 ART）要 dm-verity | 已加 `BLK_DEV_DM`、`DM_VERITY`；云端模拟太慢，用 `vm.prop.apexd.config.dm_create.timeout` 放宽 |
| 32 个 APEX 全部激活（云端模拟要放宽 dm 超时） | ✅ |
| netd（按 android-base 补齐 netfilter） | ✅ 能起来；云端因模拟太慢超时 |
| zygote 进入 ART（`Using CollectorTypeCC GC`） | ✅ |
| /data 空文件由安卓自己格式化 | ✅ |
| 慢机器上 ueventd 冷启动超过 20 秒，apexd 等不到 loop-control | 已修（vinit 先建 loop-control、device-mapper） |
| 图形通道：客户机连上渲染器，surfaceflinger 起来 | ✅（云端 llvmpipe） |
| system_server | 在手机上验证 |

### v43：可选跟踪（找「主线程醒来」和「取缓冲」慢在哪）

v42 拆帧后剩两段最大：取缓冲平均 5.4 ms（RenderThread 等合成服务还回空闲缓冲），主线程醒来 4.9 ms（刷新信号时间戳到主线程开始处理这一帧）。
v43 把第一排第 4 个按钮改成「跟踪开/关」（读等待固定开着，v42 已确认它没问题）。打开后测流畅度时：

- 准备阶段用 `atrace --async_start -b 8192 gfx view input sched` 开始记录，再打开内核 `hrtimer_start` / `hrtimer_expire_entry` 事件；
- 停手先关 `tracing_on`，其它统计跑完后 `atrace --async_stop` 导出文本，在虚拟机里用 awk 统计：
  - 定时器迟到：`hrtimer_expire_entry` 的 now 减 `hrtimer_start` 的 softexpires，分时钟节拍、线程定时睡眠、timerfd（合成服务的刷新信号定时器）；
  - 唤醒到上 CPU：`sched_waking`/`sched_wakeup` 到 `sched_switch` 切进来，分目标核空闲/在忙，以及合计等得最多的线程；
  - 合成服务 `VSYNC-app` 计数变化到应用 `Choreographer#doFrame` 开始；
  - 各进程耗时最多的跟踪段（`tracing_mark_write` 的 B/E 配对，段名里的数字归一）。

跟踪本身有开销（应用每个跟踪段都是一次写 trace_marker 的系统调用），开跟踪时的帧数只用来看比例，不和不开跟踪的轮次比。

v43 实测（开跟踪，跟踪本身让内核态升到 56%、帧数掉到 198，只看比例）：

- 定时器准时：合成服务的刷新信号定时器（timerfd）平均迟到 40 µs、最长 0.26 ms；线程定时睡眠平均 65 µs。
- 空闲的虚拟 CPU 醒得快：唤醒到空闲核平均 44 µs 就上 CPU。唤醒到忙核的平均等 0.63 ms，其中 117 次超过 10 ms，这是抢 CPU。
  所以「UML 时钟/空闲核唤醒慢」这个猜想排除了。
- 刷新信号按时发出，但桌面 206 次 doFrame 里 139 次是 "resynced"（开始时已经晚了一帧以上）：主线程还在等上一帧
  （postAndWait 平均 20 ms，等 RenderThread）。
- 取缓冲（dequeueBuffer）开跟踪后仍是 5.6 ms，和不开时（5.4）几乎一样，说明它不随 CPU 变慢，是在等合成服务还缓冲。
  合成服务每帧 composite 15 ms，其中送显（HwcPresentDisplay）4.5 ms、合成器进程里的 present 2.9 ms。
- 原因：渲染器一直没开 gfxstream 的两个异步特性。
  - 没开 GlAsyncSwap，客户机没有原生栅栏，每次 eglSwapBuffers 都走 eglWaitClient，等主机 GPU 把这一帧画完。
  - 没开 AsyncComposeSupport，合成器用同步的 rcCompose：要等主机合成完、再贴到手机窗口（postImplSync）才返回。
    合成服务要等这一步做完，才把上一块缓冲还给应用。

### v44：渲染器异步交换 + 异步合成

第二排加「异步开/关」按钮，默认开。App 在启动渲染器前设 `VMGFX_FEATURES=GlAsyncSwap:enabled,AsyncComposeSupport:enabled`。

- 客户机看到 `ANDROID_EMU_native_sync_v2/v3/v4`，交换缓冲改用 goldfish_sync 栅栏（内核补丁 0004）。
- 客户机看到 `ANDROID_EMU_async_frame_commands`，合成器改用 rcComposeAsync，rcMakeCurrent、rcDestroySyncKHR 也不再等回话。

渲染器每个 App 进程只初始化一次，切换开关后要从最近任务里把 App 划掉重开才生效。日志开头会写「渲染器：异步/同步…」，vmgfx 日志也会写实际用的特性。

v44 实测（异步开，不开跟踪）：411 帧，50% 21 ms、90% 30、95% 38、99% 69，卡顿帧 6.3%。
v42 是 326 帧，50% 21、90% 28、95% 32、99% 61。
- 逐帧平均 22.1 ms（v42 24.3）：起步 5.0（主线程醒来 3.6，原来 4.9），交换缓冲 9.0（原来 10.1），其中取缓冲 4.5（原来 5.4）。
- 合成服务：averageFrameDuration 6.8 ms，missedFrames 0；栅栏改由原生同步走，滑动期间 1047 次，平均 0.31 ms。
- 往返从 2250 次增到 3025 次（帧多了），客户机每次耗时 1.29 → 0.99 ms。画面正常。

### v45：按调用统计往返

渲染器解析 opengles pipe 的指令流：开头 4 字节标志，之后每条是「指令号 + 总长」。
客户机停下等回话前发的最后一条指令，就记成这次往返的原因。
「渲染器统计」末尾列出往返最多的 14 种调用（次数/主机平均耗时），名字表 `android/gfx/vmgfx_opnames.h` 由 gfxstream 的 *_opcodes.h 生成。
另外，「排队最久的线程」过滤掉 tid 复用造成的离谱值（v44 出现过 TaskSnapshotPer 427156 ms）。

### v45 结果：异步开 vs 异步关（同一版本，各测一次）

| | 异步开 | 异步关 |
|---|---|---|
| 10 秒帧数 | 416 | 375 |
| 50/90/95/99 分位 ms | 20/29/36/65 | 20/27/32/53 |
| 卡顿帧 | 6.0% | 4.3% |
| 逐帧平均 ms | 23.6 | 24.4 |
| 往返次数 | 3183 | 3609 |
| 主机耗时合计 | ≈0.83 s | ≈1.34 s |

- 异步开时帧数多约 11%，但慢帧尾巴略差。两边都只测了一次，差距在手势和噪声范围内，异步算是小幅占优。
- 往返排行（异步开）：rcCreateSyncKHR 1316（每帧换缓冲的栅栏，要拿句柄，省不掉）、
  **glBufferDataSyncAEMU 1189**、着色器编译相关（glGetProgramiv/glGetUniformLocation/…，每次滑动约 14 个程序）。
- 异步关时 glFinishRoundTrip 652 次（每次 1.18 ms）+ rcCompose 332 次（1.05 ms）被异步模式换成了 rcCreateSyncKHR。
- 每次往返客户机侧约 0.9 ms，主机只占 0.3 ms，其余是 UML 里的唤醒和切换。所以减少往返次数比让主机更快更有用。

### v46：glBufferData 不再等回话

- gfxstream 主机原本写死了要报 `ANDROID_EMU_sync_buffer_data`。这样客户机每次 glBufferData 都走 glBufferDataSyncAEMU，要等主机回话。
  补丁改成：设了环境变量 `VMGFX_NO_SYNC_BUFFER_DATA` 就不报这个扩展。客户机于是退回老的单向 glBufferData，不用等。
- vmgfx 在 `VMGFX_FEATURES` 里认 `SyncBufferData:disabled`，见到就设上面的环境变量。
- App 的图形按钮改成三档，点一下换一档：
  - 「图形：省往返」：异步，加上 glBufferData 不等回话。这是默认档。
  - 「图形：异步」：等于 v44/v45 的异步开。
  - 「图形：同步」
- 预计每 10 秒少约 1100 次往返。

### v46 结果：省往返 vs 异步（各测一次，手动滑）

| | 省往返 | 异步 |
|---|---|---|
| 往返次数 / 10 秒 | 1947 | 2370 |
| 每个合成帧的往返 | 5.9 | 8.9 |
| glBufferDataSyncAEMU | 0（已消失） | 674 |
| 逐帧平均 ms | 21.2 | 26.3 |
| 其中取缓冲 / 等渲染线程 | 3.6 / 3.1 | 6.7 / 5.0 |
| 50/90/95/99 分位 ms | 20/28/32/73 | 21/31/40/101 |
| 滑动期间内核态 CPU | 40% | 35% |

- glBufferData 不等回话这条路能用，画面正常，往返按帧算少了约三分之一。逐帧耗时和各分位都更好。
- 帧数（261 / 186）不能拿来比：桌面主线程「睡最长」2.2 s / 4.6 s，说明 10 秒里有几秒没在滑。
- 慢帧尾巴（70–100 ms）几乎都是「发绘制指令」40–50 ms。同一时段每次滑动都有约 20 个着色器程序被重新编译、
  链接、查询（glCreateProgram 20、glGetProgramBinary 20、glGetProgramiv/glGetUniformLocation 等约 640 次往返）。

### v47：自动滑动

- 测流畅度改成由 App 自己往虚拟机触摸屏发手势，用槽位 9，不和真手指冲突：
  横向拖 300 ms（每 8 ms 一个点），停 450 ms，反方向再来，10 秒约 13 次。每次测的手势一样，结果可以直接比较。
- 按钮「自动滑 / 手动滑」可切回手动；日志里记「自动滑动：N 次翻页手势」。

### v48：内核带 KernelSU

内核编进 KernelSU v3.3.1（见上面「KernelSU」）。云端测试：开机正常（zygote、surfaceflinger 起来，没有 App 因 seccomp 被杀），
init 每次 exec、setresuid 都被 KSU 截到；自检程序 `ksutest` 普通用户和 root 都拿到驱动句柄，读出版本 32680。

手机上试：开机后在虚拟机里用浏览器从 KernelSU 的 GitHub Releases 下载管理器 v3.3.1 安装，打开应显示「工作中」、
版本 32680（内置模式，不是 LKM）。管理器必须是官方发布的那个（内核按签名认管理器）。

### v49：导入 APK

开机完成后点「导入 APK」，用系统的文件选择器选手机上的 APK，就装进虚拟机：
App 把文件拷进自己的 `files/vmshare/`，虚拟机里用 hostfs 挂到 `/mnt/vmshare`，再 `pm install`，装完删掉副本。
内核参数 `hostfs=<files/vmshare>` 把虚拟机能挂的主机路径限定在这个目录里。只支持单个 APK（.xapk/.apks 拆分包不行）。
云端测试：`SHARE=<目录> tools/qemu-test.sh …` 用同一个机制。

全屏：画面下面那排键里点「全屏」，只留虚拟机画面（按 9:16 放到最大，用上刘海区域），手机的状态栏、导航栏也藏起来；
右上角「退出全屏」或手机的返回手势退出。

### v49 结果 / v50

手机上 KernelSU 管理器 v3.3.1（用「导入 APK」装的）显示 Working、版本 32680-5、GKI（内置）模式。
v50：全屏时把主题自带的标题栏也藏掉（v49 漏了，盖住虚拟机状态栏）。

### v55：KPM、preinit、安全模式、CPU 伪装

见上面「KernelSU」。云端验证：直接安装两家都刷入成功、重启后加载；KernelPatch 的两个钩子装好（`rc: 0`）；
Nova 的 preinit runner 在 `selinux_setup` 接管后正常交回 init；安全模式的按键处理器注册成功；`/proc/cpuinfo` 是 arm64 格式。

### v56：修 v55 装了 Nova 后开机崩溃

手机上：装 Nova 的模块后，开机到 `ksud post-fs-data` 时内核崩溃（`__strlen_chk`，地址 0x18）。
ksud 开机时问 KPM 版本，KernelPatch 用 `snprintf` 拼版本号，而它按名字找到的是 bionic 的 `snprintf`（内核自己的那个改名成了
`kernel_snprintf`）。云端用的是 glibc 版内核（不改名）、也没有 ksud，所以没测出来。
改成按名字找内核函数时先找 `kernel_<名>`（见「KernelPatch」）。另外：日志开头的 App 版本号改成读安装包的，不再写死。

### v57：KPM 能加载

v56 手机上 KPM 页加载示例模块失败，日志里三个问题：

- `KP E unknown symbol: __stack_chk_guard / __stack_chk_fail`：UML 内核没有栈保护符号，现在由 `kpuml.c` 提供。
- `unsupported RELA relocation: 311`：示例 KPM 按默认的 PIE 编译，带 GOT 重定位，KP 加载器不支持；改成 `-fno-pic -fno-pie`。
- `ksud kpm version` 显示 `3584 ((efault))`：`setup_header` 是空的，现在开机填好版本和编译时间。

### v58：v57 的 KPM 还是加载不了

- 栈保护符号还是 `unknown symbol`：v57 加在了内核符号查找里，但 KP 加载 KPM 只查 KP 自己的导出表。改成 KP 自己定义并导出。
- kconfig 示例报 `overflow in relocation type 283`：KP 内存池离内核太远，BL 够不着。改成开机从紧挨内核的物理内存预留。

### v59：KPM 重定位误报溢出

v58 手机上栈保护符号找到了、模块也放进了新内存池，但三个示例都报 `overflow in relocation type 261`（PREL32）。
KP 的 `reloc_data` 里 `(1 << len) - 1` 在 len=32 时是 int 左移 32 位（未定义行为），gcc 编出来是全 1，
于是所有负的 32 位偏移（`.eh_frame` 指回前面的 `.text`）都被当成溢出。改成 `1ULL`（`kp-uml.patch`）。
另外核对了四个示例用到的重定位类型 KP 都支持、引用的符号 KP 都导出了。


### v60：导入系统（GSI）

「系统」按钮 → 导入系统镜像：选一个 GSI（通用系统镜像，例如 Google 官方 Android 14 `aosp_arm64` 的 zip），
App 把它变成 `files/gsi/system.img`，之后可以在「原版」和「导入的系统」之间切换。不分发任何镜像，只导入用户自己的文件。

- 格式（`SystemImport.java`）：zip（里面找 `system.img`、`system_a.img` 等）、`.gz`、`.xz`、Android 稀疏镜像，可以套娃；
  全零的 4 KB 块不写，结果是稀疏文件。super 镜像、lz4、7z、rar 给出明确的提示。只认 ext4 / erofs / f2fs。
- GSI 只换 system 分区：vendor、system_dlkm、内核、init_boot 还用原版的；GSI 自带 `/product`、`/system_ext`（在 system 里），
  所以只挂 5 个盘。导入的系统用单独的 /data（`files/gsi/userdata.img`），和原版互不影响；菜单里可以清空它。
- vinit 按超级块认文件系统类型（GSI 多是 ext4，原版是 erofs）。
- user 版 GSI（Google 的就是）：
  - init 会强制 SELinux enforcing，不管 `androidboot.selinux`。新内核参数 `selinux_permissive=1`（补丁 0018）
    让写 1 到 `/sys/fs/selinux/enforce` 不生效，导入的系统启动时 App 带上它。
  - init.rc 只在 debuggable 时启动控制台，也没有 `/system/xbin/su`。vinit 让控制台总是启动；没有 su 时控制台以 root 运行，
    并用 `ENV=/debug_ramdisk/vmconsole.sh` 定义一个 `su` 函数，App 的「su 0 …」命令照常可用。
- 内核打开 EROFS 压缩（lz4/lzma/deflate/zstd），有的 GSI 的 erofs 是压缩的。

### v61：界面重做

「虚拟安卓」原来是三排一样宽的调试按钮加一大段说明文字，改成：
- 标题栏（当前系统、核数、版本）+ 右上角「⋮」：复制日志、分享日志、使用说明、开发者选项（跟踪、自动滑、图形模式这些调试开关收在这里）。
- 没下载系统时一张「第一次使用」卡片（下载 + 停用子进程限制提示）。
- 状态卡片：状态灯（灰 未启动 / 琥珀 进行中 / 绿 完成 / 红 出错）、系统（点「更换」进导入菜单）、处理器分段选择、一个大按钮（启动安卓 ↔ 停止）。运行中系统和核数改不了，收起来给画面腾地方。
- 工具条：导入 APK、KernelSU、测速；「画面 / 日志」分段切换；日志是深色终端样式；虚拟机按键用代码画的图标。
- 跟随手机深浅色。配色和控件在 `Ui.java`。
- 云端截图：`bench/android` 下 `./gradlew testDebugUnitTest`（Robolectric 原生绘图），图在 `app/build/ui-shots/`。

### v62：同址内核 M1 原型

路线图阶段 2 的第一个门槛：客户程序的系统调用不经过宿主内核，直接进同一个进程里的内核，往返 < 1 µs。
原型在 `cohost/`（`m1.c` + `m1_entry.S`），App「⋮ → 同址内核测试（M1）」在手机上直接跑，不用开虚拟机：

- 改写：bionic 系统调用桩里的 `svc #0` 改成 `b 跳板`；跳板挨着改写点，存 x29/x30、`blr` 绝对地址进入口、回到 svc 的下一条。
- 入口和真内核一样：全部寄存器存进 pt_regs、切内核栈、切 TLS（tpidr_el0）、置「在内核里」软标志（代替真的屏蔽信号）、
  查系统调用表、出口检查待处理工作、全部恢复（内核改过的 x29/x30 写回跳板的存档）。
- 对照：原生系统调用；同一入口改用 rt_sigprocmask；seccomp 兜底（本进程 SIGSYS，给改写不到的静态程序、JIT）；
  现在 UML 的方式（SIGSYS + futex 叫醒另一个进程里的内核再等回复）。
- 正确性检查：返回值、sp、callee-saved 寄存器、参数寄存器、TLS 都原样回来。
- 还扫描手机的 libc.so：Google Android 14 GSI 的 bionic libc 可执行段里 224 处 `svc #0`，217 处是标准桩（`mov x8,#号; svc`）。

手机（OnePlus PJZ110，v62）：

| 路径 | 每次 |
|---|---|
| 原生系统调用 | 184 ns |
| **同址入口** | **27 ns**（M1 通过，比原生还快 6.8 倍：不进宿主内核） |
| 同址 + 真屏蔽信号 | 593 ns（所以用软标志） |
| 本进程 SIGSYS 兜底 | 2.0 µs |
| 跨进程 futex 一问一答，不自旋 | 76 µs（大头是睡下再被叫醒） |

手机 libc 可执行段 227 处 `svc #0`，221 处是标准桩。
v63 加一项「跨进程，先自旋再睡」（UML 现在就这么做，默认 `seccomp_spin=10`），量跨进程方式的下限。
v63 结果：先自旋再睡 2.45 µs，不自旋 79 µs。所以跨进程交接本身不贵，贵的是睡下再被叫醒。

### v64：交接计时和时钟 vDSO

M0 里虚拟机的系统调用要 52 µs，读时钟 30 µs，而交接的下限只有 2.45 µs。这一版先查清时间花在哪，再把读时钟改成不进内核。

**交接计时**（补丁 0019，`/proc/umlstat`）

- 内核这一侧和客户进程（stub）这一侧各记一份计数：自旋了几次、自旋中等到几次、睡下几次、发了几次叫醒。
- 各段平均耗时：
  - 等客户程序（客户程序运行加交接）；
  - UML 内核处理；
  - turnstile 锁；
  - 内存同步。
- 读这个文件得到上面的统计。往里写命令可以改设置：
  - `reset` 清零计数；
  - `policy N` 换自旋策略；
  - `spin N` 设自旋上限（微秒）。
- 自旋策略：
  - 0 是原来的：一次没等到就连续 16 次不自旋。
  - 1 是新的：按最近的命中率算，命中率在 1/8 以上就一直自旋；低于 1/8 时每 8 次试一次。
- 测速里，系统调用、读时钟、映射和解除映射、进程间往返这四项在两种策略下各跑一遍（「新自旋策略」行）。结果后面附上计数。

**时钟 vDSO**（补丁 0020）

- UML 的时钟源原来读宿主的 CLOCK_MONOTONIC。客户进程里没有宿主的东西，读时钟只能走系统调用。
- 新的时钟源读 CNTVCT_EL0（用户态可读）。内核每次更新时间都把快照写进 vDSO 下面的一页，这页只读映射进每个客户进程。
- vDSO 的 `__kernel_clock_gettime` 和 `__kernel_gettimeofday` 按快照外推，和真 arm64 的做法一样。支持这些时钟：
  - REALTIME、MONOTONIC、BOOTTIME、MONOTONIC_RAW；
  - 两个 COARSE。
  其他时钟照旧走系统调用。
- 宿主休眠：计数器在手机深睡时照走，宿主的 CLOCK_MONOTONIC 不走。时钟源减去累计的休眠时间：
  - 内核读时钟时，如果离上次核对超过 1 秒，就和宿主时钟比一次，多出来的算休眠，加到偏移里。
  - vDSO 遇到超过 1 秒没核对，就走系统调用，让内核先核对。所以休眠后第一次读时钟一定经过修正。
- time-travel 模式或计数器不可读时不启用：这页标成「关」，vDSO 全走系统调用。

云端核对时查出并修好两个问题，都已经并进 v64：
- **vDSO 的读者**：时间页原来是普通读取，编译器把字段读取挪出了序号校验的循环。读者和内核的时钟节拍撞上时，会把新的基准时间和旧的周期起点混在一起，单调时钟每个节拍往回跳 4 ms。现在改成 volatile 读取，并加编译器屏障，连读 20 万次不再倒退。
- **`/proc/umlstat`**（补丁 0021）：
  - 内核处理时间只统计中途没被切走的交接，多出一行 `kern_blocked`，记被切走（比如 poll 睡着）的次数；
  - stub 一侧的计数改成每次交接取走后清零。原来按每个地址空间的快照算差值，快照初始值不对。

**同址模式 C0 探路**（菜单「⋮ → 同址模式探路（C0）」，不用开虚拟机；设计见 `docs/cohost.md`）

在手机 App 的进程环境里，逐项验证同址模式要依赖的东西：

| 项 | 内容 |
|---|---|
| layout | 宿主地址宽度、空闲区，能不能留出 64 GB 的内核区 |
| shared | 数据段换成 memfd 共享映射后 clone(CLONE_FILES)：全局变量双向可见、文件句柄共用、memfd 里的代码经可写别名改了立即生效 |
| seccomp | 按发起地址放行：本程序代码段和宿主 vDSO 放行，别处变成 SIGSYS，在本进程处理；量一次往返 |
| thread | 不经过 pthread 的裸线程，换上自己的 TLS 块：系统调用包装、errno、时钟、信号栈都正常 |
| fault | 本进程处理缺页（SIGSEGV 里直接 mmap memfd），每次 1 页和 16 页；和原生缺页对比 |
| spawn | 映射了 1 GB 共享内存的进程新建宿主进程：clone(CLONE_FILES) 和 fork 各要多久 |
| tramp | 跳板放在 ±127 MB 处，经共享 memfd 页执行 |

云端 arm64 虚拟机里 7 项全部通过。

### v65：同址模式第一关（C1）的前三步

设计和步骤表见 `docs/cohost.md` 第 12 节。这三步都不改默认行为，你平常开机和 v64 一样。

- **内核搬到高地址**（补丁 0022）：内核从 0x6000_0000 搬到 0x50_0000_0000（320 GB）。同址模式要求客户进程的地址空间在内核下面，
  ART 要用的低 4 GB 也得留给客户。39 位地址的手机上，宿主自己的映射最低在 0x6f_b800_0000 左右，中间还隔着约 60 GB。
  - 链接时 kallsyms 报错：UML 宿主侧的 `__thread` 变量被 nm 当成地址 0～0x28 列出来，离内核太远，32 位偏移表放不下。现在跳过这种符号（它们本来就不是内核地址）。
- **内核镜像放进共享内存**（补丁 0023，启动参数 `kimage=shared`，默认关）：开机最早把内核的代码、数据、bss 拷进 physmem 的 memfd，再原地换成共享映射。
  以后 fork 出来的宿主进程看到的是同一份内核。开机自检：fork 出一个子进程写内核 bss，父进程必须看到。
  - 要在 `linux_main` 里、用宿主自己的栈做：`setup_physmem` 那时已经跑在 init_task 的栈上，那个栈在镜像里，拷完再换会把栈上后写的东西弄丢。
  - 默认关是因为换掉以后，宿主的 debuggerd 崩溃时找不到可执行文件、符号化不了。
- **借 CPU 给另一个宿主进程**（补丁 0024，启动参数 `cohost_test=N`）：同址模式的核心动作。CPU c 停下，fork 出的宿主进程（不共享地址空间）以 CPU c 和同一个任务的身份执行内核代码，再交回。
  - 逐次 fork：N 次，每次新 fork 一个。
  - 进程池：fork 一次，同一个借用方借 2000 次。来回一次的耗时就是同址模式里两个进程切换的代价。
  - 云端（glibc 版，39 位和 48 位宿主都测了）：全部以借出方的 CPU、`current` 运行，kmalloc 正常，写内核数据父进程看得到；不加 `kimage=shared` 时写不过去（对照组）。
  - 手机版（bionic 静态链接）主线程的 errno 等在镜像 bss 里，共享以后父子共用。这个测试里父进程一直等着，应该不受影响，但要手机实测。
- 云端回归：安卓带 `kimage=shared` 开机（结果见下）。
- **App**：开发者选项里加了「附加内核参数」，下次开机加在内核参数最后。

**请在手机上测**：⋮ → 开发者选项 → 附加内核参数，填 `kimage=shared cohost_test=20` 保存 → 开虚拟机 → 开机后 ⋮ → 复制日志，
发我里面 `Kernel image shared` 和 `cohost_test` 开头的几行（复制整份日志也行）。测完把参数清空，恢复平常的开机方式。

云端回归（带 `kimage=shared`，48 位宿主）：安卓开到和 v64 相同的探针点，zygote、surfaceflinger、servicemanager、vold、netd 都在运行
（云端模拟太慢，两个版本都到不了 boot_completed，30 分钟后被停掉）。

### v66：v65 的借 CPU 测试改用专门的宿主线程 fork

v65 发出后，用一个 bionic 静态小程序在云端 39 位宿主上查了：主线程的 errno 在 libc 的 `main_thread` 结构里，就在镜像 bss 中。
镜像共享以后，从主线程 fork 出来的进程会共用一个 errno。别的线程没有这个问题。

所以借用方改成由一个专门的宿主线程（spawner）fork，每次借 CPU 时借用方自己设置 CPU 编号。
测试多报一行：借用方的 errno 在不在内核镜像里（应该是 outside）。云端结果不变，errno 在镜像外。

v65 不用测了，直接装 v66，测法和 v65 一样。

### v67：在借用方里跑客户代码（C1.5a 原型）

`cohost_test` 多了一项：借用方进程里放三条客户指令（在客户地址上调 getpid），本进程的 seccomp 过滤器把「客户区发出的系统调用」变成 SIGSYS，
处理函数就在本进程里，按借来的任务调 UML 内核的系统调用表。这就是同址模式里系统调用的兜底路径。
云端：客户代码拿到的是客户任务的 pid（1），不是宿主 pid。手机上会量出这条路径每次多少微秒（对比现在 seccomp 模式的 52 µs）。

v65、v66 不用测了，装 v67，测法一样：附加内核参数 `kimage=shared cohost_test=20`，开机后复制日志，看 `cohost_test` 那几行。

### v68：借用方里实现客户地址空间（C1.4 原型）

`cohost_test` 再多一项：内核线程建一个新 mm，映射一页并写入客户指令（调 uname）。
借用方遍历这个 mm 的页表，把在场的页从 physmem memfd 直接 mmap 到同一客户地址（不经 stub），然后执行客户代码。
客户的 `svc` 通过 SIGSYS 进内核，`sys_newuname` 写的结果客户从自己的映射读得到；借用方写进客户映射的标记，内核也读得到。
这证明「每个宿主进程直接映射自己的客户页」两边看到的是同一份内存。云端 39 位宿主通过。

### v69：借用方里处理客户缺页（C1.6 原型）

再多一项：客户代码先读、再写一个从没碰过的页。两次都在借用方进程里收到 SIGSEGV，处理函数按借来的任务走 UML 正常的缺页处理，
再把新页映射进来（第二次是写时复制，覆盖旧映射），返回后客户指令重试成功。云端 39 位宿主通过。

### v70：借用方里收时钟中断（C1.7 原型）

再多一项：客户代码死循环，借出方每 1 ms 给借用方发一次时钟信号。每次内核都在借用方里以借来的 CPU 和任务运行，
第 5 次改写客户的程序计数器让它跳出循环（返回 42）。投递信号、切换任务靠的就是这一步。云端 39 位、48 位宿主都通过。

### v71：正式的系统调用入口（C1.5b 原型）

再多一项：客户代码先把自己的 TLS 寄存器（TPIDR_EL0）指向一个没映射的地址，再调 getpid。
入口处理函数先换回本进程的宿主 TLS（不换的话，内核读 CPU 编号就会读到客户的地址），把全部寄存器交给 UML 正式的 `handle_syscall`，
返回时把寄存器和客户的 TLS 原样还回去。云端 39 位、48 位宿主都通过；模拟器里比最简路径只多约 10%。

### v72：借用方里投递信号（C1.8 原型的一部分）

再多一项：客户代码切到自己的栈，装一个 SIGUSR1 处理函数，然后给自己发信号。内核在系统调用返回前把信号帧搭在客户栈上，
客户的处理函数运行完，用 rt_sigreturn 回到原来的位置。调试时发现宿主的信号帧会压在客户栈上、盖掉客户的信号帧，
所以入口处理函数改成跑在每个进程自己的备用信号栈上。云端 39 位、48 位宿主都通过。

### v73：一个完整的程序在同址模式下跑通（C1.9a，云端）

内核照常 execve 一个静态 glibc 小程序，然后整个程序在借用进程里运行：地址空间由 UML 原有的页表同步直接映射进来，
系统调用、缺页都在本进程里进内核，退出时把 CPU 交回。云端 39 位、48 位宿主都通过（20 次系统调用、35 次缺页，输出和退出码都对）。
调试中找到并修了两个问题（借用进程里内核代码碰到没映射的内核内存时的嵌套缺页；被杀的借用进程拿着锁导致整机卡死），
还确认了下一步必须改的布局问题（客户地址空间和内核 vmalloc 区重叠）。细节见 `docs/cohost.md` 的 C1 表。

这一项要用到测试程序，只在云端跑（参数 `cohost_exec=1`），手机上不用加。

### v74：同址布局（C1.4b）

新加启动参数 `cohost_layout=1`：客户程序的地址空间整个放在内核区以下（0x50_0000_0000 以下），内核的 vmalloc 区挪进内核区，
两者不再重叠——这是同址模式的前提。不加参数时布局和以前完全一样。云端安卓在这个布局下开机正常（各服务都起来了）。

手机上请测两项（测完把附加内核参数清空）：

1. 附加内核参数 `kimage=shared cohost_test=20`，开机后复制日志里 `cohost_test` 开头的所有行；
2. 附加内核参数 `kimage=shared cohost_layout=1`，看安卓能不能照常开机到桌面，复制日志里 `Co-hosted layout` 和 `Address space` 两行。

v65–v73 不用测了，装 v74。

### v75：复制日志带上开机前段

日志很长时「复制日志 / 分享日志」以前只给最后 10 万字，内核启动那一段（同址测试的输出就在里面）被裁掉了。
现在复制出来的内容最前面是「关键行」（`cohost_test`、`Co-hosted layout`、`Address space`、`Kernel image shared`、panic 等，不管在日志哪里出现），
然后是这次开机最前面的 4 万字，最后才是日志的最后部分。

v74 手机结果：`kimage=shared cohost_layout=1` 开机到桌面正常（39.3 秒 boot_completed，崩溃 0，网络和画面都正常）。

请装 v75，重测 `kimage=shared cohost_test=20`，复制日志发过来（最前面「==关键行==」那段就是要看的）。

### v76：同址模式下切换任务（C1.10）

同址模式下，一个程序在系统调用里睡着时，CPU 会交回内核进程去跑别的任务（这次是空闲任务和定时器），
定时器到点后再把 CPU 交回程序所在的宿主进程，程序接着跑。交接用共享内存里的「唤醒字」：先自旋一小会儿，等不到再睡。
云端 1 个、2 个虚拟 CPU 都通过（410 次跨进程切换，结果都对）；安卓在 3 个虚拟 CPU 下照常开机。
调试中找到并修了四个问题（任务的「家」设晚了、各进程的内核 vmalloc 映射不同步、入口用的栈别的进程看不到、
借用进程发 IPI 发不到内核进程），细节见 `docs/cohost.md` 的 C1.10 行。

**这一版也能在手机上测**：测试程序 cohost-hello 已经放进 App 的 initramfs。启动参数加
`kimage=shared cohost_layout=1 cohost_test=20 cohost_exec=2`，开机后「复制日志」，最前面的「关键行」里
会有 `cohost_test` 和 `cohost-hello` 开头的几行：退出码、跨进程切换次数，以及「200 次 50 µs 的睡眠每次实际多久」——
多出 50 µs 的部分就是两次跨进程切换加定时器误差。不加 `cohost_exec` 时和以前完全一样。

### v77：修 v76 同址测试后开机变慢

v76 手机实测：同址模式切换全部正确（410 次跨进程切换，结果都对），一次 50 µs 的睡眠实际 260 µs，
多出来的主要是两次宿主「叫醒睡着的进程」。但那次开机 48.6 秒，比平时 35–40 秒慢：测试程序跑完后，
内核 vmalloc 映射的同步日志还一直开着，而且内核进程的 4 个 CPU 线程各记各的进度，落后了就整段解除映射、再一页页补回。
v77 改成按进程记进度、不重放自己做的解除、只在有借用进程活着时记日志。

**测法和 v76 一样**：启动参数 `kimage=shared cohost_layout=1 cohost_test=20 cohost_exec=2`，主要看开机到桌面是不是回到 35–40 秒，
以及关键行里的结果是否照旧正确。

v77 手机结果：开机 48.0 秒，和 v76 一样，所以上面的猜测不是原因（改动本身没错，留着）。
内核最早打印的「Calibrating delay loop」只测宿主 CPU 快慢，在任何同址代码之前：v75 3887、v76 3297、v77 2906 BogoMIPS。
也就是说这两次手机本身慢了 15–25%（发热降频或调度到别的核），开机各阶段一起变慢，比例和 48/40 对得上。
定论还要一次对照：手机凉下来后，同一个 v77 先用 `kimage=shared cohost_layout=1 cohost_test=20` 开一次，再加上 `cohost_exec=2` 开一次，比两次的 BogoMIPS 和开机时间。

### v78：同址模式能抢占了（C1.10b）

以前借用进程只要一直算、不进内核，别人就拿不回这个 CPU：同一个 CPU 上的其他任务、到点的定时器都得等它自己停下。
发给这个 CPU 的核间中断（IPI）也会发到停着的内核线程那里，发送方可能一直等下去。v78 改了三处：

- 时钟跟着 CPU 走：谁在跑这个 CPU，谁的定时器就开着，所以借用进程跑程序时也会被时钟打断、该让就让；
- IPI 发给当前占着这个 CPU 的进程，换手时不会丢；
- 内核内存解除映射时，通知所有 CPU 同步（相当于 TLB shootdown），不会有进程拿着旧映射读到别人的新数据。

云端 1 个和 2 个虚拟 CPU 都通过：测试程序连续算 30 毫秒，同一个 CPU 上的内核线程照样能跑（以前是 0 次）。

**请你这样测**：启动参数还是 `kimage=shared cohost_layout=1 cohost_test=20 cohost_exec=2`，把「==关键行==」那段发过来，主要看三行：

- `C1.10b: guest spun 30 ms ...` 末尾是不是 `preempted, ok`；
- `C1.10b: ... 0 stale (ok)`；
- 开机到桌面正常，关键行里的 CPU 速度（BogoMIPS）和 boot_completed 时间也会显示。

### v80：KernelSU LKM 在手机内核上的符号绑定修好；第一阶段卡住时自己报位置

v79 用 KernelSU 修补过的 init_boot 开机，手机上卡在「vinit: 第一阶段开始」。云端（glibc 内核和手机同款 bionic 内核都试了，
带同样的 cohost_test 参数和 SukiSU-Nova 的 kernelsu.ko）都复现不了，能一路开到 init 第二阶段。查到一个只在手机版内核上才有的问题：

- 手机版内核链接 bionic，内核自己的 snprintf / sprintf / sscanf / strstr / strsep / strncasecmp / bsearch 为了不和 libc 撞名，
  改名成 kernel_<名字>。/proc/kallsyms 里于是用原名列出的是 **libc 的那份**。ksuinit 按 kallsyms 给 kernelsu.ko 绑未定义符号，
  结果模块里的 snprintf 等被绑到 bionic libc 上（libc 代码当内核代码跑），bsearch 干脆找不到（手机日志里的「Cannot find symbol: bsearch」）。
- 补丁 0029：只在 bionic 版里，kallsyms 看到的名字对调——kernel_<名字> 叫回 <名字>，libc 的叫 libc_<名字>。System.map 不变。
  云端用 v80 的手机内核 + Nova：不再有「Cannot find symbol」，第一阶段挂完全部分区、交给 init。

这不一定就是卡住的原因，所以 v80 还加了：内核的挂起任务检测和软锁死检测（20 秒，只打日志），vinit 在第一阶段多报两行
（分区列表、每个分区识别文件系统之前）。再卡的话，等 40 秒左右再复制日志，就能看到卡在哪一步、内核栈在哪。

### v79：同址模式能 fork / exec / exit 了（C1.8b）

v78 的手机结果：抢占、IPI、内核内存同步全部通过（30 毫秒里客户代码被打断 43 次，同 CPU 的内核线程照样跑了 24 次，
读缓冲区 272 次没有一次读到旧数据）。开机 42.8 秒、BogoMIPS 3526：四次开机放在一起看，开机时间跟着手机当时的快慢走，
v76/v77 变慢不是同址代码的问题。

v79 让同址进程能生子进程：

- fork 出的子进程有自己的宿主进程，写时复制、管道都对；
- 子进程里 exec 换程序，旧映射整个清掉、新程序同步进来；
- 进程退出、被信号杀死（段错误、非法指令、kill -9）都在自己的宿主进程里完成，宿主进程随后被回收；
- 客户程序自己的段错误、非法指令会变成发给它的信号，装了处理函数就进处理函数。

云端 1 个和 2 个虚拟 CPU 都通过：测试程序 fork 出 16 个子进程，16 个宿主进程全部回收，各项检查都对。

**请你这样测**：启动参数还是 `kimage=shared cohost_layout=1 cohost_test=20 cohost_exec=2`，把「==关键行==」那段发过来，主要看：

- `C1.8b: 16 forked children ...` 末尾是不是 `0 lost (ok)`；
- 下面以 `cohost_test:   | cohost-hello:` 开头的几行（程序自己的输出），每行末尾是不是 `(ok)`，最后一行是 fork + exit + wait 一轮多少微秒；
- `exit 42 (ok)`，开机到桌面正常。

### v83：界面整个重写（miuix）+ 多台虚拟手机 + 一键创建

- 界面换成 Compose + miuix（`bench/android/app/src/main/java/com/xycs/vmbench/ui/`），按设计稿的 18 张图：首页列表、新建两步、
  详情（开机中 / 运行中 / 已关机）、画面、设置、KernelSU、日志、App 设置、存储、开发者选项、机制测试、使用说明。
  运行虚拟机的部分从界面里拆出来成 `VmEngine`；每台的配置和文件在 `VmStore` / `VmConfig`。
- **多台**：`files/vms/vm<N>/` 各一台（`config.json`、`userdata.img`、`init_boot.img`、`logs/`），系统镜像共用。同一时间只开一台。
  「复制一台」按稀疏文件拷 /data。开机没完成就停的日志存进 `logs/fail-*.log`（留 10 份），日志页「历史」里看。
- **老数据**：第一次打开 v83 时，原来的 /data 和 init_boot 变成一台「主力机」，导入过 GSI 的再加一台「GSI 测试机」，原来的设置跟过去。
- **第一次打开**：欢迎页「一键创建」= 下载系统 → 建一台（原版 Android 14、官方 KernelSU）→ 开机，开机完成发通知、自动进画面。
- **画面**：竖屏且下面有黑边时，工具条（收起 / ◁ ○ □ / 更多）放在黑边里；没有黑边时右边缘一个小把手，点开竖着的工具条（4 秒自己收起）；
  横屏时左右两条。手机的返回 = 虚拟机的返回。「横屏」只转手机，虚拟机里的系统现在不跟着转（渲染器的大小开机时定了）。
- 前台服务（「后台常驻通知」）让切到后台时虚拟机不容易被杀；音量键给虚拟机；截图存相册 `Pictures/虚拟安卓`；「发文件」放进虚拟机的 Download。
- 截图测试 `UiShotTest`（Robolectric）：`./gradlew testDebugUnitTest`，图在 `app/build/ui-shots`。

### v84：同址模式能跑多线程了（C2 第一步）+ 修好 2 核偶发卡死

- 同址进程里开的线程（pthread_create）和创建它的线程住在同一个借用进程里，各占一个宿主线程；互斥锁、条件变量、pthread_kill、
  线程里 fork、posix_spawn 都对，线程退出后宿主线程回收。vfork / posix_spawn 暂时当 fork（见 `docs/cohost.md` C2.1 行）。
- 修了 C1 起就有的 2 核偶发卡死（云端约每 3–6 次开机一次）：内核在关中断、拿着锁时碰到还没映射的内核内存，缺页处理完把中断打开了，
  或者又去拿同一把锁，自己等自己（补丁 0031）。修完云端 2 核连跑 10 次、1 核 3 次、3 核 4 次全过。
- 手机内核是 bionic 版，线程的宿主 TLS 走 bionic 那条路，云端测不到，要看手机。

**请你这样测**：「开发者选项 → 同址模式测试」打开，开机，把日志「==关键行==」那段发过来，主要看：

- `C2: 9 threads got a host thread ...` 末尾是不是 `(ok)`；
- 以 `cohost_test:   | cohost-hello: threads:` 开头的几行（4 线程互斥加、条件变量来回每次多少微秒、2 线程同时空转是单个的百分之几、
  pthread_kill、线程里 fork），每行末尾是不是 `(ok)`；
- `C1.8b` 那行还是 `0 lost (ok)`，`exit 42 (ok)`，开机到桌面正常；
- 最好开两三次，看会不会卡在开机途中（以前 2 核以上偶尔会）。

### v85：同址模式下 busybox sh 跑测试集（C1.9）

v84 的手机结果：8 个虚拟 CPU，bionic 版的线程一次就对（9 个线程全对、2 个线程同时空转是单个的 190%），开到桌面、崩溃 0。

v85 在同址测试最后多一步：用 busybox sh 跑一套 31 项的测试脚本（`cohost/cohost-sh.sh`）——管道、命令替换、子 shell、后台任务、kill、trap、
SIGPIPE、文件读写、gzip、真的程序 exec 和段错误退出码、挂 /proc 看每个命令自己的内存映射。sh 和它起的每个命令都是同址进程。
云端 1、2、3 个虚拟 CPU 共跑 5 次，31 项全过，每次 147 个子进程、76 次 exec，0 丢失。

另外：开发者选项里的「同址模式测试」打开、额外参数里又写了同样的参数时，开机参数只加一份。

**请你这样测**：和 v84 一样（「开发者选项 → 同址模式测试」打开，开机，发「==关键行==」），主要看：

- `cohost_test:   | busybox sh: 31 checks, 0 failed` 和下一行 `test suite exited 0 after … ms (ok)`（手机上应该几秒）；
  有没过的项会在前面打一行 `FAIL 名字: want [...] got [...]`；
- `C1.8b: … forked children …` 末尾 `0 lost (ok)`，`exit 42 (ok)`，开到桌面正常。

### v121：GSI（安卓 16）约 27 秒处反复重启——诊断、补丁 0074、应急开关（只编译，没开过机）

v120 手机日志：导入的安卓 16 GSI 在约 27 秒处整机重启，到不了 zygote。链条（推断，细节和置信度见 `docs/gsi-and-fork-plan.md`）：
init 的 `exec_start bpfloader` 跑 netbpfload → `loadAllObjects()` 失败（最可能：安卓 16 的 `validateProg()` 看到 `jited_prog_len == 0`，UML 只有解释器）→
`sleep(20)` 后退出码 38 → `bpfloader` 服务带 `reboot_on_failure` → init 重启整机 → 补丁 0015 以状态 99 退出 → App 重拉虚拟机。**这次没有在云端开机验证任何一条**，
下面三项都是「手机上看日志确认」。

1. **诊断（不改行为）**：诊断摘要多一节「bpf 加载」（`LogDigest.Bpf`）：收 `NetBpfLoad / LibBpfLoader / bpfloader / Kernel eBPF JIT / CRITICAL FAILURE /
   reboot_on_failure / bpfloader-failed / sys.powerctl / bpf.progs_loaded` 的行（内核控制台里 init 写 `/dev/kmsg` 的行，所以反复重启、到不了开机完成也有），
   单独一行 `bpfloader exit code：38 ×N`（连同「38 = loadAllObjects 失败」的说明和 init 等了几秒）、`根因线索`（Kernel eBPF JIT failure ×N 和第一个路径）、
   `init 因 bpfloader 重启：是 / 没看到`、`bpf 加载成功的迹象`、应急开关状态，后面是头 5 行和最后 8 行原文。开机完成后的自动诊断（`VmEngine.autoDiagnose`）也多抓 dmesg 里这些行和 `bpf.progs_loaded` / `init.svc.bpfloader`。
2. **内核补丁 0074**（`bench/uml/patches/0074-um-bpf-report-nonzero-jited-len-without-jit.patch`）：`bpf_prog_get_info_by_fd()` 在「复制 JIT 镜像」的块**之后**，
   对没有 JIT 的程序（`!prog->jited`）把 `jited_prog_len` 报成 `bpf_prog_insn_size(prog)`；`prog->jited` / `bpf_func` / 解释器 / `bpf_jit_free` 都不碰，也不导出任何镜像字节。
   守卫 `CONFIG_UML && !CONFIG_BPF_JIT`。**运行时开关**：内核参数 `um_bpf_jited_len=0` 关掉（默认 1），客户机里也可 `echo 0 > /sys/module/kernel/parameters/um_bpf_jited_len`。
   默认开的理由：只有安卓 16 的 netbpfload 看这个数，安卓 14 的 `/system/bin/bpfloader` 里没有 `jited_prog_len`（只有两个 sysctl 路径字符串），开机路径不变；不开则 GSI 必然重启。
3. **应急开关 `vm.bpf_skip=1`（默认关，不是修复，不会自动打开）**：vinit 把 init 的 rc 里 `exec_start bpfloader` 换成 `setprop bpf.progs_loaded 1`（A16 在 `init.rc`，A14 在 `bpfloader.rc`，两个都试；
   找不到只记日志「没有跳过」）。开发者选项 → 开机参数 →「GSI 应急：跳过 bpf 加载」（带确认框，只管下一次开机、开机后自动关掉，因为它对所有虚拟机生效）；也可在「附加内核参数」里写 `vm.bpf_skip=1`（写 `vm.bpf_skip=0` 压过开关）。
   代价：没有 bpf map / prog，联网多半不可用、system_server 可能反复崩溃。只在装了 0074、日志里仍是 `bpfloader exit code：38` 且**没有** `Kernel eBPF JIT failure` 时才用。

**请你这样测（手机）**：先把「GSI 应急」保持关，开 GSI，开机失败后复制诊断摘要，看「bpf 加载」一节：
- `Kernel eBPF JIT failure` 没了、`bpfloader exit code：0`、有 `Loaded total objects took N ms` / `bpf.progs_loaded=1`、没有 27 秒重启 → 0074 起作用，再看后面还卡在哪（zygote / system_server）；
- 仍是 `38` 且有 `Kernel eBPF JIT failure` → 0074 没生效（内核没更新？附加内核参数里有 `um_bpf_jited_len=0`？这一节会标出来）；
- 仍是 `38` 但没有 JIT 的行 → 失败原因是别的（verifier / BTF / kfunc，看相关行里的 `BPF_PROG_LOAD`、`LibBpfLoader`），这时才试「GSI 应急」；
- 手机上要对照原版 Android 14 能照常开机（0074 不能改变它）。

### v121 fork：把 cohost 一次 spawn 的 4.43 ms 拆开量、再加三个默认关的小开关（只编译，没开过机）

v120 手机：创建进程 7.27 ms（原生 289 us），`/proc/umlstat` 里 cohost 每次 spawn 平均等 4.43 ms（最大 28.8 ms），但分不出是宿主 clone 内核进程、冷唤醒还是新进程自己的起步。细节和判据在 `docs/gsi-and-fork-plan.md` 第 7 节。

1. **补丁 0075（只加仪器）**：`/proc/cohost` / `/proc/umlstat` 把一次 spawn 拆成 抢锁 / 叫醒 spawner / 宿主 clone / ack 叫醒 / clone→起跑 / borrower 初始化 / 入口准备 / 首次同步，
   各给合计和最大；再加内核进程宿主 VMA 数和页表（`kproc`）、宿主 mmap 次数（`tlb_mmaps`）。vmperf 在 fork 两项前后读它们，诊断摘要 `==M0 对比==` 里多一块「同址 fork 拆分」。
2. **补丁 0076（默认关）**：`cohost_spawn_spin=<us>` spawn 握手两边先自旋再睡 futex；`cohost_spawn_cpus=<掩码>|-1` 只把 spawner 线程绑到最快的核。
3. **补丁 0077（默认关）**：`um_tlb_batch=1` 同址用户 mm 里物理连续的页合成一次宿主 mmap（逐页清标记的顺序没变，证明见文档）。
4. **构建选项（没打开）**：`VMAP_STACK=0 build.sh …` 编一个不用 vmalloc 内核栈的内核（`-novmap` 后缀），默认构建不变。
5. **App**：开发者选项 → 开机参数 → 「fork 实验：spawn 自旋」「fork 实验：spawner 绑大核」（两个分开开）「fork 实验：宿主 mmap 批量」，默认关，补的就是上面的内核参数（附加内核参数里写同 key 的优先）。审查后的修正（补丁 0078、一次性的 GSI 应急开关等）见 docs/gsi-and-fork-plan.md 第 8 节。
6. **没做**：模板 borrower / 进程池，只写了设计和风险（`docs/cohost-fork-pool.md`）。（模板在 v128 做了，进程池仍没做。）

**请你这样测（手机）**：全关先开机跑一次 M0，看摘要里「同址 fork 拆分」哪一段最大，再按文档的决策表挑开关；每个设置至少三次开机，数字每次差 15–25%。

### v125：备用机（骁龙 8 Gen 2）zygote 反复段错误、卡在开机动画——补丁 0079（只编译，没开过机）

v123 备用机日志（2026-12-16，安全模式，8 核）：`zygote64` 的「Jit thread pool」线程在 `__clear_cache+120 ← art::FlushCpuCaches ← art::jit::JitMemoryRegion…`
段错误，25–513 秒之间 79 次，init 每次都重启 zygote，永远到不了桌面。

1. **根因**：官方 A14 镜像里的 `libartbase.so` 反汇编，崩溃地址 `0x5f2c0` 就是 `ic ivau, x9`（让指令缓存失效）。这条指令缺页时 CPU 总是把 `ESR.WnR` 报成 1（「写」），
   另用 `ESR.CM` = 1 表明「这是缓存维护，不是写」；arm64 原版内核用 `WnR && !CM` 判断，UML 只看 `WnR`。JIT 从可写映射写代码、再对**只读可执行**的那份映射做缓存维护，
   那一页宿主还没映射 → 缺页 → 被当成「写只读页」→ `SIGSEGV`。ART 自己有绕开这个缺陷的办法，但只在内核低于 3.12 时用，我们报的是 7.2。
   主力机没事，推测是它的 CPU 不需要 `ic ivau`（`CTR_EL0.DIC` = 1，`__clear_cache` 会跳过），**还没有核对**（下面第 2 条的自检会打印）。崩溃的 `si_code` 当时没抓到。
2. **补丁 0079**：判断集中成一个宏 `UM_ESR_IS_WRITE()`，seccomp / ptrace 模式和同址模式的两个缺页入口都用它，**两种模式都修**。没有开关：只把误判的「写」改回「读」。
   自检：`cohost-hello` 新增 `icache` 项（没碰过的、变旧的只读可执行页上做 `dc cvau` / `ic ivau` / `__clear_cache`，再执行刚写的代码；真的写、`PROT_NONE` 页仍然要段错误）。
3. **App**：自动诊断抓崩溃时多留 `signal 11 (SIGSEGV), code …, fault addr …` 那一行。

**请你这样测（备用机）**：
- 照常开机（附加内核参数留空）。`init: Service 'zygote' … received signal 11` 没有了、能到桌面 → 修好了；
- 仍然段错误 → 复制诊断摘要，看「崩溃线索」里的 `code`：`SEGV_ACCERR` 是权限判断还有问题，`SEGV_MAPERR` 是别的原因；
- 想单独看自检：附加内核参数写 `vm.cohost_selftest=/cohost-hello,icache`，日志里应有 `cohost-hello: icache: all ok` 和 `selftest exit 42`，第一行还会打印 `CTR_EL0`（IDC / DIC）；
- 主力机也开一次机，确认照常。

v168、v167 两节在本文件最上面。

### v166：厂商系统缺的，先补能补的，别的说清楚（只在电脑上测过，待真机验证）

对着 v156–v161 六次一加 13（16.0.7）的真机日志，把厂商系统找了、我们没有的东西数了一遍。能安全处理的处理掉，处理不了的写进「ROM 检查」和摘要。原版安卓不受影响。

**内核和底座**

- 厂商系统调亮度时，底座的画面合成一直回「不支持」（v159 42 次、v161 40 次），日志里紧跟着就是那一帧没送出去。现在让它回「收到」。虚拟机没有背光，亮度本来就不变。日志里会有一行 `vinit: brightness patch ok`，打不上时是 `skipped (原因)`。在附加内核参数里加 `vm.hwc.bright=0` 退回原样。
- 内核补丁 0185 `um_psi_any=1`：让系统进程能登记 1 秒窗口的内存压力触发器，应用照旧不行。**默认关**，平常开机不带：后台清理能用以后会不会多杀应用，还不知道。
- 内核能力自测多了四项，各对一处厂商系统踩过的坑：处理器分组的目录、连着写 BPF 表、512 个线程同时在、1 秒窗口的内存压力触发器。

**厂商系统开机时**

- 多关一个功能：虚拟基带（系统里有个程序每 3 秒找一次它要的服务，没有次数上限）。
- 「厂商系统减负」开着时，少写两种刷屏的日志：画面合成的调试日志、性能服务查不到时的报错。摘要里会写明后一种是静音的。

**ROM 检查**

- 厂商接口那一组多了最多三条，分别落在三栏里：我们缺、已经补上的；我们缺、开机才知道的；我们缺、补不了的。每样写明缺了会怎样、我们怎么办、依据是真机日志、照代码看的，还是别人公开的移植记录。
- 「补不了的」现在只有三星的密钥服务一样：密钥认证我们不做替身，没有它很可能开不了机。碰到它，检查结果至少是黄的。能不能导入看最上面那一句：三星的包现在本来就不能导入。
- 一加的性能服务，以前诊断里写它没有等待、不用管，不对：v161 里声音服务的一个后台线程连等了两回，每回 5 秒。ROM 检查里原来把它列在「要做替身」，现在改成开机才知道。

**不带写死的停用名单**（开发者选项）

- 只管「自己试」的那几次开机。以前平常开机也跟着不带：v165 的 PLR110（一加 Ace 6T，16.0.10，进了桌面）忘了关它，电池调度 165 秒里崩了 95 次，一直被拉起来，整台跟着卡。

**诊断摘要**

- 多一节「厂商系统：我们缺的」：读不到、写不了的内核文件和几样固定的失败，几次、是谁、多久一次。调亮度、内存压力触发器、声音效果、ifb 网卡这四样只要出现过就一定列在最前；别的把一秒内那个线程就崩了的排前面，最多 12 行。东西在、只是不许碰的（没权限），多半合成一句。
- 系统服务崩掉时写出缺的是什么：哪张 BPF 表、线程栈多大、处理器分组的目录、哪个文件。看不出来的不猜；存储满了会写明不是缺东西。

**请你这样测**（用能开机的那台一加 16.0.7）

1. 跑一次「内核能力」自测，发结果。新的四项应该都过。512 个线程那项（`sys.threads`）要是写「卡住」，多半是手机当时内存紧，不是缺功能：关掉别的 App 再测一次。
2. 附加内核参数留空，照常开机，用几分钟，拖几次亮度条，看画面有没有闪、有没有停一下。复制诊断摘要发来。看有没有 `vinit: brightness patch ok`，「我们缺的」一节里「调亮度」那行应该没了。
3. 在附加内核参数里加 `um_psi_any=1` 再开一次，动作一样。「内存压力触发器」那行应该没了；想再确认，存一份完整日志，搜 `errno=22`，不该再有 `libpsi` 开头的那句。同时留意后台应用是不是比上次更容易被关掉。看完去掉它。
4. 画面不对：加 `vm.hwc.bright=0` 再试同一件事，告诉我还有没有。
5. 手上有别的厂商包，跑一次「ROM 检查」，把报告发来。

**推算、没有在手机上看过的**

- 调亮度不再报错以后，那些没送出去的帧会不会没有了、会不会更顺，是照日志先后推算的。
- 关掉虚拟基带，是照代码和日志看的，省多少电、少多少卡顿没量过。
- 「一秒内那个线程就崩了」只说先后，不一定是原因。
- 只有一加 13 的 16.0.7 有真机日志，别的包三栏里写的都是照文件看的。

**没做的**：按应用限速用的虚拟网卡、声音效果、给厂商服务做替身。

### v165：PLR110（一加 Ace 6T）的 ColorOS 16.0.10 停在第 1 秒——真机已验证：第 23 秒进桌面

- 现象：导入和分区都没问题，0.9 秒时 `init: Failed to copy "/system/xbin/overlay_remounter" …`，接着 `InitFatalReboot`。
- 原因：安卓 16 QPR 起，init 加载 SELinux 时翻 `/proc/mounts`，有一行以 `overlay` 开头就当成 `adb remount` 改过的调试系统，去复制一个正式版没有的文件，当场中止。这样开头的是 vinit 替厂商系统叠的 `/product/lib`，来源名写成了 `overlay-overlay`。
- 改法：vinit 挂的叠加来源名一律是 `vm`，`rom-test.sh` 看住不许再以 `overlay` 开头。
- init 中止时，摘要里「说明原因的一行」引用它停下前自己说的那一句，不再只写 `signal 6`。
- 同一次开机还带着「系统文件直接映射」第 2 档和新加速第 5 档，都是头一回在手机上跑通：直接映射命中 95%，整次等手机存储 1.3 秒，没有放弃的文件。滑动每 100 次刷新少 15.6 次；那次电池调度在反复崩（见 v166「不带写死的停用名单」），不能拿来和别的版本比。

### v164：系统文件直接映射（试验，默认关；只在电脑上测过，待真机验证）

虚拟机读系统文件（库、应用、字体）现在要自己解压、自己留一份、再一页一页交给手机。打开这一项以后，App 先把常用的系统文件解开存成手机里的一个文件，虚拟机直接用手机读进来的那一份。

**改了什么**

- 开发者选项 →「系统文件直接映射」，三档：关（默认）、只映射数据、数据和程序。要配着同址模式用，下次开机生效。
- 打开以后，App 在后台给每个有虚拟手机在用的系统准备一份，一个系统最多占 1.5 GB 存储，几台用同一个系统只存一份。虚拟机开着、在导入下载复制、在测速、在自己试的时候都不做；点开机会先让它停下。那一行下面写着做到哪了、占多少、为什么没做。
- 准备时临时会再多占一些：压缩过的系统组件（APEX）要先解开，一般几百 MB，最多 2 GB，做完就删。解之前先看放不放得下，放不下就不做。
- 第一次准备会费电、发热。虚拟机刚关先歇两分钟；手机有点热、开着省电模式、没插电又低于 30% 时先不做，过一会儿自己再看，那一行会写在等什么。做到一半热了就停手等它凉，做好的不作废；等了十分钟还热就算了，半小时后重来。
- 系统删掉、换掉，或者没有虚拟手机在用了，这一份跟着删（开关关着时，没人用的那份不会自动删，要点下面那一行）。快照、备份、克隆里都没有它。系统镜像换过的，旧的那份不会再用，闲着时重做。
- 开机前先核对，对不上就照以前的方式开。用的时候内核逐页核对，不对的那个文件照以前的方式读。
- 带着它连着两次没开到桌面（或者开着时内核出错停了），自动关掉，写明原因，再打开就从头数。先后写死：手机杀的、用户停的 → SELinux 严格 → 这一项 → 厂商系统的新加速 → App 自己学到的改动，一次只怪一个。内核一开头就说用不了的，不怪它。原版系统没开成会自动再开：先换兼容图形、原样再开，还不行才去掉这一项；内存出错这一类先去掉它。
- 厂商系统「自己试」的那几次开机不带它。
- 开机后同址模式出了问题、加速被全部关掉时，这次真的带着它才一起关，设置里写明原因；没带着它的开机出了事，不动这个开关。
- 选了「数据和程序」但手机不让的，内核会只映射数据。滑动测试、设置、摘要里写的都是实际的：「数据和程序（手机不让，只映射了数据）」。
- 内核说校验不对、读不出来，关机后把那份从头查一遍；说和系统镜像对不上，直接重做，同一批镜像只重做一次；别的原因不查。
- 滑动测试会记下这次开机带没带、哪一档。
- 内核补丁 0180–0184（`um_direct=`），不带这个参数时和 v163 一样。升级后内核是新编的；自己装的、写死偏移的内核模块可能要重编。
- 日志、诊断摘要的「系统文件直接映射」一节：带没带、多大、命中百分之几、内核退回去的原因、等手机存储多久。

**请你这样测**

1. 平常那台一加先关机。开发者选项里选「只映射数据」，手机插电、App 留在前台，等那一行写「准备好了，占 …」。记下大约等了多久、占多少、这期间手机卡不卡。
2. 开机，用几分钟，做一次「滑动测试」，复制诊断摘要发来。主要看「系统文件直接映射」一节：有没有 `um_direct: store …`、命中多少、有没有 `off:` 或者 `read the old way`。
3. 没问题再选「数据和程序」，关机再开，同样做一遍滑动测试，再发一份摘要。
4. 对比：选「关」再开一次，动作一样。看开机多久、手机可用内存、滑动测试的两行。
5. 有应用打不开、字体变样、突然退出，请选「关」再试同一件事，告诉我还有没有。再选回来，在附加内核参数里加 `um_direct_check=1` 开一次（每一页都先和系统镜像比过再用，会慢一点），把摘要发来，然后去掉它。
6. 不想要了：选「关」，下面会多一行「删掉准备好的文件」。

**推算、没有在手机上看过的**

- 能快多少、省多少内存都不知道。性能探针在一加 13 上量的是单独一个小程序：一个线程每页 7.6 → 2.1 微秒，四个线程 74.3 → 2.2 微秒，不是虚拟机里的数。
- 准备一份在电脑上 6 秒；手机后台低优先级，推算要 1–3 分钟。
- 一加 16.0.10 的包，按日志里出现过的文件估，次数上命中四成多到七成，差的主要是装不下的大应用。
- 「数据和程序」这一档要手机允许把 App 自己目录里的文件映射成能执行的。探针里可以，虚拟机里没试过。
- 要内核认得 `um_direct`；不认得的内核会当没看见，摘要里写「内核没有说话」。

### v163：导入的厂商系统，App 能自己试着开机（只在电脑上测过，待真机验证）

**ROM 检查**

- 最上面先说能不能导入，再分三栏：App 会自己处理、开机才知道、处理不了。原来的长报告在「看细节」里，复制的还是全文。
- 包里有的属性指到我们底座没有的文件，读它的程序可能会退出，真机上见过的只有 `media.settings.xml` 这一处。认得的，现在开机前就清空，或者改指同一类的文件。锁状态、指纹签名、加密、账号、支付这些属性从来不碰。
- 只有一加 13 的 16.0.7 开到过桌面，别的机型和版本能导入也不保证能开机。vivo 的包还不支持。

**自己试**

- 导入以后第一次点开机，会问一次「要不要让它自己试？」。大约 15 分钟，手机会热，屏幕要亮着。选「先不开机」，下次再问；选「直接开机」，这台就算用过了，以后不再问也不再自动试，想试要另建一台。
- 做法：先原样开一次。哪个组件一起来就崩、反复崩，就先不启动它，再开一次比一比：有用就留下，没用就撤掉。试的时候只会不启动某个组件；认得的属性在开机前就改好了。改动只写在开机用的清单里，系统和用户数据都不动。
- 算数的最多开 3 次，连重来的最多 6 次，一共 15 分钟。没插电、电量低于 30%，或者手机已经发热时不让开始；试到一半太热、空间不够就停，不算没开起来；切到别的 App，就停在两次开机中间等着。
- 试的时候，这台的页面和通知栏写着第几次、用了多久、上次怎样、这次改了什么，都有「停下」。这时不能进画面，因为它随时会重启，进去做的事会丢。停下的、没成的，还可以再试一轮；平常开一次机以后，就不能再自动试了。
- 试完，「App 自己改的地方」列出每一处：做了什么、为什么、有没有效，各有一个开关，下次开机生效。用户关掉的，App 不会自己再打开。导出备份会带上这些，在别的手机上导入也有效，前提是装的是同一个 ROM。
- 看够了时间、收到了系统日志，才会说「能用了」。没看够、没收到日志的，照实说只能开到桌面。
- 桌面、输入法、账号、支付、指纹、证书、系统更新这类怎么崩都不停。名字上看不出来、到了桌面才认出来的，当时就撤回，关机再开一次生效。
- 没开成，给一份几行的报告：哪个包、停在哪、试过什么、关键的一句日志，可以复制。不会自动发出去。
- 只在刚建的、还没用过的那台上自动试。已经在用的只给建议，开不开由用户定。
- 不联网：认得的规则只跟着 App 更新。

**请你这样测**（要 v163 的 APK）：

1. **知道答案的一题**：开发者选项 →「厂商系统」→ 打开「不带写死的停用名单」。用一加 13 的 16.0.7 **新建一台**（别用平常那台），点开机，选「让它自己试」。
   写死的有三处：手势（`com.oplus.gesture`）里一个，电池（`com.oplus.battery`）里两个。对的结果：它自己找到真的反复崩的，停掉，最后到桌面，没有多停别的。
   旧日志里手势那个一次开机崩两回，应当一次就能找到；电池那个一次只崩一回，要开第二次才看得出；电池里另一个（`EapConfigReceiver`）没有崩过的记录，找不到不算错。
   做完把这个开关**关回去**。（v166 起它只管自己试的那几次开机，忘了关也不影响平常用。）
2. **一个新的包**：开关关着，导入一加 15 的包，新建一台，让它自己试。能不能到桌面不知道，请把最后的报告和诊断摘要一起发来，摘要里有「自己试」一节。
3. **中途打断**，各试一次：点「停下」；切到别的 App 两分钟再回来；从最近任务里划掉 App 再打开。都不该卡住，下次能正常开机，没试完的改动不会留着。
4. 到桌面以后，在「App 自己改的地方」关掉一处，关机再开，看那一处是不是回到原样。
5. 平常那台一加照常开一次：不该弹出询问，也不该变慢。

**推算、没有在手机上看过的**：15 分钟够不够开满 3 次；4 分钟没动静就算没成、到桌面后先看 2 分钟再看 5 分钟，这几个时间合不合适；手机会热到什么程度；停掉组件的写法在别的机型上是不是同样有效；属性清空或改指以后，那些应用是不是真的不再退出。
假内核上走过的只有流程，没有真的安卓。最后一次不会换一份全新的用户数据再开，所以第一次开坏的数据可能影响后面几次。

### v162：滑动更匀、少几处卡顿和崩溃，新加速可以一档一档地试（只在电脑上测过，待真机验证）

**厂商系统（一加、OPPO、realme）**

- 刷新率「自动」改回跟着手机：手机是 120 就按 120。以前的「厂商系统按 60」撤掉了。系统自己偷偷换刷新率的，会被看住并改回来；在虚拟机的系统设置里改刷新率不算数，要在 App 里选。
- 程序之间交接时不再原地空转（`cohost_park_us=0`），这是真机上量过有好处的。
- 用浏览器、网页内核时反复崩溃的一处，按推断的原因修了；几个反复崩、反复空等的系统服务也处理了。
- 开机后那一阵少拉起几个用不上的应用。
- 虚拟机在前台时，还内存改成一小步一小步，而且不丢文件缓存，少一次停顿。
- 开发者选项新加「厂商系统」一节。里面的「新加速（试验）」有五档，从稳到猛，默认关：交接、整理内存、系统文件成块、空闲内存随时还给手机、压缩内存。连着两次没开起来会自动关掉。

**所有系统**

- 应用突然打不开、一开就崩的一种：手机一时建不出图形上下文时，现在会重试；收不掉的进程不再拖着别的一起占着。原因没有证实，摘要会记下每次失败时的数。
- 触摸点一到就送进虚拟机，带上真实的时间。
- 新开关「合成和送显一次做完」：每一帧少在两个线程之间来回等。默认关，出了错不会自动退回。
- 开发者选项里的开关点了当场就变，不用退出去再进来看。
- 新的测试：开发者选项 →「滑动测试」（约 20 秒）、「和真机对比」、「帧账」。平时滑动也会自动记下每一帧卡在哪一段。
- 诊断摘要把滑动、内存、桌面性能、图形上下文四节放到最前面。
- SELinux 可以选「严格」或「宽容」：在虚拟机的「设置」里，每台各选各的，下次开机生效。默认和以前的虚拟机都是宽容，和原来一样。严格更接近真手机；选了严格开不起来时，会自动退回宽容再开一次，并记下原因。细节在下一节。

**导入厂商包**

- 系统目录要「叠加挂载」的厂商包（一加 15 那一代）现在也能导入，以前会直接拒绝。能导入不等于能开机：真包的叠加还没在手机上跑过，能不能到桌面不知道。会起来的 32 位服务（虚拟机里跑不了）在清单里停掉，不会一直重来。一加 13 的包不受影响，以前导入的不用重来。

内核补丁 0153–0179。升级后内核、渲染器和 KernelSU 模块都是新编的；自己装的、写死偏移的内核模块可能要重编。

**请你这样测**：

1. 新加速先保持「关」，刷新率选自动，正常用几分钟，在桌面、设置、应用列表里来回滑，再复制诊断摘要。
2. 没问题的话，新加速选第 1 档，关机再开，照样滑一滑、复制摘要；好了再加一档。哪一档变差了就退回上一档，告诉我是哪一档。
3. 开发者选项 →「滑动测试」跑一次。然后打开「合成和送显一次做完」，关机，从后台划掉 App 再打开，开机到同一个列表再跑一次，它会告诉你是顺了还是卡了，把结果复制给我。
   黑屏、花屏或者画面不动，就把这个开关关掉，再从后台划掉 App 重开。
   每次只换一样；换了哪几样，结果的「设置」里会写。
4. SELinux 放在最后试，先用**原版安卓 14** 那台：设置里选「严格」，关机再开，到桌面后用几分钟（开几个应用、传一个文件、关机），复制诊断摘要。摘要里「SELinux」一节应该写「实际：getenforce 答 Enforcing」。
5. 原版 14 没问题，再拿厂商系统试严格；有新的厂商包要导入，先用宽容开，到了桌面再试严格。一次只换一样。

### SELinux：每台虚拟机自己选严格还是宽容（默认宽容；严格没在手机上跑过）

- 在虚拟机的「设置」里选，下次开机生效。以前的虚拟机不变，还是宽容。选宽容时启动参数、vendor 里的文件都和以前一个字节不差。
- **怎样变成严格**：启动参数去掉 `selinux_permissive=1`（内核补丁 0018）和 `androidboot.selinux=permissive`，加上 `vm.selinux=strict`。
  user 版的 init 本来就会打开，userdebug 版没有那个参数也会打开。用户在附加内核参数里自己写了 `selinux_permissive=1` 的，照实显示「实际还是宽容」；
  只写了 `androidboot.selinux=permissive` 的，user 版的 init 不认、照样严格，所以只说「有的系统会因此保持宽容，以 getenforce 为准」，仍按严格看护、会自动退回。
- **规则怎样加进去**（`vinit/sel.h`）：安卓 10 到 17 的 init，只要 `precompiled_sepolicy` 的校验值对不上，就用系统自带的 `secilc` 现编，而且一定带上
  `/vendor/etc/selinux/vendor_sepolicy.cil`。vinit 在挂好的 vendor 上盖一份「原文 + `vinit/sel/vm.cil`」，标签表也照样接在后面，再把校验值盖掉。
  GSI 和厂商系统本来每次开机就要现编；原版 14 和 10 到 13 的整套镜像会多编一次，电脑上约 0.4 秒，手机上推算 1 到 2 秒。
- **vinit 换过的文件**本来会变成 `tmpfs`，谁都读不了。vinit 先按被盖住的原文件记下标签，init 一读完 rc 就用 `vmsel` 还原，之后和真机一样。
- **规则怎么写**：先给对的标签，不够才加规则；不给 `shell` 和 `untrusted_app` 单独加规则。
  例外是共享内存：我们的内核没有 ashmem，走 memfd，所以应用、`system_server` 和几个媒体服务建的共享内存，交到谁手上谁就能读写（真机上本来就能，一样不许打开、不许执行）。
  zygote、`webview_zygote`、`app_zygote`、`system_server_startup` 的不在里面，那是大家共用的 JIT 代码，应用只能读；往名单里加新的要先有拒绝的记录，`sel-check.py` 会查。共用目录（hostfs）是单独的类型 `vm_hostfs`，普通应用没有任何规则。
- **不受限制的一处**：App 的控制台在单独的域 `vm_ctl` 里，这个域是宽容的，和 AOSP 给 userdebug 的 `su` 一样；只有 init 能进去。传文件、剪贴板、收日志、关机都走它。
- **跟着 v162 一起补的**（都是推算，没在手机上看过拒绝的记录）：厂商系统开机后改 `ro.soc.model` 的 `romsoc`，宽容时在 `bpfloader` 域里跑，可它在严格时写不了属性，
  所以严格时改在 `vm_ctl` 里跑；压缩内存的 `zram0` 给真机一样的标签 `ram_device`，厂商的 `lmkd` 只读 `/proc/swaps`；vinit 自己做的叠加挂载，内核会用「挂它的人」（策略里算 `kernel`）再查一遍，
  它读不了 `/product/overlay` 里的资源包，系统策略又写明不许放开，所以 `vmsel` 在 init 开头照原样重挂一遍（里面还盖着别的文件的不动，日志会说）。内存归还、滑动测试、和真机对比、刷新率看护用的命令都走控制台，不受影响。
- **没开成**：没到桌面就停了、反复崩溃、开了 10 分钟而且步骤 3 分钟没往前走（App 替用户重启一次）、等了 2 分钟以上自己关掉，或者到了桌面以后系统服务反复崩溃，下一次自动用宽容，记在这台目录的 `selinux.json` 里（原因、被拦最多的 20 种，只有类型，没有名字和路径）。
  这一次不算「自动恢复」的次数，也不怪 GPU 直通和加速。文件写不进去（存储满了）时记在内存里，App 重开以前照样算数。
  init 说数据分区没挂上、内核却没有报 `EXT4-fs error` 的，也算到严格头上；内核报了的才当数据真坏，不再开。再点一次「严格」就是再试；换了系统或 App 也会再试。
- **看实际的**：到桌面后在虚拟机里问 `getenforce`，写进日志（`VMSEL_NOW=`）、诊断摘要的「SELinux」一节和远程实验室 `engine.status` 的 `selinux`。没问到就写不知道。
- **电脑上测过的**：`FULL=1 SYSTEM_ONLY=一加的分区目录 bash android/vinit/sel-test.sh 原版14的分区目录`（要 root、`secilc`、`python3-selinux`；不开虚拟机）。
  用真的系统（安卓 10、13、原版 14、一加 16.0.10）跑过加规则和改标签这两步，策略编得过，逐条查放行和拒绝，故意写坏的规则都抓得到，我们的规则没有碰到 `neverallow`。「跟着 v162 一起补的」那几条只在原版 14 和一加 16.0.10 上跑过，安卓 10、13 没有重跑。App 侧是 `SelinuxTest`。

### v161：手机型号、序列号、网卡地址和 IMEI 可以改，内置 12 款机型；加「性能探针」（只在电脑上测过，待真机验证）

- 新页面「手机信息」，入口在这台虚拟机的设置和「隐私权限」里。能改型号、品牌、厂商、代号、产品名、市场名、设备名、序列号、网卡地址等，下次开机生效，恢复出厂和换系统都不变。
- 内置 12 款机型：Pixel 8、Pixel 9、Galaxy S24、Galaxy A55、小米 14、Redmi K70、一加 12、Find X8、vivo X200、荣耀 Magic6、华为 P30 Pro、Nothing Phone (2)。Galaxy A55 国行的产品名没核到，留空，用系统自带的。
- 新建的虚拟机自动给随机的序列号和网卡地址；复制一台会换新编号，并重置 android_id。以前建的虚拟机不改就和原来一模一样。App 从不读真手机的这些编号。
- IMEI：开关默认关，只有安卓 13、14 能用。打开后虚拟机里有一个假的基带，能显示 IMEI，但没有 SIM、没有信号，不能打电话、收短信，也打不了紧急电话。默认的号以 00 开头，是测试用的号段。没开成时下次自动不带它。
- 改不了的：系统指纹、安卓版本、安全补丁日期、处理器和内存。应用看这些、看硬件或安全认证，仍然能知道这不是那款手机。
- 厂商系统只能改型号、市场名、设备名、序列号、网卡地址，和重置 android_id。
- 日志和诊断摘要里的序列号、网卡地址、IMEI 换成「（已隐去）」。
- 装回旧版 App 并再存一次设置，手机信息会丢，编号回到旧值。
- 完整日志可以存成压缩包（日志与终端 → 更多操作 →「存成压缩包」），十几 MB 的日志压完只剩七分之一左右。
- 开发者选项 →「性能探针」：不开虚拟机，大约一分半，量这部手机支持哪几种提速办法。它自己不提速，只决定后面先改什么。

**请你这样测**：

1. 性能探针：关掉虚拟机，手机别太热、别充电，点「全部测一遍」，中途别切走、别锁屏，测完点「复制」把结果贴给我。再打开真手机的「高性能模式」，选上它，点「只测核频」，也贴给我。
2. 手机信息：选原版安卓 14 那台，机型选一款，开机到桌面，看「关于手机」里的型号和序列号对不对，上网是否正常。

### v160：专治一加系统的卡顿（只在电脑上测过，待真机验证）

- v159 在真机上的结果：开机 35 秒走到桌面，但十分卡。日志里看到三件事：到桌面后处理器多半花在我们的内核里（等页表锁、回收内存时通知别的线程）；手机给一个进程的映射条数用完时，我们把整个进程的映射全拆掉重来，一次停 0.15–0.22 秒；49.7 秒时系统服务要开新线程，内核凑不出连续内存，系统服务因此崩了一次。日志只到开机后 76 秒左右，之后稳定下来卡不卡还不知道。
- 内核（补丁 0145–0152）：
  - 0145、0150：同步映射时隔一会儿放一次页表锁；映射条数用完时只拆附近几张页表；内核自己的映射没建成会再试。
  - 0146：回收内存时少通知别的线程。
  - 0147：等锁等久了就睡一小会儿，把处理器让出来。
  - 0148：连续写内存按线程认，缺页次数更少。
  - 0149：日志里多几行，写明缺页、锁、通知和内存各花了多少。
  - 0151：新线程要的内存从 64 KB 减到 32 KB，另留一批备用；一时拿不到会等，最多 3 秒，不再马上失败。
  - 0152：一次映射一串连续的页时页号算错。现在还没有代码会走到这里，先修掉。
- 开发者选项里新增「厂商系统减负」，默认开：停掉 14 个虚拟机里用不上的自带应用，动画降一档，关掉毛玻璃。关掉这个选项，下次开机恢复，但这些应用的数据是空的。毛玻璃要从第二次开机起才完全关掉。
- 厂商系统的刷新率选「自动」时最高 60 Hz，手动选的照旧。
- 厂商系统里，后台应用只用一半的核。
- 虚拟机放到后台 20 秒就能归还内存（开机后头一次原来要等 150 秒）。
- 四个内核参数（`cohost_shoot_skip`、`cohost_spurious_flush`、`um_lock_nap_us`、`um_stream_task`）只在厂商系统加同址模式时由 App 带上；安全模式和别的系统不变。想退回，在附加内核参数里写同名的。

**请你这样测**：直接开上次那台一加的虚拟手机，不用重新导入，运行模式选同址。

1. 第一次开机：到桌面后正常用 5 分钟以上（滑桌面、开设置、开几个应用），记下是一直卡，还是过几分钟就好了。然后关机，把日志存成文件发给我。
2. 第二次开机前，在真手机的设置里打开「高性能模式」，再同样用几分钟，把这份日志也发给我。

### v159：一加系统走到了「点亮屏幕」，修掉网络服务写表失败（真机：35 秒到桌面，但十分卡）

- v158 在真机上的结果：几处修复都起了作用。系统服务开机 17.5 秒就绪（v157 要 44.9 秒），第二次走到了「点亮屏幕」，SystemUI 也起来了；但两次都在同一处崩：网络服务往内核的一张 BPF 表里连着写几条，内核回「内存不足」。
- 原因：这种表的元素是用一个补一个的，补货靠 CPU 给自己发一个中断（irq_work）。我们的内核没有这个中断，只能等下一次时钟（4 毫秒），表里元素大的时候备货只有一两个，连着写就空了。补丁 0144 把这个中断补上了（「关中断不问宿主」开着时不多花宿主的系统调用，没开时每次多一个发给自己的信号，次数很少）。这是内核的缺口，不只一加的系统会碰到。
- 停掉两个一起来就崩、虚拟机里也用不上的组件：电池调度（没有蓝牙）、息屏手势（`/data` 没有文件加密）；关掉「无网通话」。
- 系统服务的 Java 堆原来用的是模拟器小手机的参数，开机十秒里回收十几次，最长一次 3 秒；换成大内存手机的一组。
- 「后备壁纸」也用静态图，不再另外拉起视频壁纸的进程。

**请你这样测**：直接开上次那台一加的虚拟手机，不用重新导入。**请一直等到桌面，或者等满 10 分钟再关机**，中间开机动画一直放、屏幕闪一下都先别关。然后把这台的日志存成文件发给我。

### v158：一加系统的系统服务能跑起来了，修掉它启动应用时崩（真机：这处好了，走到点亮屏幕，停在网络服务）

- v157 在真机上的结果：zygote 过了，系统服务跑到「准备启动应用」（开机约 45 秒），第一个应用一启动它就崩，反复两次。
- 原因：一加要列 `/sys/devices/system/cpu/cpufreq` 才知道处理器分几簇，我们的内核没有这个目录。它的一个构造函数因此抛异常，系统先接着开，到启动应用时才崩。现在厂商系统带上 `um_cpu_policy=`，内核就建一个只有两个文件的 `policy0`（补丁 0143）。
- 同一份日志里找到的几处浪费：
  - 系统服务的主线程每次白等 10 秒，等高通的一个服务，去掉了；
  - 从第二次开机起，每次都被当成「刚做过系统升级」：清所有应用的代码缓存、重收证书，头一次还要编译 99 个应用，37 秒。去掉了；
  - 指纹驱动连不上就马上再连，一直占着将近一个核。渲染器现在让它连着；
  - 默认壁纸是 60 帧的视频，换成厂商自己的静态图。
- 「诊断摘要」的「厂商系统：为什么退出」多认一种：哪个系统服务没起来。这次就是它，上一版没写出来。
- 系统服务就绪以后到桌面这一段，仍然只读过代码，没有真的跑到过。

**请你这样测**：不用重新导入，也不用新建。

1. 装上 v158。上次那台一加的虚拟手机把内存从 8192 MB 改成「自动」：上次开机时它占了 7.6 GB，手机只剩 1.4 GB。
2. 开机，等到桌面，或者等满 10 分钟，然后关机。
3. 把这台的日志存成文件发给我。

### v157：一加系统第一次开机的日志看完了，修掉 zygote 反复退出（真机：过了 zygote，系统服务在启动应用时崩）

- v156 在真机上的结果：分区、VNDK、属性、用户组全部挂对（24 项成功，0 项失败），画面合成、钥匙库这些服务都起来了，停在 zygote：五秒一次，一共退出 7 次。
- 原因：厂商的系统把「相机录像配置」指到高通 vendor 里的一个文件，我们的底座没有，zygote 一打开就中止。现在把这个属性留空，让它按原版的办法自己找。
- 同时把后面的启动过程对着厂商的代码查了一遍，先处理了这几处：
  - 桌面和 SystemUI 被厂商的名单强制走 Vulkan，兼容图形没有 Vulkan，会一直崩；
  - 每个程序的 Java 堆被模拟器的 vendor 压到 192 MB，厂商是按 512 MB 做的；
  - 系统服务卡死时，厂商会把整台虚拟机当场重启，现场就没了。现在只重启系统服务；
  - 系统应用反复崩时，安卓会要求清空数据；
  - 有的屏幕颜色功能会一直等高通的服务；
  - 谷歌的开机向导没有网络走不完，先跳过。
- 「诊断摘要」最前面多一段「厂商系统：为什么退出」，直接写出是哪个程序、为什么。还没到桌面时，在第 3、4.7、8 分钟各看一次卡在哪，这次连系统服务的每个线程都记下来。
- 后面这些是读代码得出来的，系统服务还没有真的跑起来过，**不保证这一版就能到桌面**。

**请你这样测**：不用重新导入，也不用新建。

1. 装上 v157，打开上次那台一加的虚拟手机，开机。
2. 第一次会比较慢，等到桌面，或者等满 10 分钟，然后关机。
3. 把这台的日志存成文件发给我。

### v156：导入一加的官方包，试着开第一次机（真机：分区都挂上了，停在 zygote）

- 「ROM 检查」查完，结果是绿或黄的一加、OPPO、realme 官方 OTA 完整包，多一个「导入到系统库」。App 把要用的分区解出来（一加 13 的 OxygenOS 16 约 7 GB），逐个和包里写的 SHA-256 核对。你选的文件不改。
- 然后用它单独建一台虚拟手机。默认不上网、不装 Root，只用兼容图形，不带传感器、相机和虚拟电池。已有的虚拟手机都不动。
- 开机时 vinit 照一份清单把 `my_*` 都挂上，再补上缺的东西：
  - VNDK 34 从安卓 14 原版的镜像里直接绑定过来，不复制、不多占内存；
  - 厂商自己的用户组（只认 `vendor_` 开头、编号在 vendor 范围里的）；
  - 几个属性，写在 `my_company/build.prop` 里：厂商的 init 差不多最后才读它，官方包里又正好没有这个分区。
- 内核、底座都没换：还是安卓 14 模拟器的 vendor。安卓 16 的底座等看过第一次的日志再决定。
- **多半到不了桌面**，这一版主要是为了拿到第一份真的日志：
  - 从控制台能用起就不间断地收系统日志，存在这台自己的目录里；
  - 3 分钟、8 分钟还没到桌面，各看一眼卡在哪；
  - 开不成就停下，不自动换方式再开。
- 别家的包、线刷包、`super.img` 还不能导入，页面上会说为什么。

**请你这样测**：

1. 手机留 15 GB 以上，把虚拟机都关掉，用上次那个包再做一次「ROM 检查」，点「导入到系统库」。
2. 点「用它新建虚拟手机」，内存选 4 GB 以上，创建并开机。
3. 等到桌面，或者等满 10 分钟，然后关机。
4. 在这台的日志页把日志存成文件发给我。文件里有虚拟机里面的系统日志，没有登录账号、没联网的话里面不会有你的个人内容。

### v155：一加的官方包能给出结论（只在电脑上测过，待真机验证）

- 起因：一加 13 国际版的官方包（CPH2649，OxygenOS 16.0.7）在 v154 里能读，但「没有结论」。
- 官方 OTA 包本来就不带 `my_company`、`my_preload`，手机升级时沿用原来的。现在按空的算，单独列一条「用空的代替的分区」，不再叫你去找完整包。原来手机上要是装着预装应用，虚拟机里不会有。
- 没有也能开机的（`my_reserve`、`my_odm`）不算少了。只写着 `nofail` 还不够：手机上可能有、包里没给的，仍然写「不确定」。
- `super.img` 旁边单独放着的系统分区（比如 `my_company.img`）以前会漏掉，现在也查。
- 只更新一部分分区的包，格式那行会写明「没更新的分区不带」；真少了别的分区时，说明是手机沿用原来的。
- 很多条因为同一个原因没有结论时，复制的文字里合成一段。
- 对照：用一个拿 CPH2649 的系统做的公开移植包，去掉那两个分区来模拟，v154 没有结论，现在是黄。

**请你这样测**：同一个包再查一次，把结果贴给我。

### v154：ROM 检查不再把完整包说成增量包（只在电脑上测过，待真机验证）

- **v153 的错**：看到清单里的 `minor_version` 不是 0 就说是增量包。真的 ColorOS 17 完整包写的是 9，里面每一段却都是完整的。现在只看有没有要从旧版本里取的段：`system` 要旧版本才说是增量包；只是别的分区这样，就只写那几个读不了。
- **第一次查了真的厂商包**（公开的移植包，不是厂商原版）：一份用一加 12 的系统做的 ColorOS 15，一份 ColorOS 17，两个都能从头查到尾，结果都是黄。顺带改了三处判错的：
  - 空目录 `my_reserve`、写着 `nofail` 的 `my_odm` 不再算「少了分区」；
  - 系统版本以 `my_manifest` 里写的为准；
  - 有分区没读到时，别的条不再写「没问题」。
- 没查成时多一个「复制原因，发给开发者」：里面有包的大小、压缩包里的文件名、每个分区要不要旧版本，没有你选的文件的名字和路径。
- 镜像压缩着放在 zip 里的线刷包还查不了，会直接说。请用带 `payload.bin` 的 OTA 完整包。

**请你这样测**：把上次说是增量包的那个包再查一次。还是没查成，就点「复制原因，发给开发者」，贴给我。

### v153：ROM 检查（只在电脑上测过，待真机验证）

- **系统库 → ROM 检查**（开发者选项里也有）：选一个手机厂商的官方完整包，不开机，看它缺什么。只读这个文件，不改它，不联网。
- 认得的格式：带 `payload.bin` 的 OTA 完整包、单独的 `payload.bin`、`super.img`（稀疏的、分成几份的也行）、`system.img`。增量包、加密的包（`.ozip`、`.ofp`）和三星的 `tar.md5` 不支持，会直接说。
- **四种结果**：
  - 绿：没查到明显缺的东西。
  - 黄：有要处理的地方，有办法试，但 App 还没有做。
  - 红：有现在补不了的东西。
  - 没有结论：要紧的地方没读出来或者没找到。
- **绿不等于能开机**。现在只能检查，还不能导入厂商的包。
- 对照：能开机的 Android 14 原版和 Android 17 GSI 都是绿。v153 时还没有查过真的厂商包（v154 查了两个），厂商那部分规则来自公开资料和自己编的包，可能有漏的、判错的。
- 电脑上也能跑同一份代码：`bash bench/android/tools/romcheck.sh 文件`。
- 内核、渲染器和虚拟机的运行方式没有变。

**请你这样测**：
1. 准备一个官方完整包，首选一加 12 的 ColorOS 14。**不要把它刷进真手机。**
2. 系统库 → ROM 检查 → 选刷机包。几个 GB 的包要等几分钟。
3. 查完点复制，把结果贴给我。复制的内容里没有文件名和个人信息。

### v152：磁盘加密测速（只在电脑上测过，待真机验证）

- 这一版**还不能给虚拟机设密码**。先把加密的磁盘做出来，在手机上量清楚会慢多少，再做界面。
- **开发者选项 → 磁盘加密测速**：在三个临时文件上比「原来的读写方式」「合并读写」「合并读写加上加密」，约一分半。不碰虚拟机的数据，测完就删；中途 App 没了，下次打开也会删。
- 它也检查数据对不对：写进去再读回来，还会由 App 自己解开几块核对。
- 每一项都不慢于 10 % 才算过。看不清的会说看不清，不会当成过了。
- **一处小的安全修复**：以前虚拟机里有 root 的程序能在数据盘开头写一个文件名，下次开机时让内核去打开 App 的别的文件。现在不认了。
- 现有虚拟机的读写方式没有变。

**请你这样测**：
1. 先正常开一次机，确认和以前一样。
2. 把虚拟机关掉，手机别太热、别边充电边测，留出 1 GB 空间。
3. 开发者选项 → 磁盘加密测速，测的时候别切走、别锁屏。
4. 测完点复制，把结果贴给我。

### v151：处理器画的画面也能显示（只在电脑上测过，待真机验证）

- **原因**：和 v150 的相机是同一个。应用用处理器画完一块画面，渲染器只收到一个地址，取不到内容。v150 只修了相机，别的（老应用的软件画面、一部分软件解码的视频）还是空的。
- **修法**：渲染器向虚拟机的内核要这块内容（内核补丁 0140）。没有应用这样画的时候不多做任何事。
- **一起修的**：
  - 应用用处理器读 YUV 画面时，官方的图形库会写坏自己的内存，应用可能会崩。现在让它走大小正好的那条路。
  - 有些宽度的 YV12 视频会错位。
  - 等显卡画完时不再占着别的画面要用的锁。
- **诊断摘要**「相机」一段的「缓冲更新」那行，后面多了取回多少次、平均多久、最长多久、没等到几次。
- **代价**：电脑上更新一张 1080p 约 4～6 毫秒，手机上还不知道。
- **没堵的口子**：虚拟机里的恶意应用如果自己拼图形指令，能读到虚拟机里别的应用的画面缓冲。这是官方模拟器图形方案本来就有的弱点，这一版让能读到的多了一类。手机上的东西读不到。

**请你这样测**：
1. 先确认开机、滑动和以前一样流畅。
2. 在虚拟机里放几段视频，本地的、网页的都试一下，看有没有画面、会不会错位。
3. 用一会儿以后，复制一份诊断摘要。

### v150：虚拟机里的相机不再是黑的（只在电脑上测过，待真机验证）

- **现象**：v149 在主力机上打开浏览器的扫码，状态栏有绿色相机标志，取景框也在，画面全黑。
- **原因**：相机驱动写完画面，gralloc 放开缓冲时只发来一个地址（`rcUpdateColorBufferDMA`），让主机自己去虚拟机的内存里取。我们的渲染器没接这一步，取到空的，还答了成功。选「真实」还是「图片代替」、开不开直通都一样黑。
- **修法**：渲染器写进虚拟机的那张画面自己也留一份，来取时给它。一张只用一次，尺寸和排列要对得上，缓冲是后来才建的就不给，不会让别的 App 看到旧的相机画面。
- **诊断摘要多了「相机」一段**：手机的镜头开没开、来了几张、给了虚拟机几帧、没有画面是为什么、渲染器取到没有。只有数字和固定的话，没有画面内容。
- 选了「真实」，可是手机的相机权限没了（比如只允许了一次）：虚拟机里用到相机时会再问一次。手机的相机开了却没有画面，会自己关掉重开。
- 选了「真实」但暂时没有画面时，虚拟机里是深灰的，不是黑的；黑的说明关着，或者 App 不在前面。
- **还没修的**：别的由处理器画、再交给显卡的内容（老应用的软件画面、一部分软解的视频）走的是同一步，按代码看也会是空的，手机上没见过、没试过。要改内核，后面单独做。

**请你这样测**：
1. 打开虚拟机里的扫码或者 `webcamtests.com`，看有没有画面，方向、颜色对不对。
2. 前后镜头各试一次，再装 Open Camera 拍一张照片。
3. 不管好坏，都复制一份诊断摘要。

### v149：新界面（只在电脑上测过，待真机验证）

- 所有页面换成新样子。底部四个导航：设备、系统库、实验室、设置。功能都还在，换了位置的看下面。
- **首页**最上面一句话说它现在在不在读你的位置、相机、传感器；下面是这台手机，点「进入手机」就进画面。开着时的小图每 20 秒取一帧，不是真画面；开了防截屏的那台不取。
- **这台手机的页面**：隐私权限、系统、快照、设置，下面是常用工具和运行情况。Root、引擎、日志、自检、adb、开机自动启动在「设置」里。
- **快照**：开着机也能点，会先问一句，关机以后再拍或恢复，之后不会自动开机。
- **开机没成功**的页面能直接看原因、换个方式再开；存日志要多点一步：看日志 → 右上角菜单 → 存成文件。
- 主题色是紫（默认）、蓝、青、玫红，以前选琥珀的变成紫，选薄荷的变成青。
- 内核、虚拟机里的程序和 v148 一样，只有 App 界面变了。

**请你这样测**：
1. 首页：开着机时小图有没有画面；停在首页时虚拟机里的声音、下载正不正常。
2. 进画面、退出来、切到别的 App 再回来，画面都在，滑动和以前一样顺。
3. 开着机点「拍快照」，它会先关机再拍。
4. 找不到以前的哪个功能，或者哪里字挤在一起，截图给我。

### v148：关机时内核会停在最后一步（只在电脑上测过，待真机验证）

- **现象**：v147 在主力机上用了 10 分钟，关机最后一刻虚拟机退出码 139，摘要里是「faults in the fault handler, its stack is full」。
- **原因**：内核给每个核收信号用的栈只有 16 KB。缺页处理完要开中断时，等着的核间中断进来，它收尾时做 RCU 清理又缺了一页：第三层信号现场要 4704 字节，只剩 4656。三件事都是正常的，只是栈不够。以前也不够，v146 多用了 80 字节才碰到底；不只关机时会发生。
- **修法**：补丁 0139，每个核 64 KB。`/proc/cohost` 多一行 `irqstack used`，记最多用过多少。

**请你这样测**：照常用，关机时不再报错就行。

### v147：修 v146 开不了机（主力机上已确认能开机）

- **现象**：v146 在主力机（安卓 14 虚拟机，同址模式）上每次都在 0.3 秒停下：`failed to allocate bionic_tls: No such file or directory`，接着 `Attempted to kill init!`。这时还没挂载磁盘，虚拟机的数据没有动过。
- **原因**：补丁 0130 让同址模式的每个入口记一个标记 `ipi_open`。它是内核自己的 `__thread` 变量，要先把线程指针换回内核的再写；编译器却在换之前就读好了线程指针，于是写进了虚拟机程序的内存（它的 TPIDR_EL0 + 0xf8）。对 init 来说，那里正好是启动参数表的 `AT_PAGESZ`：页大小没了，第一次 `mmap()` 的长度成了 0。开关 `um_soft_ipi` 关着也会写，所以换图形、去掉 KernelSU、去掉加速都没用。
- **修法**：补丁 0138，写标记的代码放进单独的函数，每次重新读线程指针。
- **为什么没测出来**：主机单元测试用普通变量代替线程指针。现在每次编内核都由 `tools/check-entry-tls.sh` 看机器码，它对 v146 的内核会报出那 5 个入口。
- 其余和 v146 一样，见下面两节。

**请你这样测**：直接装上（不要卸载旧的），什么都不改，开一次机。

### v146：传感器、定位、相机由你决定，更多加速，新图标——主力机上开不了机，v147 修

- **隐私权限**（虚拟机详情 → 隐私权限，每台单独设，默认都关）。复制出来的和从备份导入的，三项都要重新选。
  - **传感器**：安卓 10 到 17。只向手机要虚拟机里有 App 在用的那几个，不用了就停。第一次带着传感器开机会关掉虚拟机里的自动旋转，想要可以再打开。
  - **定位**：安卓 14 及以上。真实、模糊（给约 3 公里见方那一格的中心，约三分之一的地方差不到 1 公里）、指定位置。模糊的 5 分钟没有新的就不再给。手机的定位开关关了又开，会自动再要一次。
  - **相机**：安卓 14 及以上，第一次打开要重启虚拟机，画面最大 1280×960。手机的前后相机，或者用图片代替。切到别的 App 时停下，虚拟机里看到黑画面。
  - **防截屏和录屏**：打开后手机和别的 App 截不到、录不到虚拟机的画面，最近任务里是空白；App 自己工具栏里的截图和录屏照样能用。
  - 用真实位置或真相机要给 App 手机的权限。在手机设置里收回权限，系统会结束 App，虚拟机也就关了。
- **相机关着时，安卓 14 起会多停一个服务** `vendor.camera-provider-2-7-google`（它画三个假相机），并从 VINTF 清单里去掉。开机有问题先看 vinit 的 `camera_hals()`，日志里那行是 `camera off` 或 `camera back front`。
- **同址加速多了三项，默认都关**：「关中断不问宿主」（补丁 0130，`um_soft_ipi`）、「内存整块给」（0137，`um_anon_contig`）、「内核用大页」（0136，`um_host_huge`）。逐项测试现在是 12 步，最后一步会逐次核对信号是不是真的放开了，记错过就算没过。
- **M0 基准**点一次给全（约一分半）：创建进程和线程、管道和 futex 往返、缺页、文件读写、空着时每分钟用多少 CPU、系统设置冷启动，以及开着的加速在同一次开机里关和开的对照。
- 电脑上的缺页测试里，连着写新内存每页从 1.1–3.9 微秒（看空闲页散不散）降到 0.43–0.55 微秒，不算信号的开销。**手机上快多少还不知道**，不要写进介绍。
- 新图标「锁孔」，状态栏的小图标也换了。
- 修了一个老毛病：导入系统、存储、下载系统、开发者选项里的测速框等页面，状态变了却停在旧样子（比如导入已经失败，还写着「正在处理」）。原因是 `LiveTick` 里参数没变的组件被 Compose 跳过，现在里面整块都会重画。

**请你这样测**：
1. 什么都不改，开一次机。开机时间和以前差不多，相机 App 说没有相机。
2. 相机：选「图片代替」→「测试画面」，重启虚拟机，打开相机，白色三角应朝上。GSI 不带相机软件，要自己装一个（比如 Open Camera），或者用浏览器开网页相机测试。再选「真实」，看前后镜头的方向和颜色。
3. 定位：选「真实位置」，在虚拟机里开地图；从快捷设置关掉手机定位再打开，页面几秒内会跟着变。关掉地图后，手机状态栏的定位标志应该消失。
4. 传感器：打开后重启虚拟机，转动手机看反应。
5. 先跑「同址逐项测试」。全过了再打开「关中断不问宿主」「内存整块给」「内核用大页」，开机一分钟后跑「M0 基准」，把文字发回来。

### v146：缺页和新进程的账、三个默认关的开关——只在电脑上测过

- **补丁 0135**（一直开着，只计数）：`/proc/umlstat` 和 `/proc/cohost` 多了 `fault_*`（每种缺页的次数、时间、宿主 `mmap` 次数）、`fork_steps`、`fork_minflt`。M0 里 fork 的 5.5 毫秒还有约 2.2 毫秒说不清，靠它查。
- **补丁 0136** `um_host_huge=1`：内核映像和 `struct page` 请宿主换成 2 MB 页，新进程少缺页。手机的内核让不让不知道，不让就和没开一样。内核映像里有四块跨着不同的权限，换不了。
- **补丁 0137** `um_anon_contig=1`：连续写内存时一次给一整块连续的页，不多占内存；`um_anon_around=N`：零散的写也给 N 页，多占内存，电脑上是亏的，先别开。
- 0136、0137 在「同址加速」里有开关（`um_anon_around` 只能写在附加内核参数里）。都没在虚拟机里开过机；为什么这么做、电脑上的数、手机上要比什么：`docs/cohost.md` 第 18 节。

### v145：手机内存不够时更早归还——单元测试通过，归还部分没在手机上试过

- **原因证实了**：主力机的退出记录写着 2026-12-25 11:31:06 原因 3（内存不够）、重要性 125（前台服务）。那次给了安卓 17 9728 MB，App 在后台时来电话，被系统关了。
- **v144 该还没还**：同一台手机，安卓 17 改成 4608 MB 开了 6 分钟，手机可用 1620–1875 MB，低于 1888 MB 的线，虚拟机一直占 3525 MB，日志里一行「内存归还」都没有，开关是开的。多半是系统服务报的可用内存偏大（安卓 15 初版及以前的 AOSP 把 Cached 全算成可用，虚拟机占的也在里面；AOSP 16 不这样，一加的系统不知道），没有证实。现在一律读 `/proc/meminfo` 的 `MemAvailable`。
- **日志说得清**：每次开机后第一眼记一行「内存归还：第一眼」：两个可用内存、低于多少才还、虚拟机占多少、当时的决定。该还的时候有别的事挡着，记「该还没还」和原因，同一个原因一阵只记一次。摘要里各留最后一条。桌面出来后 150 秒内不看，那时先记一行说明。
- **看得更勤**（`MemGive`）：在后台、或者手机剩的内存不到三分之一时每 2 秒看一眼（只读一个文件），平常还是 20 秒。切到后台约 1.5 秒后，手机不宽松就先还一次；在后台几秒里掉得很快，不等到紧张就先要一次，之后真的很紧张了，隔 10 秒就能再要。
- **不乱关自己**：手机杀掉虚拟机的一个借用进程、内核只好停下的，不再算成「归还内存弄坏的」；一次没还成也不再整次开机都不试，连着三次才停。
- **占得太多慢慢收回**：虚拟机占的超过手机的 45%，而且在后台或者手机不宽松时，每次收回最多 1 GB；一直占得多就越隔越久，最长 32 分钟。手机内存够用时不打扰虚拟机。
- **内存不够被关以后提醒一次**（`MemHint`）：下次打开 App，首页和这台的概览里说一句，给一个「改成自动」或者改小一档的按钮；不点就不改。点了「知道了」或者自己改过内存就不再提。一加的 `o-kill` 记成「手机自带的清理」，数字的意思没有公开说明，内存给得超过手机的 45% 才提醒；还没到桌面就被它关掉的，照旧不带直通或加速再开。

### v145：编译 bpf 程序，默认关——只在电脑上测过

- **补丁 0129**（开发者选项「编译 bpf 程序」：关 / 只自测 / 开，内核参数 `um_bpf_jit=0|test|1`）：把 bpf 程序编译成机器码再跑，安卓 17 带回调的网络程序要它。没开到桌面时 App 会自动不带它再开。
- **开之前内核先自测**，没过就不开。同址模式下内核代码在两种进程里跑，出错读内存时走的路不同（内核进程是 `segv()`，借用进程是 `cohost_kernel_fault()`），所以坏指针那几项两边各测一遍。自测时再写开关报 EBUSY；自测把进程弄没了，之后一直报 EIO，读 `/sys/module/kernel/parameters/um_bpf_jit` 能看到原因。
- 补丁 0118 不受影响，要让 17 用带回调的程序还得另外写 `um_bpf_uname=0`。「内核能力」在最后两项打开它试一次，结果里写明平时是关的。
- 电脑上的测试（`bench/uml/tests/bpfjit`）：1000 个随机程序，编译的和解释的结果一样；故意弄坏的 7 个编译器、6 个出错处理都认得出来。查不了指令缓存、多个 CPU 和手机让不让执行。
- **内核的 BTF 不加**：实测内核大 3.92 MB，APK 约大 1.3 MB，每次开机多占 3.73 MB 内存；「内核能力」能多过 4 项，平时开机用不到。安卓 17 的 16 个平台 bpf 文件里有 11 个要它，没有它照样开到桌面（v142 的日志）。以后哪个版本没有它就开不了机再加。

### v144 和 v143 新内核在主力机上的结果（2026-12-25）

- v143 起的新内核第一次在主力机上开机：安卓 17 用时 18.1 秒，6 分钟没有原生崩溃，直通漏帧 0，声音放了 11 次没断流。
- 「内核能力」247/247，平时要的都不缺；缺的 5 项是 bpf 回调（要编译 bpf 程序）和 4 项要 BTF 的统计。v143 加的虚拟电池、`/dev/ion`、`/proc/um_give_back` 等都没有报缺。

### v144：「App 退出」不再被 App 自己的重开挤掉——单元测试通过

- 主力机 v143 的第一份摘要：最近 4 次里 3 次是信号 9，描述写着 `exit_self_进程号_用户号`，用户号是 App 自己的，12:19:30 那次正好接着一次开机，所以是换图形方式时自己重开。要找的那次（11:31 左右，来电话时）没排进来。
- 现在认得出这种，不列，只说有几条；别的列到 8 次，再写明系统一共记着几条、最早到什么时候。内核和虚拟机里的程序和 v143 一样。

### v143：手机内存紧张时，虚拟机把用不到的内存还给手机——电脑上测过，没在手机上跑过

- **起因**：v142 的安卓 17（9728 MB 内存）在后台时来了一次电话，App 整个没了。那一分钟里最忙的虚拟机进程有 41126 次读盘缺页，以前的日志最多 214 次，多半是手机内存不够，日志证明不了。虚拟机以前从不还内存：安卓用过又放掉的页，一直占着手机的。
- **补丁 0128**（`mm/um_give_back.c`，`/proc/um_give_back`）：写 `cache= free= keep=`（MB），先把已经空闲的页在内存文件里打洞还给手机；不够才丢一点没人用的文件缓存，再还一次。三步各有时限（3 秒、1.5 秒、1.5 秒）。读这个文件能看到还了多少、丢缓存用了多久（`cache_ms`）。先把块从分配器里摘出来再打洞，正在用的页不会碰到；不写就什么也不做。主机上的测试：六个进程一边分配一边归还，十几万次没丢一页。
- **App**（`MemGive`）：每 20 秒看一次手机内存，紧张了才请虚拟机归还。很紧张时离上一次满 1 分钟就能再要；一直紧张越隔越久，连续宽松 10 分钟才从头数；开机头 150 秒、关机、快照、备份、各种测试和实验室里不做。归还后一分钟内虚拟机出错停了，自己关掉这个开关。开关在开发者选项「手机内存紧张时归还内存」，默认开。日志里找「内存归还：」。
- **内存设得太大会提醒**：设置里直接说手机放不放得下、建议多少，不改用户设的数。

### v143：App 没了会说是怎么没的——单元测试通过，没在手机上试过

- **以前**：开着虚拟机时 App 没了，日志停在半截，下次打开只会说「可能是手机清后台，也可能是直通引起的」。
- **原因**（`AppExit`）：虚拟机起来时记下自己的进程号，下次打开 App 向系统要退出记录（安卓 11 起），说成一句话：被强行停止、被手机清理、装了新版本、内存不够、闪退、原生崩溃、没反应、手机重启过、看不出来。分不清的就写分不清：「强行停止」可能是从最近任务划掉、一键清除、在系统设置里点的，也可能是手机自己清理，四种都写上。
- **摘要**：多一节「==App 退出==」，那次开机的摘要第一行就是原因；下面照抄系统的原始值，崩溃的附几行位置，再列系统记着的最近 4 次（App 自己重开的不列）。那次开机的摘要会自动补进「历史」。已经点了关机、还没关完就没了的，写「正在关机时 App 没了」。
- **看护**：明确是用户、手机的清理或者装新版本的，不怪 GPU 直通和同址加速，也不拦自动开机（直通还没开到桌面就没了的，打开 App 时先不自动开一次）；崩溃、内存不够、看不出来的和以前一样。
- **手机内存**（`PhoneMem`）：开着虚拟机时每分钟、和系统提醒收内存时，在日志里记一行可用内存、交换区和虚拟机占了多少。日志现在每秒写进文件，App 突然没了只丢最后一秒左右。
- **手机媒体音量是 0 会提示**：虚拟机放了两秒有声的东西，手机的媒体音量却是 0，弹一句提示（一次开机只说一次）；一键自检和摘要里也写。
- **系统清单**：Google 的安卓 15–17 和安卓 13 模拟器镜像标「能开机」（2026-12-25 主力机的结果）；不带谷歌套件的 14 也标了，但它只在电脑上开完过机，手机上开的是原版 14。带谷歌套件的 14 和别家的都没试过。

### v143：安卓 10、11 的 `/dev/ion`，虚拟电池，几项官方内核都有的能力——电脑上测过，没在手机上跑过

- **补丁 0127，`/dev/ion`**：安卓 10、11 的编解码器只从这个设备要缓冲，新内核里早就没有了，所以安卓 10 一直放不出声音和视频。现在用内核自己的共享内存做了一个小的替身，vinit 认出是安卓 10、11 才打开，别的版本没有变化。要关掉：附加内核参数写 `um_ion=0`（安卓 11 会退回 gralloc 的内存）。开着 GPU 直通时没有它。
- **补丁 0125，虚拟电池**（开发者选项「虚拟电池」，默认关）：内核命令行有 `vmbatt=电量,状态,插电,温度[,毫伏[,微安时]]` 时，多出一块电池和一个充电器，安卓的健康服务直接读它，开机第一秒电量就对。之后手机的数写进 `/sys/devices/platform/9020000.goldfish_battery/vmbatt`，变了才写，最多一分钟一次；写 `none` 就是没有电池。安卓看到 0% 又没充电、超过 68 度、`capacity_level` 是 Critical 都会自己关机，所以驱动里电量最低 2%、温度最高 60 度，也没有 `capacity_level`。关着时照旧用 `cmd battery set`（「电量跟随手机」），两样不会一起用。附加内核参数里自己写了 `vmbatt=` 的，那次开机一直用写的数。开不了机时自动恢复会试一次「不带虚拟电池」。
- **补丁 0126，fs-verity 内置签名**：编进了内核，默认关，所有版本都和以前一样。要试写 `um_verity_sig=1`。打开后，签名对不上的文件会打不开，所以没有给安卓 12、13 自动打开。
- **内核多了几项平时不动的能力，新的官方内核（安卓 15 起）都有**：按进程的读写统计（taskstats、`/proc/PID/io`）、`kcmp`、`hidraw`、WireGuard。都不建网卡，「等 CPU、等磁盘」的统计默认不记。它们改了 `task_struct`，内核、`kernelsu.ko` 和 KPM 模块必须同一次编出来（`build-app.sh` 就是这样）。
- 一键自检加了「电量」一项，内核能力加了 `dev.battery`、`dev.ion`、`proc.io`、`sys.kcmp`、`sys.give_back`。

### v142：对照官方安卓内核补全——主力机上安卓 13、15、16、17 都到了桌面（2026-12-25）

- **补丁 0123，安卓 13 反复重启**：内核没有 `xt_quota2` 时，netd 给流量提醒设额度报错 121，安卓 13 的 system_server 不接这个错，每 5 秒重启一次（手机日志里见过）；10–12L 记一行 “problem registering for global alert” 然后继续；14 直接忽略。都查过官方镜像里的字节码，15 起没查过。现在移植了 quota2（连同 IDLETIMER 的通知）。测试：`bench/uml/tests/quota2/check-quota2.sh`。
- **补丁 0124，共享内存设备 `/dev/dma_heap/system`**：安卓 12 起的软件解码器从这里要缓冲，以前只在 GPU 直通时有，平时系统提示音会因为要不到内存放不出来。现在没开直通时由内核自己的堆来做；直通开着时和以前一样用手机的堆。内核参数 `um_dmaheap=0` 关掉。测试：`bench/uml/tests/dmaheap/check-dmaheap.sh`。
- **补丁 0122，跟踪类 BPF 和 perf_event_open**：只有软件事件和跟踪点，没有硬件计数器和 kprobe。默认看不见（和以前一样报不支持），「附加内核参数」写 `um_bpf_trace=1` 才打开。安卓 17 现在靠下面的空表，不靠它。缺页、对齐、模拟这几种计数一直是 0。测试：`bench/uml/tests/bpftrace/check-bpftrace.sh`。
- **补上的选项**：官方内核都开、平时不动的一批，有 VPN（IPsec）用的算法和 AH、IPCOMP、MIP6，组播，dm-crypt、dm-snapshot，configfs，rpfilter，流量整形。去掉了 `RSEQ`：官方内核也不开。
- **安卓 10–13**：第一阶段先清掉 umask。以前 `/dev/null`、`/dev/urandom`、`/dev/ptmx` 是 0644，这几版的 ueventd 不补，普通进程的 `>/dev/null` 全部失败，App 写联网检测地址的命令也跟着失败。没有 dma_heap 时（安卓 11 总是），软件解码器改用 gralloc 的内存；安卓 10 没有这条路，暂时放不出声音。清 umask 对 14–17 也有效，第一次开安卓 14 时留意一下。

### v142：反复崩溃马上说清楚，不乱怪 GPU 直通——单元测试通过，没在手机上试过

- **怎么算**：到桌面之前，zygote、surfaceflinger 这类少不了的服务四分钟里自己退出 4 次，或者一共 5 次，就算「反复崩溃」。状态里写清是谁、几次；取到崩溃记录后再写崩在哪个库的哪个函数。虚拟机不自动停，只有一种例外：开着直通、每次都崩在图形库里的，App 马上自己重启一次、换成兼容图形，30 秒没重启就停掉再开。
- **怎么办**（`CrashBlame`）：每次都崩在同一处、又和图形没有关系的，不换兼容图形，最多原样再开一次；访问内存出的错，先不带同址加速，再试安全模式；崩在图形库里又开着直通的，换成兼容图形；不知道崩在哪儿的照旧一样样换。只崩过一次的，下一次还崩在同一处才算系统自己的毛病。
- 反复崩溃以后虚拟机又被手机关掉的，原因还是写反复崩溃，不记成直通没成。
- system_server 的 Java 异常也收进崩溃记录；安卓 17 的崩溃记录不再把进程名写成「?」。
- 没开成的那份日志一直留着，点「重启」的那次也留在「历史」里；摘要第一行就是原因。

### v142：Android 17 的 system_server 不再每 11 秒崩一次——主力机上确认（2026-12-25）

- **原因**：GPU 内存统计的 bpf 程序是 tracepoint，我们的内核加载不了。16 QPR2 起的 bpfloader 一个程序不行就整个对象都不放，表 `map_gpuMem_gpu_mem_total_map` 也就没有。读它的 `libmeminfo` 打不开就直接 abort，AMS 开机后算内存时必定走到（`AppProfiler.collectRssInBackground`）。14 的同一段代码只当 0；15 到 16 QPR1 的 bpfloader 照代码看是先放表再加载程序，表应该还在，那就什么都不用补。
- **做法**：`vinit/bpfmaps.c` 接在 bpfloader 后面跑，把缺的表补成空的（`ROWS` 那张小表：类型、大小、属主、权限照系统自己的）。已经有的不碰，所以内核以后支持了也不冲突。读出来是 0，别的统计照常。15、16 还补 `gpuWork` 的两张，缺了 `gpuservice` 会崩。
- **怎么接上的**：vinit 在写着 `exec_start bpfloader` 的 rc 末尾加一段同样触发条件的动作（`bpf_maps_rc`），`zygote` 在它之后才起。程序放在 `/postinstall`。只对 15 起的系统做，14 和更老的不变（拿真的 14 镜像比过，vinit 改出来的文件和挂载一样）。补不了也不挡开机。
- **别的表**：17 QPR2 里读那 8 个没加载成的对象的程序都反汇编查过，只有这一张缺了会 abort，别的都是记一行错误就跳过。以后又见到 `BpfMap…abortOnMismatch` 的崩溃，先查清楚键和值的大小、标志，再往 `ROWS` 加一行。
- 离线测试：`bash android/vinit/bpfmaps-test.sh [真的 system 目录…]`（要 root，挂一个新的 bpffs，照反汇编出来的读法读；不开虚拟机）。

**手机上要看的**：开 Android 17，日志里有一行 `vinit: bpf 空表：补了 map_gpuMem_gpu_mem_total_map…`，system_server 不再反复重启。

**内核能力自测跟着改**（标签、新检查；电脑上测过，没在手机上跑过）：
- **多一种标签 `off`**：有意不做的，表里写一句为什么，不算缺，页面上收在最后一组。有 pstore、incremental-fs、sdcardfs、default-key、ashmem、uclamp、rseq、uffd 的 MINOR、fuse 和 kprobe 类的 bpf。还打算做的（内核 BTF、JIT 回调）写「以后做」，照旧算缺。
- **跟踪类的 bpf 真跑一遍**：这次测试多传 `um_bpf_trace=1`，把程序挂到 `sched_switch` 上数次数、再摘下来，`tracepoint` 和 `raw_tracepoint` 各一次。平时开机还是关着的，结果里会写明。同一个开关还管 `perf_event_open`（simpleperf 要它），所以 `sys.perf_event` 报好也只是说这次测试里好。跑的时候内核报过错或警告，就不说能用。
- **安卓 16 QPR2 和 17 算不算缺开机必需的**，看补空表那条路通不通（`bpf.gpu_mem_map` 真跑一次 `bpfmaps`），不看跟踪类的。更早的 16 不受影响，可这里分不出是哪个 16，说明里写着。
- **新检查**：`dev.dma_heap`（要一块、两个进程读写、还掉）、`sys.uffd_move`（边读边搬内存页）、`bpf.event.gpu_mem`。没在手机上跑过的内核代码（前两样，和跟踪类的全部、`perf_event_open`）都排在表的最后，内核停在那里也不丢前面的结果；测试会查这个顺序。`quota2` 那几项只问有没有、不装规则，留在 iptables 那一组。能力有、内存内容却不对的，错误以 `DATA` 开头，App 放在最前面说。
- 这台电脑没有 dma-buf 的堆，也没有 gpu_mem 事件：前一项拿 memfd 顶替着测过逻辑，后一项「好的时候报好」没见过。

### v141：内核能力自测——电脑上测过，没在手机上跑过

新系统开不了机，常常是内核少一样东西，以前要一次次开机才能一样样找出来。现在「开发者选项 → 内核能力」开一次很短的虚拟机，把安卓 10–17 要用的内核能力逐项试完就关机。

1. **怎么跑**：App 传 `vm.kcheck=only`，vinit 只跑 `/kcheck 0`（0 = 全部版本，每项自己写着哪几版要用）就关机，没有磁盘。只认 `only`，平时开机不跑。运行模式用这台实际开得了的那种：自动恢复记着用安全模式的，就按安全模式测。
2. **查什么**：`vinit/kcheck.c` 是程序，`kcheck_table.h` 是表，`kcheck_fn.h` 是各版本 bpf 程序用到的 helper。除了「有没有」，出过事的都真用一遍：
   socket 存储建了再读（补丁 0119）、memfd 答 `ASHMEM_GET_SIZE`（0121）、`mmap_rnd_bits` 照 init 的写法写（0002、0120）、binderfs 挂上开三个设备、userfaultfd 缺页给 SIGBUS 再补上、挂着 netd 那些程序收发 TCP 和 UDP。
3. **标签**：`fatal` = 缺了开不了机，`part` = 只少功能或说不准。只是照代码推的写「推断」，界面上分开说。安卓 14 在这个内核上能开机，所以它也要的 `fatal` 要是报缺，多半是标错了：界面和通知第一句就这么说，不拿它说哪版开不了机。没试成的（`skip`）、试了两次都卡住的（`stuck`）、两次都被信号打死的（`crash`，界面上说「把自测程序弄崩了」）单独说「没法判断」，不算缺，也不当成没事。没缺也不保证能开机。
4. **没测完**：内核停了、卡住了，结果里写停在哪一项（每项开始前先打 `KC run 名字`）。最后那行的项数和收到的对不上，也算没测完。那次的日志 `kcheck.log` 就是结果，App 中途没了也看得到。
5. **加了新系统**：把它的 bpf 对象取出来，跑一遍 `tools/need-scan.py`（用法在文件头），列出表里还没有的：map、程序类型和挂载点、helper、不认识的段，还有版本范围没包含的。`tp_btf`、`iter`、`fuse` 三类的 helper 没法单独试，只列出来。
6. **电脑上测过的**：`bash android/vinit/kcheck-test.sh`（要 root，直接在电脑的内核上跑，不开虚拟机）。电脑没有 IPv6、binder、dm-verity、SELinux，这几项「好的时候报好」没见过，要看手机。

**请你这样测**：关掉虚拟机，开发者选项 → 内核能力 → 开始测试，把「复制」的内容发回来。

### v141：开不到桌面时自动换个方式再开——单元测试通过，没开过机

- **以前**：没开完机只会怪同址模式；每次开机超过 2 分钟才重启的系统会没完没了地重启；停下时还会劝人去还原 init_boot，多半没用。
- **看原因**（`BootVerdict`）：只认内核和 init 打在行首的话，取第一个原因。哪个服务让整机重启，和摘要用同一份解析（`LogDigest.Reboots`）。
- **怎么办**（`BootDoctor`）：点一次开机，最多自动再开 3 次，不管每次开了多久。第一次原样再开（碰巧失败一次不能就把 KernelSU 去掉），还不行才每次多去掉一样 App 自己加的东西：同址加速、安全模式、KernelSU、附加内核参数；安卓的 init 都没起来的，先去掉 KernelSU 和附加参数。GPU 直通开着时例外，第一次就先换兼容图形（v142 改过，见上面「反复崩溃」）。3 次用完还有没试的，下次点开机先按平时的方式开一次（可能只是手机一时出了毛病），还不行才从没试的那一样接着试。自动再开的运行模式和第一次一样，途中改了选项也要等下次点开机。去掉只管那一次开机：KernelSU 是换掉临时拼的 ramdisk，不写 init_boot，也不改用户的设置。
- **两次开机之间**：定了要接着开、还没开始的那一小会儿也算「正在开机」，自动再开、按钮重启、关掉这台换另一台都一样：不能开别的、不能删、不能做后台活，通知和唤醒锁都在；按停止就不再开。先点重启再点停止，也是不开了。从点开机起，任何时候都能按停止（进程还没起来时，准备到下一步才停）。换另一台时，那台还在关机就点「强制停止」只是让它快点关，不取消换。以前就在做的后台活（比如复制）等它做完再开。真的开不了就写明「没有再开」和原因。
- **不自动恢复的**：远程实验室开的机和它要的重启（包括重启用户自己开着的那台）、「两种模式对比」的第二次开机。没成就停下，也不写记录，GPU 直通没成也只在日志里说一句、不记成「下次用兼容图形」，免得测的不是要测的那种。例外：直通开机途中整个 App 没了（手机可能跟着重启过），不管是谁开的都记。以前记着的办法它们照样用，结果里的模式是实际用的那种。
- **不换方式、直接停下的**：数据分区出错、系统要求进恢复模式（多半想清空数据，App 不照做）、被手机系统杀掉。系统自检没过（bpfloader、netbpfload、netd1shot、apexd、vold、boringssl）最多关掉加速再试一次。
- **不算失败的**：到过桌面以后有人要求的重启（按钮、KernelSU、系统更新），多少次都行。到过桌面以后却是出了错的（服务失败、系统的救援程序）、要进恢复模式的、没说原因的，照原样再开，但也只有 3 次；中间有一次是正常要求的、或者在桌面上好好用了 10 分钟以上，就重新数。没到桌面时程序自己要求的重启（比如 `adb reboot`）原样再开，但也算在 3 次里。
- 读日志时 App 自己出错（比如内存不够）、内核还在跑的，先结束它再开下一次，不会两个内核同时用一个 /data。
- 点开机时要的一次性选项（KernelSU 安全模式、跳过 bpf 加载），到桌面之前自动再开的也带着。
- vinit 打出「失败：…」以后会一直等着、不会退出（比如镜像挂不上）：马上把原因写到状态里，不停它，也不换方式。改 vinit 的这个写法时，`BootVerdict` 要一起改。
- 开了 10 分钟还没到桌面只提示一句，不停它；用户自己关掉的话，下次开机先换一样。
- **记住有用的**：换了方式才到桌面的，记在这台的 `recovery.json`，以后都这样开，界面上有一行说明和「按原来的方式再试」。后来碰巧又失败一次、被手机杀掉、再开到一半被停掉，都不会忘；能换的全试过还是不行，最后按原来的方式试一次，另一种方式到了桌面才换掉它。换了系统或 App 版本、恢复出厂、恢复快照就作废；复制、快照和备份都不带它。
- 和另外两个看护的分工：GPU 直通开着时总是先怪它（v142 改过，见上面「反复崩溃」）（`GpuGuard` 自己记；自检没过、数据分区出错这些除外）；`CohostGuard` 只管到过桌面的那次。
- 诊断摘要里多一节「==自动恢复==」：每次用的什么方式、停在哪、为什么。

### v140：直通错位的测试矩阵（没在手机上跑过）

- 填 `gmem` 时画面会错位，原因还没有定论，所以默认一直是 `sysmem`，这一版也没变。「GPU 直通测试」的最后一步多了 `tiles.matrix`：在手机上用小画面挨个试十几种画法，看哪一种会错，错了再逐个试候选的修法，最后给一行结论。读法见 `docs/gpu-turnip.md`。
- 候选修法在 Turnip 补丁 0008 里，都要用 `TU_DEBUG` 的词打开，平时不生效。

### v140：安卓 10 到 13，官方模拟器镜像（没开过机）

- 这几版的 GSI 配不上 Android 14 的 vendor（没有 34.0 的策略映射和 VNDK 34，合成服务是 HIDL 的，还要 32 位的 mediaserver），所以换个办法：「下载系统」里加一组「Google 官方模拟器镜像」，5 份（API 29 r08、30 r02、31 r03、32 r02、33 r02，`default` arm64-v8a），system 和 vendor 是同一套。来源、许可和 A14 原版一样；SHA-1 取自谷歌的清单，SHA-256 是自己算的，两个都核对。
- **App**：导入的系统目录里多了 `vendor.img`、`product.img`、`system_ext.img`（有的才有）和 `API`（安卓的 API 级别）。有 `API` 就是自带 vendor：开机、新建都不要 Android 14 原版，`vm.disks` 按有的分区列。
- **vinit** 从 vendor 的 build.prop 认出 API 29 到 33，按版本处理：没有的目录跳过，10 的 `/init.rc`，fstab（10、11 不能带 latemount），要停的服务、清单、沙箱策略、VINTF 等级。14 和 GSI 走原来的路：新旧两份 vinit 对同一个 A14 镜像跑出来的文件和挂载逐字节一样。
- **安卓 10 的 /sdcard** 靠厂商内核的 sdcardfs，我们没有。`vinit/sdcard.c` 是用标准 FUSE 写的替身，只在 10 上盖掉 `/system/bin/sdcard`。
- **用不了的**：GPU 直通、改刷新率（固定 60 Hz），App 里直接说「这个系统用不了」。转屏、剪贴板、联网检测、自检按老版本的命令做了分支；安卓 12 起读剪贴板可能会弹「已粘贴」。
- **开机路上会直接重启的地方**逐个查过（读源码，关键处反汇编或查过真镜像里的程序；没开过机）。查到四处，都已改：
  - 10 到 13 的 init 要往 `/proc/sys/vm/mmap_rnd_compat_bits` 写 16，没有这个文件就重启：内核补丁 0120。
  - 10 的 init 直接用环境变量 `INIT_STARTED_AT`，没有就崩溃：vinit 给它。
  - 10 的 init 要内核直接给出 `/dev/binder`，我们的内核用 binderfs，不给：vinit 照 11 的做法先挂好，建三个链接。
  - 11 的 apexd 和 ueventd 抢跑，`/dev/block/loopN` 出来得慢就失败重启（12 起会等）：vinit 先建好 8 个。
- **没查出问题的**：这五版的 BPF 程序和表，在开发机的内核（6.18，不是我们这个）上全部能加载，只有跟踪类的在我们的内核上加载不了，它们不是必需的；vold（不加密的 /data）、lmkd、servicemanager、healthd 也没看到会退出的地方。10 的 init 最多等 ueventd 60 秒，特别慢的机器会超时重启，这个没有改。
- 离线测试：`KCONFIG=内核的.config vinit/old-test.sh 镜像目录…`（真镜像；给了 KCONFIG 还核对 init 写不成就重启的那几个文件）、`vinit/sdcard-test.sh`（真的挂 FUSE）。
- **最没把握的是画面**：老的 hwcomposer（29：composer 2.1 + gralloc 2.0；30、31：2.3；32、33：2.4）没和我们的渲染器一起跑过。

手机上要看的：先下 Android 13 新建一台开机；停住的话复制诊断摘要，看停在哪一步、有没有 hwcomposer 或 gralloc 的崩溃。13 能开再依次试 12L、11、10；10 还要看「传文件」（/sdcard）。内核要带补丁 0120，旧内核开不了这几版。

### v140：装了 KernelSU 的虚拟机关机时卸不掉 /data——编译和单元测试通过，没开过机

- **现象**：v136 主力机上关机，init 对 /data 报了 19 次「Cannot umount … Device or resource busy」，白等约 2 秒，最后带着没卸掉的 /data 断电；下次开机「EXT4-fs (ubdf): recovery complete」。
- **原因**（读代码得出）：`kernelsu.ko` 的 `manager/pkg_observer.c` 在 post-fs-data 时监视 `/data/system`，把查到的 `struct path` 一直留着，等于内核一直拿着 /data 的挂载。杀掉多少进程都没用，两家都一样。它是不是唯一占着的，不知道。
- **修法**：`uml.patch` / `uml-nova.patch` 里加好标记就放掉路径和 inode（标记自己会拿住 inode，卸载时由 fsnotify 放掉）。App 开机时会把 init_boot 里旧的 `kernelsu.ko` 换成新的，不用重新修补。
- **对数据的影响**：init 在卸载前后各 sync 一次，写进文件的东西都在盘上，下次开机重放日志就好；没卸掉不等于丢数据。拷 `userdata.img` 做快照、备份也一样，日志在镜像里；只是快照会一直标着「当时没正常关机」。
- **还不知道的**：有没有别的东西也占着 /data。摘要多了「==关机==」一节：试了几次、杀完进程以后行不行、哪些进程开着 /data 里的文件（init 自己跑的 lsof）、哪些 APEX 没卸掉。看的时候注意：
  - **只有调试版安卓的 init 才列谁占着**：官方的安卓 14 镜像、安卓 10 到 13 的模拟器镜像有这一步；安卓 16、17 的 GSI 是正式版，没有，摘要会直接写「不知道是谁占着」。SELinux 是强制模式时，调试版也只列挂载，不跑 lsof。
  - **列出来的也不全**：init 只把 lsof 输出的头 4 KB 和末 4 KB 写进日志，各四十来行，中间是一行「...」。平常只看得到 1 号进程和 lsof 自己。所以没看到进程不说明没有，看到的个数也只是「至少」；摘要会写明。
  - init 发完 SIGKILL 不等进程退完，马上只再试一次；第二遍 lsof 是那以后才跑的。所以「杀掉以后没看到进程」不能说明是内核占着，先看杀掉以前那一遍。两遍都完整、都什么也没看到，摘要才说「有可能是内核」，也只是猜测。
  - 解压过或更新过的 APEX，文件在 `/data/apex` 里，用循环设备挂在 `/apex` 下。有进程还用着里面的库，APEX 就卸不掉，/data 也跟着卸不掉。安卓 14 的 apexd 会报「Failed to unmount」，挂载留着；摘要会列出来。安卓 17 的 apexd 是直接摘掉（MNT_DETACH），不报错；17 的 init 又不列谁占着，所以这种情况在 17 的 GSI 上看不出来（反汇编两个镜像里的 apexd 和 init 看的）。
- **怎么验证**：装了 KernelSU 的那台正常关机，再开机，复制诊断摘要。「==关机==」里不该再有「重放了 /data 的日志」。装新版以后的第一次开机还会有，那是上一次关机留下的。手上有一份没有 KernelSU 的安卓 17 真实日志，/data 正常卸掉了；但那几次开机 5 秒就重启，系统还没起来，只能算旁证。

### v140：摘要最前面说清楚是谁让虚拟机重启的——单元测试通过，用一份真实日志核对过

- **起因**：安卓 17 每次开机 5 秒就重启，日志里写着 `Service 'netd1shot' (pid 512) received SIGABRT` 和 `Service netd1shot has 'reboot_on_failure' option and failed`，摘要的「bpf 加载」一节却写「没看到 reboot_on_failure / bpfloader-failed 的行」：它只认 bpfloader。
- **现在**：不管哪个服务，摘要最前面多一节「==谁引起的重启==」：服务名、被哪个信号结束或者退出码多少、各次开机的第几秒、几次、init 记的原因，再加它写进内核日志的最后几行（没有就说没看到）。那份日志上的结果是「服务 netd1shot 失败，让虚拟机重启了 3 次（各次开机的第 5.9、13.3、5.3 秒）：它被信号 SIGABRT 结束…；init 记的原因是 reboot,netd1shot-fail」。
- 也认 critical 服务反复退出，写法照 AOSP 源码，没有真实日志。init 自己重启、又没说是哪个服务时，摘要只写「重启前 1 秒内服务 X 没能启动，可能有关，不一定」：init 也会为 /data 挂不上之类的事重启，而安卓 17 每次开机都有一行无关的「Could not start」（`init_dev_config`）。安卓 10 到 13 的写法不一样（那一行里没有服务名），也认。关机时 init 自己杀 vold 也会打一行 reboot_on_failure，那是结果，不算。

### v139：Android 16、17 各再去掉一处开不了机的原因（没在手机上试过）

v138 之后把 15、16、17 的镜像从 init 到桌面又读了一遍，16、17 各有一处一定会挡住开机。都是读镜像和反汇编得出的，没有开机日志。

- **16（补丁 0121）**：16 的 `libcutils` 用 memfd 做共享内存之前，会先问 `ioctl(ASHMEM_GET_SIZE)`，答不出就去开 `/dev/ashmem`，主线内核没有这个设备；`SystemServer.run()` 一开头就要建共享内存，于是 system_server 每次都起不来。现在内核让 memfd 回答 ashmem 的那几个请求（大小、名字、权限、pin），别的文件照旧答 ENOTTY。QPR0、QPR1、QPR2 三份镜像都是这样。测试：`bench/uml/tests/ashmem/check-ashmem.sh`。
- **17（vinit 的 `libui_patch()`）**：17 的 `libui` 看到系统版本大于 35 就不认 gralloc 2、3，直接断言「gralloc-mapper is missing」；我们的 vendor 是 Android 14 的，只有 gralloc 3，SurfaceFlinger 会一直起不来，画面是黑的。gralloc 3 的代码还在 libui 里，vinit 开机时把这几处判断改掉，4、5 仍然先试。按指令的样子找，有一处不认识就一处也不改；17 的首个正式版、QPR1、QPR2 都核对过（首个正式版有三处，后两个各两处）；14 和更老的 libui 里没有这个判断。日志：`libui patch ok (改了几处)` 或 `libui patch skipped (原因)`。测试：`vinit/libui-test.sh <libui.so…>`。
- 17 的媒体模块（`com.android.media.swcodec`）里另有一份同样的 libui，在 APEX 里，这次没改（v167 改了，见上面）：不影响进桌面，但软件解码视频时 media.swcodec 会崩溃。另外 17 的缓冲队列不再替调用者去掉 gralloc 3 不收的两个老用途位（`Gralloc3 … invalid usage bits`），只见于老的 OMX 和软件渲染路径，看到这行日志再处理。
- **15** 没找到挡路的。15 以上默认用 userfaultfd 的垃圾回收，在我们的内核上没跑过；zygote 或 system_server 要是在回收内存时崩溃，先看这里。
- `android/kernel/build.sh`：`android.config` 里要的选项没生效就停止编译，以前只提示一行。已知在 UML 上没有的列在 `KNOWN_OFF`（当时五个；v142 起只剩调度的 uclamp 两个：RSEQ 官方内核也不开，不再要；PERF_EVENTS、BPF_EVENTS 由补丁 0122 补上，少了会停止编译）。

### v138：Android 17 不再 5 秒重启一次（没在手机上试过）

手机日志（v137，Android 17 QPR2 的 GSI，2026-12-25）：netbpfload 这一关过了（内核版本报的是 6.6.100），接着 `netd1shot` 收到 SIGABRT，init 以 `netd1shot-fail` 重启，连着三次后 App 停下。

- 原因在我们的内核。17 的 `libnetd_updatable` 开机自检会新开一个 socket，用 `getsockopt(SOL_SOCKET, 0x0AD01D01)` 去读自己的 BPF 程序在建 socket 时存下的数据；读不到就 `abort()`。这份数据放在 BPF 的 socket 存储里，内核只用 `kmalloc_nolock()` 给它分配内存；而这个函数要求 SLUB 能用 128 位的比较交换，条件是 `struct page` 按 16 字节对齐（`HAVE_ALIGNED_STRUCT_PAGE`）。arm64 的真内核选了，UML 的 arm64 没选，于是 `kmalloc_nolock()` 每次都返回空。发出去的 v137 内核反汇编里就是这样。
- 补丁 0119 把它选上。128 位比较交换用的是 arm64 自己的 LDXP/STXP 写法，不需要新指令。`android/kernel/build.sh` 生成配置后会检查这一项还在不在。
- 同样受益的还有别的靠 `kmalloc_nolock()` 的地方：BPF 的任务、inode、cgroup 存储和 BPF 定时器，以前也都用不了。
- 15 和 16 的 netd 里没有这项自检。
- 补丁 0120：加上 `vm.mmap_rnd_compat_bits`。Android 10–13 的 init 一定要写它，没有这个文件就重启；对 14 以上没有影响。整套的 10–13 镜像还没放进 App。

### v137：下载系统（GSI），Android 17 不再半分钟重启一次（没在手机上试过），联网检测换地址

- **下载系统**：系统库、导入页、新建页都有入口。42 份：谷歌官方 GSI 30 份（Android 10 到 17，带和不带谷歌套件），第三方类原生 12 份（TrebleDroid、phhusson、Infinity X、DerpFest、RisingOS、Havoc-OS，都是项目自己发布的）。App 直接从发布的地方下，大小和 SHA-256 写死在 `gsi-catalog.json`，对不上就删；能断点续传，下完自动导入。谷歌的要先同意许可条款。LineageOS 不发布官方 GSI，所以没有；iodéOS、/e/OS、LeafOS 的网站在开发机上打不开，没核实，没收。
- **每份都写明能不能开机**，依据见 CLAUDE.md。只有 14 的标「能开机」（云端开过），15、16、17 标「没试过」，10 到 13 标「还开不了机」。
- **Android 17**（内核补丁 0118）：它的 netbpfload 看到内核比 6.6.117 新，就改去加载带回调的 BPF 程序；没有 JIT 的内核一律拒绝回调，结果约半分钟重启一次。现在只对这一个进程说内核是 6.6.100，它就用旁边不带回调的那份。核对过 15（BP1A）、16（BP4A）、17（CP4A）的镜像：15、16 的程序没有一个因为这个换版本；17 不带 `@funcs` 的那几份没有回调，也不调用内核函数。`vm.bpf_skip=1` 现在也管得到 17。
- **联网检测**：主力机上几次挑中 `www.google.cn` 做 HTTPS 检测，虚拟机里却解析不了，网络停在「部分连接」；挑中的又会记住，重启也不换。现在 HTTP 和 HTTPS 尽量用同一个主机，虚拟机里没连成的下次排最后。

手机上要看的：「下载系统」下 Android 16 QPR2，用它新建一台开机，看过不过得了 27 秒，日志里有没有 `Service 'bpfloader' … exited with status 0`。16 能开再试 17。

### v136：直通时画面错位——默认改成直接画到内存；崩溃详情自己进日志

v135 在主力机上（2026-12-24）：

- GPU 直通测试两步全过（手机 10 项，虚拟机 64 项）。**带直通第一次开进了安卓**，13.1 秒到 `boot_completed`；同一天开了四次，没有 `cohost: fault`，也没有再丢任务。v134 的 fdsan 崩溃没再出现。
- **画面错位**：图标和底栏被切成 32 像素宽的竖条，左右错开，下半屏的内容跑到上面。
- 系统界面在第一次开机 22 秒时崩了一次，之后三次没有。

四次开机的对比（每种只开过一次）：

| 界面用什么画 | 驱动选项 | 画面 | 系统界面 | 被转发层拒绝的调用 |
| --- | --- | --- | --- | --- |
| Vulkan | 无 | 错位 | 崩 1 次（设备丢失） | 12 |
| OpenGL | 无 | 错位 | 没崩 | 1212 |
| OpenGL | `sysmem` | 正常 | 没崩 | 739 |
| Vulkan | `sysmem` | 正常 | 没崩 | 24 |

**原因**

- 错位：Turnip 在 A830 上的分块渲染（GMEM）有问题。从截图量出来：整屏窗口要分上下两块画，下面一块（从第 1216 行起）贴到了最上面；32 像素的竖条三条一组，次序转了一格。只有这条路错，具体是哪个寄存器没查到。以前的测试画得太简单，驱动自己就选了直接画到内存，所以测不出来。
- 系统界面崩溃：HWUI 发现 Vulkan 设备丢失后主动退出。设备为什么丢，那次的日志里没有，**没有查到底**；很可能和分块渲染有关。
- 被拒绝的调用：OpenGL 界面画抗锯齿图形时，驱动每次都要一种我们不提供的「按需显存」，失败了又不记住。设备不会因此丢失，但那一笔画不出来。

**改了什么**

- Turnip 补丁 0004：多片的 A8xx 默认直接画到内存，不用再手动填 `sysmem`；填 `gmem` 可以强制改回来。代价是内存带宽和耗电多一些，没量过。0005：上游给 A830 的两处修正。0006：没有按需显存时改用普通显存。0007：设备丢失时说明是哪个调用、错误码和复位状态，写进控制台（`kgslpt: note of pid …`）。
- GPU 直通测试多两步：`tiles` 逐个像素检查整屏画面，错了会写明条宽、周期和错开多少；`tiles.gmem` 用分块渲染再画一遍，只报告好坏，不算没过。
- 内核补丁 0113–0117：`/proc/kgslpt` 记下手机拒绝的每种调用、错误码和 GPU 出错地址（`hosterr`），每种命令被我们拒绝的次数（`refused=`），同时存在的栅栏最多多少（`live_max=`）。
- 原生进程崩溃时，App 自己取崩溃进程、线程、信号和前 20 层调用，放进自检和摘要的「原生崩溃」一节。不取内存内容、别的线程和命令行；这一节里的网址、邮箱、用户文件路径会遮掉，开机后的自动诊断也不再打印应用自己写的退出原因；完整日志的其他行不遮。
- 摘要里出错的行排在前面，不再被「还有 N 行略」吃掉；崩溃和直通两节很长时，「最后 120 行」和「出错行」也总在；多了漏帧按时间的记录和渲染器交换画面用的时间。

**请你这样测**

1. 装上 v136，先做一遍「GPU 直通测试」→「复制」。`tiles` 应该是 PASS；`tiles.gmem` 只报情况。（主力机 2026-12-24 的结果：手机 12 项、虚拟机 66 项全过，`tiles.gmem` 是 `info=clean`，和预料的不一样：这个测试没能重现界面上的错位，或者 0005 顺带修好了。后来界面填 `gmem` 开机看过：照样错位，没有崩溃。所以 0005 没修好它，默认画法不变，这个测试也重现不了那种错位。）
2. 把「GPU 直通驱动的调试选项」清空，保持「界面用 Vulkan 画」打开，开机照常用。画面应该和填 `sysmem` 时一样。
3. 再看到闪退、错位或卡住，点「复制摘要」发来就行，不用再敲命令。

### v135：GPU 直通开机时用 GPU 的进程一个个被杀——已修好，主力机上开了四次机（见 v136）

v134 在主力机上（2026-12-24）：

- 一键自检 13 项全过，含 120 ↔ 60 的刷新率切换；通知栏动画 141 帧，平均 10.7 毫秒。
- GPU 直通测试两步全过：手机上 10/10，虚拟机里 62/62，Turnip 认出 Adreno 830。
- 打开直通开机没开成：SurfaceFlinger 用直通合成了约 18 秒，系统界面一开始用 GPU 就被杀（`cohost: lost … err=-1011`），24 秒时 SurfaceFlinger 也被杀，30.5 秒整个内核以 139 退出，没有报错文字。

**原因**（机制在电脑上用同一份 NDK 的静态 bionic 重现了，发布的内核反汇编也对得上；v134 的日志没有 fd 号和出错地址，所以「手机上就是它」是推断）：

- 内核是静态链接 bionic 的程序。bionic 的 `close()` 先问 fdsan 这个 fd 归谁；fd ≥ 128 时要查一张表，表由第一个用到的进程用私有 `mmap` 建，指针却存在 libc 的数据段里。
- 内核镜像在所有宿主进程之间共享（`kimage=shared`），指针大家都看得到，表只有建它的进程有；fd 表也是共用的，编号一起涨。于是别的进程关 ≥ 128 的 fd 就是段错误。
- 直通时每块 dma-buf、每个栅栏都占一个宿主 fd，所以只有用 GPU 的进程中招；自检同时开的 fd 少，测不出来。
- 最后的 139 多半是内核看门狗线程在 30 秒那次采样里关文件时撞上同一处，它屏蔽了所有信号，所以死得没有声音。
- 还解释不了：SurfaceFlinger 为什么撑到 24 秒。

**改了什么**（内核补丁 0107–0112）：

- 0108：链接时把 `close()` 和 `fclose()`、`closedir()` 里的 fdsan 调用都换成直接的系统调用。不开直通时也生效。
- 0107、0112：内核代码出了没人接得住的错，先把现场（信号、地址、pc、调用链、寄存器）写进日志，每行开头是 `cohost: fault #编号`；看门狗、磁盘、SIGIO 这些屏蔽信号的线程也会报。摘要多了「内核错误现场」一节。
- 0109：任务丢了以后，退出时又出错，以前会跳回已经不存在的栈帧。现在只退出一次；在中断里出错就直接 panic，并写明是谁。
- 0110：设备映射没落在要求的地址时报错。0111、0112：`host_fd_max=` 记最高的宿主 fd。
- GPU 直通测试多两步（虚拟机里从 62 项变 64 项）：`multi.share`（多线程、多进程传递并关闭 160 块缓冲和栅栏，一定会越过 128）和 `multi.kill`（带着没完成的栅栏被杀）。按机制，`multi.share` 在 v134 的内核上应该不过。

**请你这样测**

1. 装上 v135，先做「开发者选项 → GPU 直通测试」→「复制」。
2. 两步都过，再打开这台的 GPU 直通（v134 那次失败后要点「再试一次」）开机，到桌面后看滑动、网页、视频，做一次「一键自检」。
3. 不管成没成，都把整份日志发来；没成的话，日志里的 `cohost: fault #` 会写明错在哪。

### v134：GPU 直通（实验）和屏幕刷新率切换——刷新率真机通过；GPU 直通测试通过，带直通开机崩溃（见 v135）

**GPU 直通**：虚拟机里的应用用自己的 Adreno 驱动（Mesa 的 Turnip 26.2.8，从上游源码编）直接驱动手机的 GPU，不再把 OpenGL 命令一条条转给渲染器。官方的 gralloc 和 hwcomposer 不换，画面缓冲两边共用同一块内存，上屏不拷贝。做法、接口和限制见 `docs/gpu-turnip.md`。

- 默认关，每台虚拟机单独开（「引擎与性能」），只能在同址模式用，只支持高通 Adreno。打开后虚拟机里的应用都能直接访问手机的 GPU。
- 没开成会自动改回兼容图形：vinit 先探测，当场认出的错误马上用兼容图形重开一次；别的失败记下来，下次开机改回。
- 开发者选项多了「GPU 直通测试」：先在手机上画几个小图，再开一次很短的虚拟机画同样的图。不进安卓，也不会替你打开直通。
- App 单元测试 818 项通过。内核补丁 0092–0106：kgsl 转发补齐 Turnip 要的命令、宿主 dma-buf 和同步栅栏做成客户机的文件、只给设备映射的地址窗口、`/dev/vmbuf`、`/dev/dma_heap/system`。0104 改了公用的中断处理，不开直通也有影响。
- 官方 hwc3 有一处不等画完就上屏，直通时由 vinit 在内存里的副本上补（`docs/gpu-turnip.md` §4.1）。

**屏幕刷新率**：每台虚拟机多了「屏幕刷新率」，自动（跟随手机，默认）或者固定某一档，开着也能改，马上生效。见 `docs/refresh-rate.md`。

- 以前虚拟机开机时定死 60，App 也告诉手机这是 60 帧的画面，所以 120 Hz 的手机也按 60 走。
- 自动：一直向手机要最高的，手机实际给多少，虚拟机稳定 1.5 秒后跟到多少。开机总是 60，到桌面、看着画面时才换。
- 刷新率是上限，不是帧率。画一帧要二十多毫秒时，120 Hz 不会就有 120 帧。

**请你这样测**

1. 装上 v134，先**不开**直通，照常开机。等桌面出来一分钟 →「一键自检」（多了「屏幕刷新率」一项）→「复制结果」。看设置里「屏幕刷新率」下面写的手机给多少、虚拟机多少。
2. 关机。存好别的 App 里的东西 →「开发者选项 → GPU 直通测试」→「复制」。
3. **测试全过再做**：这台的「引擎与性能」里打开 GPU 直通，开机，看桌面、滑动、网页、视频的颜色和有没有闪、缺块。然后发诊断摘要（有「==GPU 直通==」一段）。
4. 画面花、卡住时：先改回兼容图形，把摘要发回来。

### v133：自检把好的网络报成「连不上外网」——测试和编译通过，没开过机

v132 在主力机上：域名能解析了，虚拟机里的浏览器能正常打开网页，自检却报「域名能解析，但连不上外网」。是自检的问题：

- toybox 的 `nc` 一读完标准输入就关掉发送方向，有的服务器见了直接断开、不答。用同款 toybox 在电脑上对着这样的服务器复现了：旧写法收不到答复，请求发完让标准输入多开 3 秒就能收到。主力机上是不是这个原因，没有直接证据。
- 安卓自己已经确认能上网时，自检以前仍可能报失败。现在以安卓的结论为准。
- 80 端口不通时再试 443。还是不通的话，写明是没有答复还是被拒绝，并带上安卓最近一次检测的结果。

另外修了一个老问题：新建虚拟机时，系统镜像刚好在页面刷新的一瞬间下完，会整个再下一遍（`CreatingScreen` 用了旧状态；单元测试 `oldErrorDoesNotBlockANewCreate` 偶尔失败就是它）。

网络程序、内核、vinit 都没有变。

### v132：联网检测的地址由手机现试现挑，不再写死——测试和编译通过，没开过机

v131 在主力机上（2026-12-24，同址模式，加速全关）：自检 12 项过了 11 项，media.extractor 没有再崩。没过的还是「网络」，但日志说清了原因：

- 别的域名手机系统 4–10 毫秒就解析好；只有 `connectivitycheck.gstatic.cn` 和 `www.google.cn` 不行，手机系统没答，直接问手机网络的 DNS 服务器也是 3 秒超时。手机上的 App 自己同样解析不了。
- 这两个正好是我们写死的联网检测地址。所以自检误报「域名解析不了」，安卓也一直认为这个网络没有互联网。

**修正**（`NetProbe.java`）：每次开机时手机把谷歌和几家手机厂商的检测地址一起试，挑真的答 204 的，HTTP 和 HTTPS 各一个，写进虚拟机的 `captive_portal_*`，也存着下次先用；自检先连它，不行再换别的，并说明哪几个域名解析不了。

- 虚拟机只在网络连上时读一次这些地址（反编译官方 A14 的 NetworkStack 确认；那次开机是第 23 秒），所以一有通的就写，最多等 6 秒。
- 安卓只认 HTTPS 那个：HTTPS 不通、HTTP 通，算「部分连接」。HTTPS 一个都不通时，用 `device_config` 让虚拟机只看 HTTP，这条还没在虚拟机里试过。
- 开着机时手机换网络，虚拟机不会重新挑，要重启虚拟机。

**这次开机 25.0 秒**，比 v129、v130 慢：日志里看得到这是 vm3 第一次开机（格式化 /data、解包 APEX、首次编译应用），同一台再开一次才能比。

**请你这样测**：装上 v132 → 开机 → 等一分钟 →「一键自检」，看「网络」是不是通过。

### v131：域名多一条路、媒体解析服务不再被沙箱杀掉——测试和编译通过，没开过机

起因是 v130 在主力机上的「一键自检」（2026-12-24，同址模式，加速全关）：12 项里 10 项通过，说明 v130 修的脚本通道通了；`sys.boot_completed` 16.6 秒。剩下两项：

1. **media.extractor 一次开机崩 4 次：原因已查实。** 主线内核没有 `/dev/ashmem`，vinit 让系统改用 memfd 做共享内存；这个服务自带的 seccomp 名单里没有 `memfd_create` 和 `ftruncate`，一用就被 SIGSYS 杀掉。
   - 修正：vinit 给它加一份 `/vendor/etc/seccomp_policy/mediaextractor.policy`（它本来就会读的厂商追加名单），放行 `memfd_create`、`ftruncate`、`fcntl`。补不上只记日志，不停机。
   - 用真实的 A14 vendor 镜像跑过文件和挂载那部分（`vinit/vintf-test.sh`），服务本身没跑过。
2. **虚拟机里域名解析不了：手机那边为什么失败，还没查实。** 能看到的是查询到了 App 的网络程序，答复里没有地址；网络程序当时不记原因。
   - 以前只问手机系统的解析器。现在它失败、或者 1.2 秒没答，就再直接问手机当前网络的 DNS 服务器（`net/dns_patch.go`，服务器由 App 的 `NetDns` 送过去，换网络会更新）。整次最多 4.5 秒，因为安卓等 5 秒就不要了。
   - 手机指定了私人 DNS 时不走第二条路，免得绕开用户的设置。不用任何公共 DNS。
   - 虚拟机只有 IPv4：第二条路 IPv4 没查成就算失败，不会因为有 IPv6 地址就答空的。手机断网时不再告诉虚拟机「没有这个域名」。
   - 走哪条路、为什么失败、用了多久，变了才写一行 `DNS：…`，不写域名。自检的「网络」一项会带上这句，还会说手机上的 App 自己能不能解析。

另外：自检「很多 种颜色」多了个空格；诊断摘要的 VINTF 一节不再混进 KernelSU 的内核日志。内核没有变，还是 0001–0091。

**请你这样测**：装上 v131 → 同址模式开机 → 等桌面出来一分钟 →「一键自检」→「复制结果」，和诊断摘要一起发回来；再在虚拟机里开一个网页看看。

### v130：在虚拟机里跑脚本的通道一直没通——电脑上复现并修好，没开过机

v128、v129 的手机日志里都有「时区没能跟随手机：控制台没有响应」。原因不是控制台忙：`GuestShell` 用 `nsenter -t 1 -m` 进 pid 1 的挂载空间，官方 A14 的 toybox 0.8.9 有个错（7 个命名空间选项，存参数的数组只有 6 格），`-t` 的数取不到，它去开 `/proc/0/ns/mnt`，马上退出 1，脚本一次也没跑起来。

- **受影响的是走 `GuestShell` 的全部功能**：传文件、装包、剪贴板、输入文字、一键自检、时区和电量、横屏。在官方 A14 上从 v126 起就不能用。
- **修正**：改成 `nsenter --mount=/proc/1/ns/mnt`；进不去就留在原来的挂载空间照样跑；`nsenter`、`mount` 的报错留在控制台，日志里看得到。
- 用真的 mksh 和 toybox 0.8.9 在电脑上对比过：旧写法脚本不跑，新写法能跑。单元测试里的假 `nsenter` 以前照着错的写法放行，也改了。
- 内核没有变，还是 0001–0091。

**v129 的手机结果**（主力机，同址模式，加速全关，2026-12-24）：`sys.boot_completed` 15.5 秒，崩溃 0 次，没有超过 8 秒的空档；第 20–30 秒那一段等页表锁 63 毫秒（计数是每段清零的，那时已经开完机，不能当成整个开机的数）。只有一次，也还没有在同一版上关掉 `cohost_sync` 对比过，所以不能说慢开机已经修好。

**请你这样测**：装上 v130 → 同址模式开机 → 等桌面出来一分钟 → 详情页「一键自检」→「复制结果」，和诊断摘要一起发回来。

### v129：同址模式开机慢——两处修正，加上「开机慢在哪」——单元测试和编译通过，没开过机

主力机上的 v128（同址模式，加速全关）能开到桌面，崩溃 0 次，但 `sys.boot_completed` 用了 171.7 秒，以前记录过的是 35–50 秒。前 17 秒正常，之后凡是经过 system_server 的事都慢，新起的小程序一直很快；开完机仍然慢。CPU 看起来多半借给了 system_server，系统调用和切换却不多。
**原因没有定下来**：那份日志里没有借用进程的 CPU 时间，也没有等锁的时间。读代码找到两处只会拖累「线程多、内存大」的进程的地方，先改了，再加上能看出时间花在哪的记录。

1. **修正（补丁 0091，内核参数 `cohost_sync`，默认 1）**
   - 要同步的范围以前一个进程只记一段（最低到最高）。两个线程在相距很远的地方各缺一页，下一次同步就把中间的页表全走一遍，一直拿着这个进程唯一的页表锁。现在记最多 32 段。
   - 每次从内核回到程序都要先拿这把锁，哪怕没有东西要同步。现在先看一眼，没有就直接走。
   - 等锁时每试一次要两次宿主系统调用。现在锁空出来才试。
   - 两个线程同时释放内存时，以前把整个进程的映射全部卸掉，用到哪页再缺哪页。现在只同步改过的。
   - 顺带修了两个老问题：进程最前或最后一段映射在上面那种时候会漏卸；munmap 正在释放页表时，同步可能两头都没看到。前一个在 `cohost_sync=0` 时仍然存在。
   - 开发者选项里有开关「同址：只同步改过的页（v129）」，默认开；关掉等于加 `cohost_sync=0`，和 v128 一样，用来对比。
2. **「开机慢在哪」**（诊断摘要里的新一节，开机超过 90 秒才出现）
   - 内核采样（补丁 0090）：第 20、30、45、60 秒和之后每分钟，打几行 `cohost: profile`：时间花在哪个进程、内核的哪个函数、客户机的哪个库，等页表锁等了多久，同步走了多少页表项、真正要改的有多少。
   - 宿主进程扫描（`HostProcs`）：虚拟机**全部**宿主进程的 CPU、等核时间、缺页、换出，和最忙的线程。以前只算内核主进程，看不到借用进程。「用户」包含客户机程序和客户机内核，「系统」是手机内核。
   - `cohost_profile=0` 关掉采样，计数还在。

补丁：0090、0091。App 单元测试 731 项通过。0091 的代码在电脑上放进一个多线程模型里跑过（故意改坏的 17 种写法都能抓到），**没有在 arm64 上跑过，没有任何速度数字**。

**请你这样测（手机）**：
1. 装上 v129，运行模式选同址模式，「同址加速」四个开关都关着，「只同步改过的页」开着。
2. 开机，进全屏画面，等到桌面，中途不切出 App、不熄屏。记下大概多久，发诊断摘要。
3. 如果很快：再开一次，这次开机 15 秒左右切出 App 一分钟再回来，发摘要。用来分清是不是切后台引起的。
4. 如果还是慢：发摘要就行，「开机慢在哪」一节会说时间花在哪。
5. 快的话，再关掉「只同步改过的页」开一次作对比。

### v128：同址加速（四个开关）、同址逐项测试、一批老问题——单元测试和编译通过，没开过机

同址模式以前先求能跑，慢的地方只记了下来。这一版把其中四件写成开关，再加一个「同址逐项测试」，让手机自己一项一项试。
**没有在任何设备或模拟器上开过机，有没有更快、快多少都不知道。** 做法、代价、限制和计数见 [docs/cohost.md](docs/cohost.md) 第 15 节。

1. **四项加速**（开发者选项 →「同址加速」，每项一个开关，**默认全关**，只在同址模式下起作用，下次开机生效）
   - 系统调用直达（补丁 0081，`cohost_svc=1`）：libc 里的系统调用指令改成直接跳进内核，不再绕宿主信号。认不出的照旧。拿内存里的代码段做完整性检查的 App 会发现被改过。
   - 新进程按需映射（0082，`cohost_lazy=1 cohost_around=16 um_tlb_batch=1`）：fork 出的进程先不搬整张内存表，用到哪页补哪页，顺带补旁边几页。
   - 模板进程（0083，`cohost_tmpl=1`）：新进程从一个很小的宿主进程复制，不从装满映射的内核进程复制。
   - 少睡多等（0084，`cohost_park_us=150 um_idle_poll_us=150 cohost_prewake=1`）：交接前先原地等一小会儿再睡，**会多费电**。
2. **出问题自动退回**（`CohostGuard`）
   - 带着加速开机时内核停了、丢了同址进程、没开完机，或者超过 10 分钟还没开完：四项和旧的「宿主 mmap 批量」全部自动关掉，下次开机不带，并写明原因。开机中途 App 整个没了也一样。
   - 没开到桌面的从 v141 起归「自动恢复」管：只改那一次怎么开，不动开关。到了桌面以后才出问题的，还是上面这样。
   - 只是卡顿（soft lockup、RCU stall）而开机还是完成了的，不会自动关。
3. **同址逐项测试**（`CohostCheck`，开发者选项 →「同址加速」→「同址逐项测试」）：点一次，自动做 12 步（v146 起；v128 时是 9 步），每步单独开一次很短的虚拟机，只跑一个测试程序就关。不进安卓，不碰这台的磁盘，不改你的设置。
   - 12 步是：安全模式对照；同址基础（功能）；同址基础（速度）；七项加速各一步；全部一起（速度）；全部一起（功能）。
   - 每步最多等 4 分钟，没过也接着测下一步。结果有每步通过 / 没过 / 超时和原因、耗时表（× 是和「基础」比，小于 1 是更快）、各开关的计数；每步的完整日志可以点开。诊断摘要里有「==同址逐项测试==」一节。
   - 全过了才出现「用这些加速正常开机」。换了 App 版本或重装过，旧结果会标成「请重测」，这个按钮也不出现。
   - 测试程序是新的 `android/cohost/cohost-speed.c`（速度和对错）和原来的 `cohost-hello`（功能）。电脑上检查：`bash android/cohost/check-cohost-speed.sh`。
4. **修了一批老问题**（和开关无关，前面的版本就有）。细节见 [docs/cohost.md](docs/cohost.md) 第 15.5 节
   - 页表释放后马上换新的，旧映射没卸掉，程序会读写到已经给了别人的内存（安全模式也有）；
   - 内核写进客户机「干净」页的数据没有置脏位，内存紧张时可能被丢掉（安全模式也有）；
   - 宿主映射数到上限时同步做了一半就忘了，可能卡死或留下旧映射；
   - 新的同址进程太早接收中断，碰巧时被宿主用信号 11 杀掉，整机跟着停；
   - 空闲的 CPU 可能睡过一次磁盘或控制台的信号，要等下一次时钟才处理（安全模式也有）；
   - 内核访问客户机内存时没拿着那一页的引用，那一页可能同时被释放（安全模式也有）。改成先占住那一页再拷贝，拷贝完再核对一次页表（0089）。
5. **日志判定**：`tools/c3-patterns.txt` 里「WARNING: CPU」在这个内核上从来匹配不到（7.x 打的是「WARNING: 文件:行 at …, CPU#n」），改成「WARNING: 」；RCU stall 补上「detected expedited stalls」这种写法。所以以前脚本说的「没有内核警告」不能作数。

补丁：0081–0084 是四项加速；0085、0088 是加速自己的修正；0086（页表标记、脏位、同步失败、启动空档）、0087（空闲时的 SIGIO）、0089（内核访问客户机内存）是老问题的修正。App 单元测试 702 项通过。

**请你这样测（手机）**：
1. 先把虚拟手机关掉，在系统的开发者选项里停用子进程限制，插上电，App 留在前台。
2. 开发者选项 →「同址加速」→「同址逐项测试」→「开始测试」。最多 36 分钟，正常应该短得多。
3. 点「复制」，把结果整段发回来，过没过都要。App 中途没了也没关系，重开后结果还在，点开停住的那一步看日志。
4. 第 2、3 步（同址基础）没过，说明不开加速也有问题，后面几步先不用看。只有某一项加速没过，就别开那一项。
5. 全过了，再点「用这些加速正常开机」。到桌面后用几分钟，发诊断摘要；手动看计数：`su 0 grep -E 'svc|lazy|tmpl|park|tlb_mmaps' /proc/cohost`。其中 `svc … fast` 是 0，说明系统调用直达在安卓里没起作用（逐项测试用的是 `cohost_svc=2`，正式开机是 1，条件更严）。
6. 比快慢：不带加速和带加速各开一次机，都跑「M0 基准」。每次开机本来就差 15–25%，差得少的不算数。
7. 四个开关都关着，安全模式和同址模式也各正常开一次：第 4 条的修正不受开关控制，要确认没有改坏。

### v127：一键自检——单元测试和编译通过，没开过机

v126 的功能一样都没在手机上试过，照着清单一条条手点太累。这一版让 App 自己试：开着机，详情页（或画面里的「工具」）点「一键自检」，1 到 2 分钟把下面 12 项真做一遍，列出通过 / 留意 / 没过 / 没测和原因。结果存在这台的 `logs/selfcheck.txt`，诊断摘要里有「==一键自检==」一节。

- 命令通道、系统服务和时间（反复重启的服务、这次开机的原生崩溃）、内存和空间；
- 按键和画面刷新（拉下通知栏，用触摸屏设备的返回键收起，数渲染器收到几帧）、画面内容（虚拟机里截一张，看是不是全黑）；
- 剪贴板和输入、传文件（1 MB 随机内容发过去再取回来逐字节比）、安装服务（只开始再撤销，不真装）；
- 声音（`vmclip.jar` 里的 `Tone` 放一声「滴」，看 `VmSound` 收到多少）、网络、横屏（转过去再转回来）、快照用的磁盘拷贝。

代码：`SelfCheck.java`（只碰 `Host` 接口，单测里脚本在本机 sh 真跑；`VMBENCH_GUEST_TOOLS` 指到 mksh + toybox 可以更像客户机）、`ui/SelfCheckScreen.kt`、`VmEngine.selfCheckRun`。远程实验室多了一个 T1 动作 `vm.check`：各项计数和没过的短名字总是回，原因的文字受开关管。

**没法自动测、还要手点的**：截图和录屏存进相册、装真的 APK、拍快照和恢复、adb、KernelSU 安全模式、换一台开。横屏的方向对不对、声音好不好听也要人看人听。

**请你这样测**：备用机装上 v127 → 开机 → 等桌面出来一两分钟 → 详情页「一键自检」→「复制结果」发回来。开不了机就直接发诊断摘要。

### v126：补全基本功能（传文件、剪贴板、快照备份、声音、录屏、横屏、流程修复）——单元测试和编译通过，没开过机

界面上原来标「以后」的入口，要么做成真的，要么拿掉。代码在 `bench/android/app/src/main/java/com/xycs/vmbench/`。

1. **底座**
   - `GuestShell`：在虚拟机里跑脚本，拿得到退出码和输出。脚本和文件走 hostfs `vmshare/.run/<id>/`，控制台里只有一行固定的 ASCII，文件名和输入的文字不进控制台、不进日志。所有「往虚拟机里做事」的功能都用它，不要再直接拼控制台命令。
   - `VmEngine.runJob / jobStep / cancelJob`：复制、快照、备份、传文件共用一个位子，同时只做一件，有进度、能取消。
   - 开完机后被杀或崩溃写「意外停止」，不再写「已关机」。
2. **文件**：`Transfers`、`GuestFiles`、`ApkBundle`、`TransferLog`。发多个文件（同名加 (1)）、从 /sdcard 取回、装 .apks / .xapk / .apkm 和散选的拆分包（带 OBB）。没有两边共用的文件夹（要改内核）。
3. **剪贴板和输入**：`GuestClip` + 客户机助手 `bench/android/vmclip/`（编成 assets 里的 `vmclip.jar`，用 app_process 起）。只传文字，每台单独开，默认关。助手每次调用前把线程 euid 换成 systemui / shell，因为系统按 binder 记的 euid 核对包名；**换内核版本时要重看 `binder.c` 里的 sender_euid**。「输入文字」里的中文借剪贴板加粘贴键。
4. **快照和备份**：`SnapshotStore`（关机才能拍，完整拷贝；恢复先写 `restore.json` 再只做改名，被杀了能接着做完）、`VmBackup`（`.vmbak.zip`，/data 是安卓稀疏镜像，没有加密）。复制一台改成拷完才出现在列表里。删掉的 GSI 只留 INFO，重新导入同一个会自动接回来。
5. **声音（只放音）**：内核补丁 0080 `vmsnd`（ALSA 声卡，从 unix socket 送出 PCM）+ `VmSound` / `PcmPacer`。设置里能关，附加内核参数写 `vmsnd=` 也能关。离线检查：`android/tools/check-vmsnd.sh`。录音没做。
6. **画面**：截图修好；`GuestRotation` 让虚拟机跟着横屏；`VmRecorder` 录屏（没有声音）；画中画小窗（只能看）。**要带这一版重编的 `libvmgfx.so`**。
7. **开机选项**：一次性的 KernelSU 安全模式（`KsuSafeBoot`，pref `ksuSafeOnce`）、详细日志（`verboseBoot`）、语言时区和电量跟随手机（`GuestDefaults`、`PhoneSync`）、本机 adb（每台 `adbForward`，手机 127.0.0.1:15555 → 虚拟机 5555，`libvmnet.so -L`，不要授权，所以默认关）、vinit 把相机声明成没有。
8. **流程**：重新下载不丢旧镜像（`android14.new` 下好再换）、断线自动重试、没做完的创建能接着做、「关掉 A 并开这台」、重开 App 走跳板 `RelaunchActivity`、通知带「进入画面」「关机」、安卓 6–10 上一打开就闪退的老问题。

合并后做过一轮交叉审查：19 条里 18 条成立（其中一条报了两次），都改了。单元测试 648 项通过。

**请你这样测（先备用机，再主力机）**。先做前三步，不对就停下，把诊断摘要发回来：

1. 开机。v125 的 zygote 段错误修正也在这一版里：能到桌面、不反复重启就对了。如果开不了机，先把 设置 → 声音 关掉再开一次对比（这版新加了声卡）。
2. 声音：手机媒体音量调到一半以上，虚拟机里放一段视频。没声音就复制摘要，看「==声音==」一节。
3. 传文件：详情页 → 传文件 → 发到虚拟机，选两个（一个中文名）。应提示都放进了 Download，虚拟机的「文件」里能打开。这一步通了，说明新的命令通道能用；不通的话，下面第 4、5、7、8、9 步多半也不行。
4. 取回一个文件和一个文件夹；装一个普通 APK、一个 .xapk 或 .apks。
5. 剪贴板：打开同步，等到「已连通」，两边各复制一次试粘贴；再用「输入文字」发一句中文。变红就把那句话原样发回来。
6. 快照：关机拍一份，开机装个 App，关机恢复，再开机看 App 没了；再导出备份、导入成新的一台。
7. 横屏：工具 → 横屏。字是正的、点哪儿是哪儿；上下颠倒就告诉我（`vmgfx.cpp` 的 270 和 `GuestGeometry.panelTouch` 要一起改）。
8. 录屏 10 秒、截图一张，到相册里看方向和清晰度；点小窗，看画面还在动。
9. 语言、时间、电量是否和手机一致；adb：打开开关，关机再开，Termux 里 `adb connect 127.0.0.1:15555`。
10. KernelSU：装一个模块，用安全模式开一次，模块应停用、root 还在；如果提示「这次没进成」，把日志发回来。
11. 两台不同分辨率的，开着 A 点「关掉 A 并开这台」：App 会自己重开一次。国产系统上要留意它会不会回不来。
12. 传大文件、拍快照时切到后台几分钟再回来，应还在做；通知里的百分比会动。
