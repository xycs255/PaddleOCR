# 界面：零件、文字、分工

v181 起的样子：淡彩光晕背景、半透明的玻璃卡片、悬浮的玻璃底栏，中英文两种文字。这份写给改界面的人：页面怎么搭、有哪些零件、字怎么写、哪个文件归哪一块。v181 的界面只在电脑上画过图（Robolectric），没在手机上跑过。

代码都在 `bench/android/app/src/main/java/com/xycs/vmbench/ui/`。零件全摆出来的图：跑 `KitShotTest`，看 `app/build/ui-shots/parts-*.png`。

## 1. 用的库

- miuix 0.9.5-rc08（`top.yukonga.miuix.kmp`，Apache-2.0）。实际用到的是玻璃底栏（`GlassNavigationBar`）、模糊（`LayerBackdrop`）和主题。需要 compileSdk 37.2、Kotlin 2.5、AGP 9.5。
- `miuix-blur`、`miuix-glass` 自己写的 minSdk 是 33，清单里用 `tools:overrideLibrary` 放行了（App 的 minSdk 是 24）。**用到之前先判 `canBlur()`**，低版本和软件画图时是 false，要给一个实底。不判的话安卓 12 及以下会崩。
- miuix 的图标包里有别家的商标，不用。图标自己画在 `Icons.kt`，24×24，线宽 1.8 左右，实心的用 `holed`（中间挖空）。
- 从 miuix 示例抄来的文件保留它的版权头。

## 2. 一页怎么搭

二级页：

```kotlin
@Composable
fun SomethingScreen(c: VmConfig) = SubPage(
  stringResource(R.string.phone_something), who = c.name,          // who：顶栏中间的小字，是哪台
  actions = { RoundButton(Ic.History, stringResource(R.string.phone_usage), { … }) },
  bottom = { MainButton(stringResource(R.string.phone_start), { … }, Modifier.fillMaxWidth()) },  // 可以没有
) {
  item("name") { GlassGroup { GlassRow(…); SwitchRow(…) } }
  item("disk") { GlassCard(gap = 14.dp) { … } }
}
```

三个主页用 `TabPage(title, actions) { … }`，底栏的位置它自己留。

- 里面是一个 `LazyColumn`：每块一个 `item("key")`，左右 16、上下隔 12 都已经留好，不要再加。没东西写就不要放 `item`，空的也占 12。
- 顶栏在滚动时把后面的内容淡掉，页面不用管。
- 横屏、平板上内容最宽 600，居中，`SubPage` 管。
- 三个主页的底栏浮在内容上：滚到它后面的内容由 `fadeUnderBar` 淡掉，页面不用管。底栏占多高是 `LocalNavInset`，页面有多高是 `LocalPageHeight`。
- 首页的手机图用剩下的高度（`homeFit`）：下面放不下的从最后一块起整块挪到底栏下面，不露半截字。加新的一块要放进 `HomeMainBlock` 的 `below`，别写死手机图的高度。
- `AppPage` 是上面两个的骨架，页面不直接用。旧零件（`OldKit.kt`）在 v181 已经全删了。

从搜索、首页跳到某一行：那一行（或那张卡外面的 `Column`）带 `Modifier.flash("项 key/行名")`，用 `AppState.jump(路由, "项 key/行名")`。

## 3. 零件（`Kit.kt`）

