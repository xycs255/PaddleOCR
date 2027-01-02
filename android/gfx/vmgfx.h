#pragma once
#ifdef __cplusplus
extern "C" {
#endif

// 在 addr（unix socket 路径、"@抽象名" 或 "tcp:端口"）上等虚拟机连接，阻塞直到 vmgfx_stop()。
// width/height 是报告给客户机的屏幕尺寸。成功返回 0，失败返回 -errno。
int vmgfx_run(const char* addr, int width, int height);
void vmgfx_stop(void);
// 把画面显示到这个窗口（安卓上是 ANativeWindow*，函数内部会 acquire；width/height 是窗口像素尺寸）。
// 传 NULL 断开（返回时渲染器已不再使用旧窗口，SurfaceView 的 surfaceDestroyed 里调用）。
void vmgfx_set_window(void* window, int width, int height);
// 直接送手机的合成器时（VMGFX_DIRECT=1）窗口本身没有画面：把现在的画面往窗口上也画一份，返回时已经画好。
// App 从窗口取像素（PixelCopy）以前调。返回 0 = 不用（窗口里本来就有）
int vmgfx_paint_window(void);
// 录屏：把显示窗口上的每一帧再画一份到 window（安卓上是编码器的输入 ANativeWindow*，内部会 acquire）。
// 窗口形状要和显示窗口一样（横的配横的）。成功返回实际的缓冲尺寸 (宽 << 32) | 高：编码器可能不按要的尺寸来，
// 调用方要核对；-1 = 渲染器还没起来，-2 = 这个窗口接不上（手机 GPU 不支持）。
// 传 NULL 停止（返回 0；返回时渲染器已不再用旧窗口），没在录也可以调。
long long vmgfx_set_record_window(void* window, int width, int height);
// 报告给客户机的显示模式（docs/refresh-rate.md）：同一个尺寸，fps[0..count) 每种刷新率一个，0 号是开机时用的。
// 下次有虚拟机连上时生效，替换整张表（可以和 vmgfx_run 的尺寸不同）；now = 1 连着也马上换（客户机还没读过时才有用）。
// 返回 0 = 好了，1 = 有虚拟机连着，下一台才用；-EINVAL = 尺寸不对、多于 16 种、有重复或不在 1..1000。
int vmgfx_set_display_modes(int width, int height, const int* fps, int count, int now);
// 客户机现在的刷新率。异步合成的栅栏由渲染器的 vsync 线程放行（一开始 60 Hz）：客户机换到 120 Hz 而这里没跟上，
// 画面还是只有 60 帧。没有虚拟机连着时不管；每台连上时先回到 60。
void vmgfx_set_vsync(int hz);
// 这个库有哪些后加的功能：1 = 录屏，2 = 横的显示窗口里把画面转正，4 = 显示模式表，8 = 传感器和定位，16 = 相机，32 = 虚拟基带，64 = vmgfx_vsync，
// 128 = 触摸的时刻，256 = 滑动时逐帧记录，512 = 振动，1024 = 下面的 vmgfx_ctx_wait，2048 = 下面的 vmgfx_tune（老库没有这两个函数，调用方当 0、-1），
// 4096 = 视频硬件解码（下面的 vmgfx_media_*）
#define VMGFX_CAP_TUNE 2048
#define VMGFX_CAP_MEDIA 4096
int vmgfx_caps(void);
// 现场改一个数，下一帧、下一次报 vsync 起算；只管这个进程，不存。返回改以前的值；value = -1 只看不改。不认的键、不合适的数返回 -1，什么也不改。
//   pick_old         0 / 1：直接送手机的合成器时，1 = 用以前的三块缓冲、编号最小的空着就用，0 = 先挑手机真的用完了的，不够再多建一块
//   vsync_margin_us  500..8000：跟着手机的 vsync 时，最慢那一成帧交出去要比期限早多少微秒；0（默认）= 自己定
//   one_go           0 / 1（默认 1）：合成、送显、建栅栏一次做完，和 vinit 给 hwc3 打的 compose 补丁是一套。进程起来时 VMGFX_ONE_GO=0 的不认
//   thread_table     0 / 1（默认 1）：vmgfx_stats 时要不要顺便往日志里写一张线程表。App 滑完自己取的那几次不要，会把渲染器的日志挤满
int vmgfx_tune(const char* key, int value);
// 视频硬件解码（mediadec.h）：虚拟机里的应用放视频时用手机的解码器。给名单，下一台连上时用；NULL、空 = 不解。一行一种：
//   avc|hevc|vp9|vp8 硬件解码器名 软件解码器名 low-latency支不支持（0/1）        名字只认 [A-Za-z0-9._-]，最长 128，没有就写 -
// 有一处不对整张不要，返回 -EINVAL；0 = 好了。
int vmgfx_media_set(const char* list);
// 从虚拟机上次连上起的账，UTF-8，返回长度，放不下 -1（4 KB 够）：
//   media codecs 0x位 draw gpu|cpu|none live 几个开着 yuvahb 显卡画得进去没有 undrawn 还了帧没画成的
//   codec 种类 opened hw sw none frames standin late restart failrun 数… why 最近一次出错（到行尾，可以空）
//   flow 种类 in 交了几包 out 手机出了几张 skip 出了没用上 decode_us 平均一张从交到出 get_us get_max_us 虚拟机每次等多久
//   now 种类 宽x高 hw|sw 解码器名                                          每个开着的一行
// standin = 拿上一张顶的，late = 等满的，failrun = 接着几段硬件软件都一张没出（出了一张就回 0）。
int vmgfx_media_state(char* out, int size);
// 有解码器开着时这个文件在，里面是名字；都关了就删。App 崩了以后看它还在不在。NULL = 不写了
void vmgfx_media_live(const char* path);
// 手机的图形上下文：每个 App 能有的个数有限，虚拟机里所有应用的都算在我们头上。等到快用完了（返回 1）或者有应用正因为
// 建不出来在等（返回 2），最多等 timeoutMs 毫秒，没有事返回 0。App 有一个线程一直在等就算在听：渲染器这时才会让建不出来的
// 应用等着（最多 4 秒），指望 App 去请虚拟机放掉一些。0 = 马上返回，只看一眼（1、2 还留着，下次等的时候照样给）；负数 = 不听了。
// out 总会填，一行一条，都是 ASCII，size 至少 64：
//   save 开没开 live 现在几个 peak 最多有过 cap 碰到过的上限 guess 猜的上限 hits 到过几次 saved 等到了几次 lost 没等到几次
//   own shared n sync n readback n window n nowindow n     渲染器自己的
//   p 第几个进程 占着几个 pid 名字                              虚拟机的；内核没说是谁时 pid 是 0、名字是 -
int vmgfx_ctx_wait(int timeoutMs, char* out, int size);
// 手机的传感器、定位给虚拟机。虚拟机里的驱动连过来、说话、断开时调 fn（在 vmgfx_run 的线程里，拿着锁：里面不能等别的线程）：
//   text 在 OPEN / CLOSE 时是服务名（sensors、vmsens、vmvib、gps、camera、camera:name=…），MSG 时是驱动说的那句话。id 是这条连接，断开后不再用。
// 没有数据给时什么也不发，驱动就像在没有信号的地方一样等着。
enum { VMGFX_DEV_OPEN = 1, VMGFX_DEV_MSG = 2, VMGFX_DEV_CLOSE = 3 };
typedef void (*vmgfx_dev_fn)(int id, int what, const char* text);
void vmgfx_dev_listen(vmgfx_dev_fn fn);
// 告诉虚拟机有哪些传感器（goldfish 的位掩码）；0 = 没有，这时 sensors、vmsens 不会叫 fn。驱动开机时只问一次
void vmgfx_dev_sensors(int mask);
// 往一条连接送数据：sensors 是一句话，gps 是整行的 NMEA。连接没了、客户机收不过来返回 -1（这一份就丢了）
int vmgfx_dev_send(int id, const char* data, int len);
// 相机：驱动说的每一句（list、connect、start、frame …、stop、disconnect）都要用 vmgfx_dev_send 答「ok」「ok:内容」或「ko:原因」，
// 不答它就一直等着；一秒内答不上，它会当成出错自己退出。
// 「frame dim=宽x高 pix=格式 offset=位置 …」要先用这个把画面写进虚拟机的那块内存（内核的 GFPIPE_BLOCK），再答 ok。
// pic 是 YUV 4:2:0 的画面（uv_step：1 = U、V 各一个平面，2 = 交错），顺时针转 rotate 度以后放进去：fit = 1 整张看得见、四周留黑，
// 0 铺满、裁掉多的。pic 为 NULL = 黑的。没写成返回 -1。渲染器另外留一份（到驱动说下一句话为止）：
// 驱动放开这块缓冲时只告诉渲染器一个地址，画面要从这一份里取
struct vmgfx_picture {
    const unsigned char *y, *u, *v;
    int w, h, y_stride, uv_stride, uv_step, rotate, fit;
};
int vmgfx_cam_frame(int id, unsigned long long offset, int w, int h, int rgba, const struct vmgfx_picture* pic);
// 一行文字（UTF-8，不带换行）：「缓冲更新 N 次：有内容 N，没有内容 N，大小不对 N；送进虚拟机 N 帧 N MB」。
// 缓冲更新 = 虚拟机的 CPU 画完一块图形缓冲、要这边显示的次数。相机的画面这边有；别的请虚拟机内核送来，后面接着
// 「；取回 N 次 N MB，平均 N.N ms，最长 N ms，没等到 N」（老内核不会送：「；内核不会送回」，那时别的都算「没有内容」）。
// 从最近一台虚拟机连上起累计，取了不清零。返回写入长度，放不下返回 -1
int vmgfx_cam_stats(char* out, int size);
// 「着色器：……」一行文字（UTF-8）：手机驱动编了几个着色器、链接几次、花了多少毫秒，客户机存下的程序二进制读回来成没成、为什么
// （vmshader.h）。连上超过一分钟的，换行以后再有「着色器（连上后头一分钟）：……」。
// 从最近一台虚拟机连上起累计，取了不清零；还没编过是空串。返回写入长度，放不下返回 -1（2 KB 够）
int vmgfx_shader_stats(char* out, int size);
// 虚拟基带：给 15 位的 IMEI 就开，NULL 或空的就关（一开始是关的）。对下一台连上的虚拟机生效，连着的不变。
// 返回 0；号码不对（要 15 位、校验位对、不全是 0）返回 -EINVAL，这时算关。日志里不写号码
int vmgfx_set_modem(const char* imei);
// 往虚拟机的触摸屏（内核 vmgfx-touch 设备）送 count 个输入事件，每个 8 字节：
// u16 type, u16 code, s32 value（和 struct input_event 后半截一样，小端）。坐标范围 0..32767。
// type 0xfffe 是「后面这一帧（到 SYN_REPORT 为止）是什么时候的」：value 是 CLOCK_MONOTONIC 微秒的低 32 位，这里换成多久以前。
// 只有内核日志里说过「input takes ages」才能发，老内核不认识它。
// 虚拟机没连上时返回 -1。
int vmgfx_input(const void* events, int count);
// 送一次触摸，等到客户机的下一帧合成好、交给手机：纳秒；画面没静够 quietMs 是 -1，没连上 -2，timeoutMs 内没有新画面 -3。同时只能有一个在等
long long vmgfx_input_probe(const void* events, int count, int quietMs, int timeoutMs);
// 手机屏幕的节奏（docs/refresh-rate.md「跟着手机的 vsync」）：deadline 是赶上某一次刷新最晚要交帧的时刻，period 是周期，都是
// CLOCK_MONOTONIC 纳秒；lead 是那次刷新的预计上屏时刻比 deadline 晚多少，0 = 不知道（帧上就不写哪次刷新上屏）。画面显示着时每秒左右报一次，刷新率变了马上报；5 秒不报，虚拟机就退回自己的定时器。
// 虚拟机没连上、周期不合理返回 -1
int vmgfx_vsync(long long deadline, long long period, long long lead);
// 滑动时逐帧记录（slidelog.h，docs/refresh-rate.md §7）：手指按着和松手后 1 秒里，每一帧在各段的时刻记在固定大小的环里。
// on：1 = 记，0 = 不记（一开始是这样），-1 = 不改。phone_mhz 是手机屏幕现在的刷新率（毫赫），guest_hz 是客户机的，0 = 不知道。
// 每次按下以前说一次；按着的时候手机换了刷新率，再说一次
void vmgfx_slide_on(int on, int phone_mhz, int guest_hz);
// 滑完 1.3 秒以上、还没取过的，一次滑动一行（slideLine() 的格式）。算账在叫它的线程上做，别在画面、界面的线程上叫。返回写入长度
int vmgfx_slides(char* out, int size);
// 渲染器统计（opengles 收发量、往返时间），写进 out，取一次清零一次。返回写入长度。
int vmgfx_stats(char* out, int size);
// 缓冲服务（docs/gpu-turnip.md §3.6）：在 path（unix socket 路径或 "@抽象名"）上等虚拟机内核来要 ColorBuffer 的
// dma-buf。立即返回，在自己的线程里服务；可以在 vmgfx_run 之前调。已经在听就先停再重来。
// 返回 0 或 -errno。要 VMGFX_FEATURES 里有 AhbColorBuffer:enabled，不然每次都答「不支持」。
int vmgfx_vmbuf_listen(const char* path);
void vmgfx_vmbuf_stop(void);
// 一行文字：AHB 缓冲建了多少、退回普通纹理多少次和原因、服务给出和拒绝了多少次（从进程启动开始累计）。返回写入长度。
int vmgfx_vmbuf_stats(char* out, int size);
// 日志另外追加写到这个文件（NULL 或空字符串：不写）
void vmgfx_log_file(const char* path);

#ifdef __cplusplus
}
#endif
