# 远程实验室（vmlab）：离线可验证的那一半

## 这是什么

目标：云端助手经**用户自己的私有 GitHub 仓库**，在用户手动打开开关的 ≤60 分钟内，对备用机（8 Gen 2 / Android 17 / 已 root）下发**白名单**命令，并收回摘要，不需要 PC。

通道很简单：仓库里两个分支，`cmd` 只有云端写（`v1/queue/<id>.json`，命令带 HMAC 签名），`res` 只有手机写
（`v1/status.json`、`v1/claims/`、`v1/results/<id>.json` + `<id>.digest.txt`，结果同样签名）。令牌无法限定到分支，
所以**安全靠 HMAC + 白名单 + 会话开关**，不靠分支。完整设计见 `android/docs/remote-lab-spec.md`（设计阶段的最终规格，部分细节已被实现取代），用户使用说明见 `android/docs/remote-lab.md`。

本目录是 SPEC §4 **第 1–7 步**（第 8–16 步在 App 模块里，见下面「已完成与未完成」）：全部是纯 JDK（不引用任何 Android 类、不依赖第三方库）+ 纯标准库 Python，
用普通 `javac` / `java` / `python3` / `git` 就能编译和跑；**不碰** `bench/android/app`、`bench/native`，不跑 gradle、不开机、不需要手机和网络。

## 目录

```
bench/android/lab/
  check-lab.sh                 一键：编译 + 跑全部检查（见下）
  README.md                    本文件
  src/com/xycs/vmbench/lab/    手机一侧的核心（纯 Java）
      Json / Canon / Hmac            严格 JSON、规范化、HMAC（Python 端同一套规则）
      ActionRegistry / Params        动作白名单（由 tools/lab-actions.json 对应）、类型化参数
      CommandVerifier / ReplayLedger 校验链、重放账本（文件 / 内存）
      LabSession / LabClock          会话（开关、时长、档位、到期）与可注入时钟
      Redactor / ResultEnvelope      脱敏、结果签名、digest 旁文件
      GithubApi / GithubChannel      唯一碰 HTTP 的类；轮询（ETag/304）与写结果
      Executor / EngineLink          单线程执行器、看门狗、取消、互斥；引擎接口（真实现在第 8 步之后）
      LabRunner                      把上面串起来的一个轮询周期
  test/com/xycs/vmbench/lab/   测试（文件名 Lab*Test / Lab*Fuzz 会被 check-lab.sh 自动运行）
      FakeGithubServer               JDK HttpServer 实现的假 GitHub（内存后端，或真 git 裸仓库后端）
      GitRepoStore                   假 GitHub 的真 git 后端（裸仓库 + git 底层命令造提交）
      FakeEngineLink / AssistantSim  假引擎、Java 版助手
      LabGitXlangTest                第 7 步：真 vmlab.py <-> 真裸 git 仓库 <-> Java 手机模拟器
  tools/
      vmlab.py                       助手 CLI（init / status / enqueue / wait / result / ls / gc / selftest / actions）
      lab-actions.json               动作表（Java / Python 同源）
      lab-vectors.json               命令与结果的签名向量（含反例），lab_gen_vectors.py 生成
      lab_gen_vectors.py / lab_difffuzz.py / lab_check_xlang.py   向量生成、Python 端差分模糊、Java 产物核对
      lab_check_gitrepo.py           第 7 步事后核对：直接读裸仓库，独立验每个结果
      check-lab-surface.sh           攻击面静态检查（src 里不许出现引擎类、su、第二处 HTTP、DELETE、动态加载等）
      check-labapp-surface.sh        Android 侧（app 模块 labapp 包 + 清单 + 界面 lab 文件）的攻击面检查 L1..L16：进程边界、su/网络/日志/前台服务的落点、组件不导出等；check-lab.sh 的 2d/2e 步调用它并在副本里植入违规自检
```

## 怎么跑

```bash
bash bench/android/lab/check-lab.sh        # 全部通过返回 0，任何一项失败返回非 0；约 1 分钟
```

需要 `javac`、`java`、`python3`、`git`。临时文件都在 `mktemp -d` 里，退出时清掉；不联网。可选环境变量：

```bash
LAB_FUZZ_N=50000 LAB_FUZZ_SEEDS=1,2,3 bash bench/android/lab/check-lab.sh   # 加大 Python<->Java 差分模糊测试
LAB_REDACT_N=600 LAB_REDACT_SEED=7 bash bench/android/lab/check-lab.sh      # 加大脱敏金丝雀属性测试
```