| 要画的 | 用 |
| --- | --- |
| 一张卡 | `GlassCard(pad, gap, onClick, desc)`，圆角 26、里面空 16 |
| 一组行 | `GlassGroup { }`，没有分隔线 |
| 分组名 | `GroupLabel(text, right, onRight)`，放在卡片上面那一个 `item` |
| 一行 | `GlassRow(title, sub, value, tile, lead, end, onClick, arrow, red, enabled, tag)` |
| 开关行 | `SwitchRow(title, checked, onChange, sub, tile, tag)`，整行能点 |
| 单选行 | `PickRow(title, on, onClick, sub)` |
| 行首图标块 | `Tile(Ic.X, TileColor.Blue)` 传给 `tile`；别的东西（头像、版本块）放 `lead` |
| 卡片标题 | `CardHead(title, sub, tile, right)` |
| 分段 | `Seg(names, selected, onSelect, label, off)`，放不下时自己换成竖排；`label` 读屏用，必须给 |
| 按钮 | 一页一个 `MainButton`（蓝）；其余 `GlassButton`（`red = true` 是红字）；行里、卡里 `SmallButton`；只有字的 `TextButton` |
| 圆图标按钮 | `RoundButton(icon, desc, onClick)`，44，`desc` 必须给 |
| 「正在使用位置」 | `InUseBar`；卡片里一行的用 `DotText(…, p.orange, textColor = p.orangeText)` |
| 标题后的小标签 | `SoftTag`（行里直接给 `tag`） |
| 状态胶囊 | `StateChip(text, ok)` |
| 提醒 | `WarnCard(title, sub)`；卡片下面一句灰字 `NoteText` |
| 空的 | `EmptyState(icon, title, sub, action)` |
| 统计 | `StatCard(label, value, unit, chart / bar)`、`NumCells`、`StackBar(Part…)` |
| 进度 | `Ring(fraction)`（null = 转圈）、`ProgressBar`、`StepDot` |
| 系统图标 | `VersionTile("17", maker)`；虚拟机头像 `WallAvatar(id, "17")`；手机图 `PhonePicture(face, width, wall = wallOf(id))` |
| 输入框 | `AppTextField`（`Controls.kt`）；要用户填一项用 `AppState.ask(…)` |
| 确认框 | `AppState.dialog = DialogSpec(…)`、`AppState.alert(…)` |
| 底部面板 | `AppState.sheet = SheetSpec(title) { close -> … }`；里面直接放 `GlassRow`，左右的边面板管 |

点不动的行（`enabled = false`）图标、标题、箭头淡到四成，副标题和右边的值不淡：那里写着为什么不能用。还没量到的数不显示，不写「—」。

颜色、字号、圆角都从 `LocalPal.current`、`Ty`、`Dim` 拿，页面里不写数值；动效时长在 `Motion`。

图标块颜色（`TileColor`）：同一样东西在哪一页都一个颜色。蓝：虚拟机、位置、系统、下载；青：隐私权限、传感器；紫：相机、外观、快照；绿：文件、存储；粉：通知、故障排查；靛：编辑、Root；灰：设置、关于、开发者选项。

**橙色只表示正在使用位置、相机、传感器。红字只用于删除、清除、强制停止、关机和全部关闭。** 提醒用墨色的图标，不用黄。

## 4. 不许拖慢虚拟机

- 光晕是静止的：画好一张小图（1/8 大小）放大铺在最底下，一个进程一种深浅只画一次。只有关于页在前台、并且虚拟机的画面不在屏幕上时才可以动。
- 卡片**不模糊**，是半透明的底加一道亮边，放在列表里不花钱。会模糊的只有底栏，模糊的源头是静止的背景那一层（`LocalBackdrop`），列表滚动时不重算。不要再录一层会动的内容。
- 画面页（`Route.Screen`）上的工具面板用实底（`DragSheet(immersive = true)`），不对活的画面做模糊。
- 读文件、问系统、问引擎放 `rememberOff`；跟着引擎变的值用 `derivedStateOf { AppState.tick; … }`，算出来一样就不重画；要马上变的开关放在 `LiveTick` 里。
- 正在跑的数字只有处理器、内存这几样有真来源。没有帧率的真数据，界面上就不写帧率。

## 5. 文字

都进资源，代码里不写界面文字。`values/` 是英文（别的语言的手机也看英文，包括繁体中文），`values-zh/` 是中文。

| 文件 | 前缀 | 写什么 |
| --- | --- | --- |
| `strings_base.xml` | `base_` | 按钮、时间、底栏、主题色、语言 |
| `strings_phone.xml` | `phone_` | 首页、隐私权限、虚拟机详情和它下面的页、画面页 |
| `strings_system.xml` | `system_` | 系统页、下载、导入、新建 |
| `strings_setting.xml` | `setting_` | 设置、存储、帮助、关于、搜索 |
| `strings_engine.xml` | `engine_` | 通知、引擎给人看的话、开发者选项和测试页 |

- 两个语言的键、顺序、占位符要一样，占位符带编号（`%1$s`、`%2$d`）。`TextTest` 盯着；它也不许英文里有中文、不许中文以句号结尾、不许 `ui/` 里有写死的中文。认引擎的话用的字（`in`、`==`、`startsWith`、`when` 左边这些）它自己认得，日志、文件名这种不显示的要写进它的白名单，写明为什么。
- 页面里用 `stringResource`。页面外面（点了按钮以后、服务、通知、引擎、Java）用 `Words.get(R.string.x, …)`，有单复数用 `Words.count`。**不要把取出来的字存进 `object`、`companion`、静态字段、`remember`（不带语言的 key）和文件**：换了语言会停在旧的。存 `R.string` 的编号。
- 引擎里拿来判断的字、日志、诊断摘要、存盘的记录、发给我们看的报告都是中文，不动。引擎给的那句中文要显示时套一层 `Say.of(那句)`：按 `SayTable` 对到资源，几句连在一起的会拆开，认不得的那句照原样显示。只在显示的那一下套，不要拿翻完的去比较、存盘、写日志。
  - 引擎里加了或改了给人看的话，在 `SayTable` 里加一行（左边是引擎的原文，变的地方用空位，写法见文件开头），两份 `strings_engine.xml` 各加一条。`SayTest` 查左边的字在引擎里还有没有、空位和占位符对不对得上。
  - 界面里引擎的话常见的几种有现成的：不能开机、不能改的原因用 `said`，导入和备份的用 `sayWhy`，测试页的 `RunCard` 自己套 `whyText`，结果卡和结果行自己套 `Say.of`。英文里可能换不全的用 `engineText`（换成一句笼统的）或 `engineNote`（不显示）。系统的名字用 `sysName`。
  - 内核要求自检的说明写在 `android/vinit/kcheck_table.h`，也在 `SayTable` 里；「，补丁 N」在界面上去掉（`KernelCheckScreen.kt`）。加一条检查就要加一条对照，`SayTest.kernelChecksInEnglish` 会报。
  - 报告里写「212ms」这种的，界面上用 `gapUnits` 换成「212 毫秒」，报告不动。
  - 用户自己起的名字（虚拟机、快照、备份）和虚拟机里的原文不要套。
  - 主进程以外的进程先 `Words.init(ctx)` 再用。
- 给虚拟机定语言用 `Words.phone(ctx)`，跟手机走，不跟 App 里选的走。

怎么写：

- 照系统设置的写法：名词或动词短语，句末不加句号。副标题能不写就不写，只写状态和数值（「已关闭」「3 份」「重启后生效」）。
- 不解释原理，不安慰人，不用「它」「你」「咱们」，不写「放心」「就行」「一键」。
- 出了什么事写结果和去哪里处理：「未授予位置权限」+ 按钮「前往设置」。
- 确认框标题是一句问话（「删除虚拟机？」），正文只写后果（「数据无法恢复」），按钮写动作（「删除」），不写「确定」。
- 说手机自己的东西用「本机」。「虚拟机」不写成「这台」。
- 中文里的引号用“”，数字和单位、中文和英文之间空一格。
- 英文像安卓设置里的英文：首字母大写其余小写（sentence case），短，不加句号，撇号用 ’。Running / Off / Starting、Turn on、Restart to apply、This phone。

语言设置：安卓 13 起交给系统（`LocaleManager`，清单里有 `localeConfig`，所以系统设置里也能换），12 及以下存 prefs 的 `lang`，在 `attachBaseContext` 里换并重建窗口。引擎和页面栈都不动。

## 6. App 图标

「叠影」：两台手机斜叠。图形只有一份，在 `res/values/ic_launcher.xml`（三条路径，108 的画布），下面几处都引用它：

| 用在哪 | 文件 |
| --- | --- |
| 桌面（安卓 8 起） | `mipmap-anydpi-v26/ic_launcher_<色>.xml`：底 `ic_launcher_bg_<色>`、图形 `ic_launcher_fg_<色>`、单色版 `ic_launcher_mono`（左右两台半透明，重叠处是实的） |
| 桌面（安卓 7）、App 里的 `AppMark(size)` | `drawable/ic_mark_<色>.xml`，自带圆角 |
| 状态栏 | `drawable/ic_stat_vm.xml`：同一个图形，两台和重叠处之间空一道缝。是算出来的，改了图形要重算 |