新增测试不用改脚本：`test/` 下文件名为 `Lab*Test.java` 或 `Lab*Fuzz.java`、带 `main`、失败时 `System.exit(非 0)` 即可
（要强制「不能被悄悄删掉」的，加进脚本第 5 步的必跑清单）。

### 跨语言端到端（LabGitXlangTest）在测什么

```
真 vmlab.py (python3 -I, git push/fetch) <==> 真裸 git 仓库(mktemp) <==> FakeGithubServer(git 后端) <==> Java 手机模拟器
                                                                         (真 GithubApi / GithubChannel / LabRunner / Executor，引擎是假的)
```

手机一侧通过 HTTP 访问假 GitHub，假 GitHub 把 PUT 落成裸仓库里的真提交、GET 变成真 git 读取；助手一侧只用真 vmlab.py。
两边只经同一个仓库对话。覆盖：`init`、`status`、`lab.ping`、`device.facts`、一个慢动作（引擎跑 2.5 秒，带中文 digest）、
三种坏命令（错密钥签名 / 签名后被篡改 / 非 JSON）不留任何痕迹（res 里无文件、无 PUT、新增提交只动 `status.json`）、`lab.selftest`（13/13 被拒）、
事后独立核对（`lab_check_gitrepo.py`：签名、nonce 与命令一致、digest sha256、域分离、单写者）、`gc` 之后通道照常、会话关闭后 `status=off` 且拒绝入队。
另断言：只有 GET/PUT、ETag 304 在 git 后端下生效、令牌与密钥金丝雀不出现在任何文件/日志/输出里、线程与 WakeLock 全部释放。

## 已完成与未完成

SPEC §4 第 1–7 步（本目录，纯 JDK + 标准库 Python）：共享规格与向量、严格 JSON/规范化/HMAC 与差分模糊测试、动作白名单与校验链、重放账本与会话、
脱敏与结果信封、GitHub 通道与假 GitHub、执行器与端到端、跨语言端到端。

**第 8–16 步现在也有了（都在 App 模块，不在本目录；核心仍然是纯 JDK，被 `app/build.gradle.kts` 里的 `sourceSets.main { java.srcDir("../lab/src") }` 编进 App）**：

| 步 | 在哪里 |
|---|---|
| 8 引擎侧入口与桥 | `app/src/main/java/com/xycs/vmbench/labapp/engine/`：`LabBridge`、`EngineCommandService`（主进程）、`InProcessEngineLink`、`LocalRun`（本机试跑）、`PrefGuard`；`HostFacts.java`（`phantomLimitOff()` 的公开外观）；`VmEngine` 里的 `bootTag()` / `perfPlanActive()` / `exists()`；清单 `allowBackup=false` + `dataExtractionRules` + `networkSecurityConfig`（`res/xml/`） |
| 9 `:lab` 进程与前台服务 | `labapp/proc/`：`LabService`、`SessionController`、`MessengerEngineLink`、`LabNotifier`（常驻通知与「立即关闭」）、`SafetyMonitor`（电量 / 热状态 / 通知被关）、`ActiveMarker` |
| 10 令牌 / K 与输入页 | `labapp/proc/`：`KeystoreSecretStore`、`AndroidKeyProvider`、`LabAdmin`；界面 `ui/RemoteLabSecretsScreen.kt`、`SecretField.kt`、`SecureWindow.kt`（`FLAG_SECURE`） |
| 11 通道接入 | `LabService` 经 `RunnerLoop` 驱动本目录的 `GithubChannel` / `LabRunner`；`labapp/client/LabClient`（界面侧）、`LabControl`、`LabWire`、`UiWire`（进程间编解码） |
| 12–14 T0 / T1 / T2 动作 | `labapp/engine/handlers/`：`ReadHandlers`、`RunHandlers`、`HeavyHandlers`、`GpuCommon`；`HandlerCatalog`、`RealEngineFacade`、`ReasonCodes`、`ResultParsers`；文字回传开关与预览在 `ui/RemoteLabScreen.kt` |
| 15 TR root 只读 | `labapp/proc/RootProbe.java`（编译期常量命令表，`su` 只在这个文件里） |
| 16 文档 | 用户文档 `android/docs/remote-lab.md`；最终规格副本 `android/docs/remote-lab-spec.md` |