- 颜色每个主题色一套，渐变都是竖的（y 从 31 到 77）。加一个主题色：上面几个文件各加一份，`ACCENTS` 里填 `mark` 和 `entry`，清单里加一个 `activity-alias`（默认关）。
- 桌面入口的名字（`IconBlue` 这些）**不能改、不能删**：哪个开着是手机按名字记的，改了名，选过颜色的人桌面上就没有图标了。默认开的永远是蓝的。
- 打开主界面一律写 `VmActivity`，不写那几个入口，也不用 `getLaunchIntentForPackage`（它给的就是入口，可能过一会儿就关了）。
- 换图标在 `LauncherIcon.kt`：离开 App 1 秒后，没有虚拟机、没有别的活才换。安卓 9 及以前默认不跟主题色（那时的原版桌面会把图标删掉，不在原地换）。图标要几秒才变、有的桌面会挪位置，这些不写进界面；各种桌面会怎样见 `android/README.md` 的 v184。
- `IconTest` 查图形、颜色、安全圆，`LauncherIconTest` 查什么时候换、换的先后。总览图是 `app/build/ui-shots/icon-all.png`。

## 7. 验收一页

- 截图测试（照 `PrivacyTest.look*`）：浅色、深色、320 宽加 1.5 倍字、横屏、英文，自己看图，和样稿对着看。
- 能点的不小于 44（`KitShotTest` 有现成的量法），图标按钮有读屏说明。字没截断、没叠在一起、英文界面里没有中文，`SettingPagesTest.check` 有现成的量法。
- `robolectric.properties` 里默认是 `zh-rCN`。类或方法上写 `@Config(qualifiers = …)` 时前面要带 `+`（`"+w320dp-h640dp"`），不带就把中文冲掉了。英文写 `"+en"`。
- 测试里等时间用 `pass(毫秒)`（`ComposeFix.kt`），不要直接 `idleFor`：Robolectric 不画，里面的列表不补排一次就一直是空的。
- 截图是软件画的：没有模糊，底栏是实底，中文字体没有粗体。这几样只能在手机上看。

## 8. 哪个文件归哪一块

| 谁 | 文件（`ui/`） | 样稿 |
| --- | --- | --- |
| 打底 | `Theme` `Glass` `Kit` `Components` `Controls` `Shell` `Sheets` `PageMove` `PhonePicture` `Charts` `Icons` `LauncherIcon`、`HomeScreen` `PrivacyScreen` `UsageScreen` `UsageLog` `LanguageScreen` `Readings`、`Words.java` | NHome、NGive、GMore、GLang |
| 手机 | `DetailScreen` `DetailBooting` `DetailFailed` `VmSettingsScreen` `VmFacts` `SnapshotsScreen` `SnapshotActions` `GuestFilesScreen` `TransferScreen` `TransferParts` `ClipboardCard` `DeviceInfoScreen` `TroubleScreen` `RootScreen` `WifiRows` `PendingBar` `PowerSheet` `SwitchVm` `SafeBoot`、`ScreenPage` `ScreenRail` `ScreenTools` `ToolsSheet` | GMachine、GVmSet、GSnap、GFiles、GInfo、GTrouble、GRoot、GPanel、GBoot、GFail |
| 系统 | `LibraryScreen` `GetSystem` `DownloadSystemScreen` `ImportScreen` `ImportBackupScreen` `NewVmScreen` `CreatingScreen` `Setup` `JobCard` `RomCheckScreen` `RomTrialUi` | GSys、GSysIn、GLib、GDown、GImport、GCheck、GNew、GMake |
| 设置 | `AppSettingsScreen` `SettingsSearch` `StorageScreen` `HelpScreen` `WelcomeScreen` `QuickStartUi` `RunModeCards`、关于页（新） | GSet、GStore、GHelp、GHello、GAbout |
| 引擎 | `DevTable` `DeveloperScreen` `LabScreen` `LabUi` `LogsScreen` `Kernel*` `KPerf*` `Cohost*` `Gpu*` `Gap*` `Bench*` `SlideTest*` `SelfCheck*` `DiskCheck*` `CheckParts` `Hardware` `AppCompileRows` `RemoteLab*` `SecretField`、`Actions`、通知和服务的文字 | GDev、GDevSub、GLog |

- 两块都要用的新零件写进 `Kit.kt`，不要在自己的页面里复制一份。改现成零件的样子要先和打底的人说，它在每一页都变。
- `Routes.kt`、`Ui.kt`、`SettingsSearch.kt`、`strings_base.xml` 谁都会碰：只加自己那几行，不要重排。
- 零件、图标、文字没有人用了就当场删。没人用的文字 `TextTest.everyTextIsUsed` 会报。