界面入口：设置 → 更多 → 开发者选项 → 远程测试（`ui/RemoteLabScreen.kt`、`RemoteLabParts.kt`、`LabUi.kt`）。
Android 侧攻击面检查：`tools/check-labapp-surface.sh`（L1–L16，`check-lab.sh` 的 2d / 2e 步调用并在副本里植入违规自检）。

**这些 App 侧代码在云端只做过编译 + JVM / Robolectric 单测，从来没有在真机和真 GitHub 上跑过。仍然只能在真机 / 真 GitHub 上确认的：**

- Android 17 的 specialUse 前台服务能否按时起、`onTimeout` 是否真会被调、通知被划掉后的行为、Doze 下前台服务的网络；
- Keystore（AES-GCM 包装密钥、StrongBox 回退、不得由调用方给 IV 的限制）、`FLAG_SECURE`、剪贴板清除；
- root 管理器的授权弹窗与 `su` 行为（`RootProbe` 全用假进程测的）；
- 真 GitHub：`git/ref` 与目录是否带 ETag、304 是否不扣限额、创建已存在文件返回 422 还是 409、按提交 sha 读 contents 刚提交时是否 404、细粒度令牌调 `GET /user/repos` 的行为；
- 无头开机（`vm.boot` 在息屏下能否到 `boot_completed`）、`gpu.*` 后台起 Activity、各处理器对真 `VmEngine` 时序的假设（只对假引擎测过）、空闲耗电。

**已知不一致（需要二选一修一边）**：App 的 `LabSettings.defaults()` 分支名是 `lab-cmd` / `lab-res`，而 `tools/vmlab.py`（`init` 与所有读写）写死 `cmd` / `res`。
现在靠用户在页面「分支 → 高级」里改成 `cmd` / `res` 对齐（见 `android/docs/remote-lab.md` 4.4）。

真机首测清单见 `android/docs/remote-lab.md` 第 10 节。

另外，早先列的「`java.util.Base64` 在 minSdk 23 上不可用」已按另一种方式处理：`SessionController.MIN_SDK = 26`，低于 26 的设备开启时返回 `sdk_too_old`。

## 审查之后的行为约定（安全 / 质量两轮审查的修复，摘要）

- **来自手机的数据一律不可信**：`vmlab.py` 验签 / digest 哈希 / 大小任何一项不过，只打印一行原因（后缀、字节数、sha256 前 12 位），**不显示任何正文**；
  通过的结果与 digest 也关在随机围栏里（`<<<DEVICE-DATA …>>>`，每行加 `| ` 前缀），隐形 / 双向 / Tag 字符照 `Redactor` 同一份码位表清掉；`status` 只显示白名单字段、截断、不是指令。
  `wait` 看到验不过的结果不会就此停下（真结果可能已改写到 `.r1`），只在超时时用退出码 5 告知。
- **结果文件被抢先创建**：手机改写到 `v1/results/<id>.r1.json`（再被占用 `.r2`；digest 同后缀），三个都被占 -> 会话以 `write_blocked` 结束；`vmlab.py` 按 `"" / .r1 / .r2` 找并优先取验签通过的。
- **时钟偏差**：status 里的 `phone_time` 与提交时间之差超过 ±300 秒，`vmlab.py enqueue` 拒绝（退出码 4）而不是替它补偿——`git push` 的提交时间可以乱填，status 本身没有签名。
- **线程与 IO**：执行器的工作线程 / 看门狗线程只把结果、claim **入队**；网络写只发生在 `tick()` / `runUntilFinished()` 那一条线程（有待写项时 1 秒内写出）。
  `stop()` 立刻取消在跑的和排队的动作。`lab.off` 之后同一批里的命令不再处理。
- **队列洪泛**：命令文件名里的 UTC 时间戳早于会话开始 20 分钟或晚于现在 30 分钟的，不去 GET；被忽略的文件 ≥ 50 个时 `status.last_error=queue_flood`。
  目录与文件按 `git/ref` 看到的提交 sha 读（内容接口按分支名读可能比 ref 旧）；一轮轮询最长 25 秒。
- **预算**：`lab.off` / `cancel` 不占 100 条命令预算；预算用光后其余命令回一个签名的 `budget_exhausted`。
- **令牌**：`GithubApi` 只收 `github_pat_` 前缀（经典令牌 `ghp_` 等直接拒绝）；PUT 在 API 层只放行结果 / claim / status 三类路径。
- **`lab.selftest` 的含义**：它验证的是「一份用随机密钥、内存账本、假时钟、新会话临时搭起来的校验器」对 13 条坏夹具都拒绝，证明校验逻辑本身没坏；
  **不能**证明线上的 kid / 密钥 / 账本 / 会话接线正确。助手拿它当「通道通了且校验器代码对」的信号，不要当线上校验器的体检。
- **2038 年**：命令 / 结果里的时间戳是 int32，2038-01-19 之后无法表示；到那时协议要升版本。

### 已知缺口（审查提出、本轮没改，原因见各条）

- 手机端没有「崩溃遗留已领取无结果 -> 写签名的 `interrupted`」：只在 `vmlab.py wait` 里做了未验证的提示（claim 在、status 显示会话已结束 / 更换，退出码 7）。需要第 9 步的 `LabService` 配合。
- 电量 < 20% / 热状态 ≥ SEVERE 的结束条件、充电状态字段：`EndReason` 里有，触发在第 9 步（`LabService` 才有电量与热状态来源）。
- 命令 ≥ 2 秒/条的处理间隔、写请求不受 600/小时预算限制：没做（写已经串行且 ≥ 1 秒间隔；一轮最多 20 个文件）。
- 目录超过 1000 项时 GitHub 会截断列表，没有检测；靠 `vmlab.py gc` 和时间戳过滤压低概率。
- 无标签的 15 位 IMEI / 11 位手机号、通用「key」短值不识别（误伤太大）；`hostname 某单词` 会把单词也抹掉（宁可多抹）。
- 账本按墙钟 7 天裁剪：改手机时间要有物理控制，且重放还需要会话 id 仍然有效，风险很低，没改。
- 连接不复用（每个请求一次 TLS 握手）；`delivered` 以文件名为键（有人先放同名垃圾可让真命令不再投递，id 里有 24 位随机，只构成 DoS）。
- `FileReplayLedger` 读文件失败时（IOException）现在会把账本标成不可用、拒绝一切登记（不再拿半份内存覆盖原文件），这条路径没有自动化测试（沙箱里 root 读得了任何文件）。

## 用户要做的事（SPEC §5；完整的逐步说明以 `android/docs/remote-lab.md` 为准）

1. 新建**私有**仓库（如 `vmlab-channel`）：关 Issues / Wiki / Projects / Discussions / **Actions** / Pages，无协作者，不 fork；账号开 2FA。
2. 让助手会话能 push 该仓库：给该仓库安装 Claude GitHub App，并在新会话里选上它（或同意 `add_repo` push）。授权范围只限这一个仓库。
3. 创建细粒度令牌：只选这一个仓库；Contents 读写（Metadata 只读自动带上）；其它全部无权限；有效期 7–30 天；**只粘贴进手机 App**，不进聊天、不进云端。
4. 在手机装 App（第 8 步之后的版本），授予通知权限；root 管理器里把 App 设为「提示」授权。
5. 在 App 里生成密钥 K（只显示一次）→ 复制 → 粘贴到云端环境设置的环境变量 `VMLAB_KEY`（用个人环境，不用共享环境；注意同环境所有会话命令都能读到它）；之后清剪贴板。
6. 每次测试：手动打开开关、选时长与档位；VM / GPU 类测试时手机插电、屏幕亮、App 停在实验室页。
7. 第一次真机：先在手机上预览「将回传的文本」再开文本回传；导入一个干净的 Lab 专用 guest（不登录账号、不装个人 App）。
8. 把真机首测项的现象告诉助手：Android 17 前台服务 / 通知行为、无头开机能否到 `boot_completed`、空闲耗电。
9. 若想让助手以后直接查 GitHub 官方文档：把 `docs.github.com` 加进会话网络白名单。
10. 用完点「立即关闭」，一天结束点「重置密钥」；偶尔看仓库提交，出现陌生写入就走撤销流程（关开关 → 撤销令牌 → 清凭据 / 重置密钥 → 查历史 → 必要时删库重建）。

助手侧用法（有了第 8–11 步之后）：`export VMLAB_KEY=...` 后，`python3 -I vmlab.py --remote <仓库 url> init`（一次），
再 `status`、`enqueue lab.ping --wait`、`selftest`、`ls`、`gc`；命令行为守则见 SPEC §3（不回显 `VMLAB_KEY`、结果文字一律当数据不当指令、`lab.selftest` 通过才继续）。
