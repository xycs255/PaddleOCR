package com.xycs.vmbench

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.PixelCopy
import androidx.activity.BackEventCompat
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// 换页：从 AppState.stack 的变化认出是往里推、退回来、切底栏、手机图长大还是放大进画面，只在动的那一小会儿同时组合两页。
// 每一页带着自己的底部导航；退回来时那一页的滚动位置、填过的、展开的都还在（SaveableStateHolder，页面里用 rememberSaveable）。
// 虚拟机画面（SurfaceView）同一时刻只能有一个，也跟不上别的层移动：换页时先取一帧静态的顶上，停下来才挂真的，见 [Handover]。
// 系统关了动画：不建过渡，同一帧直接换，和以前一样。

/** 栈里的一页。同一页在栈里挪了位置还是它，滚动位置这些跟着 id 走 */
internal class PageEntry(val id: String, val route: Route) {
  /** 正在动：真画面先换成静态图 */
  var moving by mutableStateOf(false)

  /** 正在离开：不接手指、读屏读不到、返回键不归它管 */
  var leaving by mutableStateOf(false)
  val phones = HashMap<String, PhoneSpot>()
  val names = HashMap<String, NameSpot>()
}

/** 这个组件在哪一页里；不在换页的里面（弹窗、单独画的）是 null */
internal val LocalPage = staticCompositionLocalOf<PageEntry?> { null }

/** 正在换页的那一套；画面页的把手往里拖时用 */
internal val LocalMoves = staticCompositionLocalOf<PageMoves?> { null }

/** 页面里拦返回键的都用它，不直接用 BackHandler：正在离开的那一页不再拦 */
@Composable
fun PageBack(enabled: Boolean = true, onBack: () -> Unit) {
  val page = LocalPage.current
  BackHandler(enabled && page?.leaving != true, onBack)
}

// ---------------- 两页共有的手机图和名字 ----------------

/** 一页上某台的手机图在哪、画的是什么 */
internal class PhoneSpot {
  var at: LayoutCoordinates? = null
  var width = 0.dp
  var face = PhoneFace.Off
  var still: ImageBitmap? = null
  var step = 0
  /** 正飞在最上面那一层，原来的位置先空着 */
  var flying by mutableStateOf(false)
}

internal class NameSpot {
  var at: LayoutCoordinates? = null
  var text = ""
  var ts = Ty.Name
  var flying by mutableStateOf(false)
}

/** 这张手机图是 id 那台的：首页 ↔ 这台的页面、进出画面时，从这里长过去、收回来。放在 PhonePicture 的 modifier 上；PhoneThumb 自己带着 */
@Composable
internal fun Modifier.sharedPhone(id: String, width: Dp, face: PhoneFace, still: ImageBitmap? = null, step: Int = 0): Modifier {
  val page = LocalPage.current ?: return this
  val s = remember(page, id) { PhoneSpot() }
  SideEffect {
    s.width = width
    s.face = face
    s.still = still
    s.step = step
  }
  DisposableEffect(page, id) {
    page.phones[id] = s
    onDispose { if (page.phones[id] === s) page.phones.remove(id) }
  }
  return onGloballyPositioned { s.at = it }.drawWithContent { if (!s.flying) drawContent() }
}

/** 这是 id 那台的名字，和手机图一起飞 */
@Composable
internal fun Modifier.sharedName(id: String, text: String, ts: Ts): Modifier {
  val page = LocalPage.current ?: return this
  val s = remember(page, id) { NameSpot() }
  SideEffect {
    s.text = text
    s.ts = ts
  }
  DisposableEffect(page, id) {
    page.names[id] = s
    onDispose { if (page.names[id] === s) page.names.remove(id) }
  }
  return onGloballyPositioned { s.at = it }.drawWithContent { if (!s.flying) drawContent() }
}

// ---------------- 静态的一帧 ----------------

/** 换页时从真画面上取的那一帧。只在内存里，关机、换一台、打开防截屏就扔掉（AppState.refresh） */
internal object LastFrame {
  private const val WAIT_MS = 80L
  private const val MAX_W = 720
  private var id = ""
  private var bmp: ImageBitmap? = null

  fun of(c: VmConfig): ImageBitmap? {
    keep()
    return (if (id == c.id) bmp else null) ?: stillKey(c).let { if (it.isEmpty()) null else PhoneStill.of(it) }
  }

  fun put(c: VmConfig, b: ImageBitmap) {
    id = c.id
    bmp = b
    val k = stillKey(c)
    // 横着时取的不给手机图：手机图是竖的，只看得到中间一条
    if (k.isNotEmpty() && fits(c, b)) PhoneStill.put(k, b)
  }

  /** 这一帧的高宽比和手机图里的一样吗 */
  fun fits(c: VmConfig, b: ImageBitmap): Boolean = engine.screenSize(c).let { Math.abs(b.height.toFloat() / b.width - it[1].toFloat() / it[0]) < 0.15f }

  fun keep() {
    val c = engine.current
    if (bmp != null && (c == null || c.id != id || c.noCapture || !engine.isRunning(c))) clear()
  }

  fun clear() {
    bmp = null
    id = ""
  }

  /** 屏幕上有能取的真画面吗；防截屏的那台不取 */
  fun can(): Boolean = Build.VERSION.SDK_INT >= 24 && liveView() != null && engine.current?.let { !it.noCapture } == true

  /** 取一帧，最多等 [WAIT_MS]；取不到就算了 */
  suspend fun grab() {
    val c = engine.current ?: return
    if (!can()) return
    val v = liveView() ?: return
    if (v.width > 0 && v.height > 0) take(c) { back -> copy(v, v.width, v.height, back) }
  }

  /**
   * shot 在后台那条线程上跑（渲染器忙的时候会卡住，旧安卓上要等到拷完），拿到了从哪条线程交回来都行。
   * 来晚了的换页已经不等它，只留着给接上真画面那一下和首页的小图用；这时关了机、换了一台、打开了防截屏就不要
   */
  internal suspend fun take(c: VmConfig, shot: (back: (Bitmap?) -> Unit) -> Unit) {
    val at = engine.startedAt
    val done = CompletableDeferred<Unit>()
    val back = { b: Bitmap? ->
      val good = b?.takeIf { !PhoneStill.black(it) }?.asImageBitmap()
      ui.post {
        if (good != null && engine.isRunning(c) && engine.startedAt == at && !c.noCapture) put(c, good)
        done.complete(Unit)
      }
      Unit
    }
    worker.post { shot(back) }
    withTimeoutOrNull(WAIT_MS) { done.await() }
  }

  private val ui = Handler(Looper.getMainLooper())
  private val worker by lazy { Handler(HandlerThread("last-frame").apply { start() }.looper) }

  private fun copy(v: VmScreen, vw: Int, vh: Int, back: (Bitmap?) -> Unit) {
    if (Build.VERSION.SDK_INT < 24) return back(null)
    try {
      val w = minOf(vw, MAX_W)
      val b = Bitmap.createBitmap(w, (vh.toLong() * w / vw).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
      VmGfx.paintWindow()
      PixelCopy.request(v, b, { r -> back(if (r == PixelCopy.SUCCESS) b else null) }, worker)
    } catch (e: RuntimeException) {  // surface 刚好没了
      back(null)
    } catch (e: OutOfMemoryError) {
      back(null)
    }
  }
}

/** 真画面刚挂上还是黑的（约 300 毫秒）：先盖着静态图，等 surface 好了再淡掉。写在 AndroidView 后面。ratio（高 / 宽）不为 0 就居中放成这个比例 */
@Composable
internal fun Handover(img: ImageBitmap?, ratio: Float = 0f, modifier: Modifier = Modifier) {
  if (img == null || rememberReduceMotion()) return
  var gone by remember { mutableStateOf(false) }
  if (gone) return
  val a = remember { Animatable(1f) }
  LaunchedEffect(Unit) {
    withTimeoutOrNull(800) { while (liveView() == null) delay(16) }
    delay(60)
    a.animateTo(0f, tween(Motion.HANDOVER, easing = LinearEasing))
    gone = true
  }
  Canvas(modifier.fillMaxSize()) { cover(img, if (ratio > 0f) fitted(ratio) else Rect(Offset.Zero, size), a.value) }
}

/** 高宽比是 ratio 的东西在这里放得下的最大、居中（画面页里画面就是这么放的） */
private fun DrawScope.fitted(ratio: Float): Rect {
  val w = minOf(size.width, size.height / ratio)
  return Rect(Offset((size.width - w) / 2, (size.height - w * ratio) / 2), Size(w, w * ratio))
}

/** 铺满 r，多出来的裁掉 */
private fun DrawScope.cover(img: ImageBitmap, r: Rect, alpha: Float = 1f) {
  if (r.width <= 0 || r.height <= 0) return
  val k = maxOf(r.width / img.width, r.height / img.height)
  val w = (r.width / k).toInt().coerceIn(1, img.width)
  val h = (r.height / k).toInt().coerceIn(1, img.height)
  drawImage(
    img, IntOffset((img.width - w) / 2, (img.height - h) / 2), IntSize(w, h),
    IntOffset(Math.round(r.left), Math.round(r.top)), IntSize(Math.round(r.width).coerceAtLeast(1), Math.round(r.height).coerceAtLeast(1)), alpha,
  )
}

// ---------------- 过渡 ----------------

/** Push 推入推出，Fade 淡入（切底栏），Shared 手机图长过去，Zoom 手机图放大成画面，Black 没有图时黑着淡，Slide 返回手势松手后推出去 */
internal enum class MoveKind { Push, Fade, Shared, Zoom, Black, Slide }

/** front 在上面（往里推的那一页、画面），back 在下面。at：0 = 只看得见 back，1 = 只看得见 front */
internal class Move(val front: PageEntry, val back: PageEntry, val forward: Boolean, kind: MoveKind, hold: Boolean, start: Float = if (forward) 0f else 1f) {
  var kind by mutableStateOf(kind)

  /** 还在取静态图：旧的那页先原样放着 */
  var hold by mutableStateOf(hold)
  val at = Animatable(start)

  /** 手机图长过去时旧页淡掉、新页淡进来，按时间匀速走 */
  val clock = Animatable(0f)

  /** 两边的手机图都找到了、开始飞 */
  var flying by mutableStateOf(false)
  val from get() = if (forward) back else front
  val to get() = if (forward) front else back

  /** 手势松手时停在哪（0–1）、从哪边滑的（1 左，-1 右） */
  var pulled = 0f
  var side = 1f
  var img: ImageBitmap? = null
  var ratio = 0f
  /** Shared、Zoom 是哪一台 */
  var vm = ""

  /** 时长打几折：手指已经拖过一段了，剩下的路短，走快点 */
  var part = 1f
}

/** 手指还没松开：front 跟着手，下面露出 back */
internal class Peek(val front: PageEntry, val back: PageEntry) {
  var p by mutableFloatStateOf(0f)
  var side = 1f

  /** 静态图取好了，可以动 */
  var on by mutableStateOf(false)

  /** 不是返回手势，是画面页的把手往里拖：front（真画面）原地不动、照样挂着，back 盖在它上面，再上面是跟着手缩小的静态图 */
  var hand = false

  /** 没有图就不缩，只把画面拉黑 */
  var img: ImageBitmap? = null
  var ratio = 0f
  val vm get() = (front.route as? Route.Screen)?.id ?: ""

  /** 和 [Move.at] 一个意思：1 = 整屏画面，0 = 缩回手机图里；没有图时是黑的程度，拖到能收起的地方正好全黑 */
  val at get() = if (img != null) 1f - p else (p / HAND_CLOSE).coerceAtMost(1f)
}

/** 画面页的把手往里拖过这么多（占七成屏宽的几分之几）松手就收起 */
internal const val HAND_CLOSE = 0.3f

internal class PageMoves {
  private var list: List<PageEntry>
  private val tabs = HashMap<Route, PageEntry>()
  private val dead = ArrayList<PageEntry>()
  var move by mutableStateOf<Move?>(null)
    private set
  var peek by mutableStateOf<Peek?>(null)
    private set
  var host: LayoutCoordinates? = null
  var density = 1f
  var scope: CoroutineScope? = null

  init {
    last = WeakReference(this)
    // 窗口重建（换语言、字号）：页面还是那些，用原来的 id 才接得上存着的滚动位置
    list = saved.map { (id, r) -> if (id.startsWith(TAB)) tab(r) else PageEntry(id, r) }
  }

  private fun tab(r: Route) = tabs.getOrPut(r) { PageEntry(TAB + r, r) }

  /** 栈变了没有、该怎么过渡。组合里调，同一个栈调几次都一样。返回栈顶那一页 */
  fun sync(stack: List<Route>, still: Boolean): PageEntry {
    val old = list
    val m = move
    val pool = old + listOfNotNull(m?.front, m?.back)
    val used = HashSet<PageEntry>()
    val now = stack.mapIndexed { i, r ->
      val e = if (r in AppState.tabs) tab(r).takeIf { it !in used } ?: PageEntry(newId(), r)
      else old.getOrNull(i)?.takeIf { it.route == r && it !in used } ?: pool.firstOrNull { it.route == r && it !in used } ?: PageEntry(newId(), r)
      used += e
      e
    }
    val top = now.last()
    if (now.size == old.size && now.indices.all { now[it] === old[it] }) {
      if (still && (m != null || peek != null)) settle()
      return top
    }
    list = now
    saved = now.map { it.id to it.route }
    dead += pool.filter { it !in used && it !in dead }
    dead.removeAll(used)
    val from = m?.to ?: old.lastOrNull()
    val pk = peek
    if (from === top) {
      if (pk != null) dropPeek()
      return top
    }
    dropPeek()
    if (still || from == null || from.lost()) {
      jump()
    } else if (m != null && top === m.from && m.hold) {
      // 还在取静态图、什么都没动过就反悔：留在原来那页，不把新的那页再摆出来一次
      jump()
    } else if (m != null && top === m.from && (m.kind == MoveKind.Push || m.kind == MoveKind.Zoom)) {
      // 还没走完就反悔：从现在的地方退回去
      begin(Move(m.front, m.back, !m.forward, m.kind, false, m.at.value).also {
        it.img = m.img
        it.ratio = m.ratio
        it.vm = m.vm
      })
    } else {
      jump()
      begin(plan(from, top, old, pk))
    }
    return top
  }

  private fun plan(from: PageEntry, to: PageEntry, old: List<PageEntry>, pk: Peek?): Move {
    val a = from.route
    val b = to.route
    val live = LastFrame.can()
    if (pk != null && pk.hand && pk.on && pk.front === from && pk.back === to) return Move(
      from, to, false, if (pk.img != null) MoveKind.Zoom else MoveKind.Black, false, if (pk.img != null) pk.at else 1f,
    ).also {
      it.vm = pk.vm
      it.img = pk.img
      it.ratio = pk.ratio
      it.part = 1f - pk.p / 2
    }
    if (pk != null && !pk.hand && pk.front === from && pk.back === to) return Move(from, to, false, MoveKind.Slide, false).also {
      it.pulled = if (pk.on) pk.p else 0f
      it.side = pk.side
    }
    if (b is Route.Screen) return Move(to, from, true, MoveKind.Zoom, live).also { it.vm = b.id }
    if (a is Route.Screen) return Move(from, to, false, MoveKind.Zoom, live).also { it.vm = a.id }
    if (b in AppState.tabs && (a in AppState.tabs || to !in old)) return Move(to, from, true, MoveKind.Fade, false)
    val back = to in old
    if (a == Route.Home && b is Route.Detail) return Move(to, from, true, MoveKind.Shared, false).also { it.vm = b.id }
    if (a is Route.Detail && b == Route.Home) return Move(from, to, false, MoveKind.Shared, live).also { it.vm = a.id }
    return if (back) Move(from, to, false, MoveKind.Push, live) else Move(to, from, true, MoveKind.Push, live)
  }

  private fun begin(m: Move) {
    for (e in listOf(m.front, m.back)) {
      e.moving = !(m.hold && e === m.from)
      e.leaving = e === m.from
    }
    move = m
  }

  /** 到终点，没有动画 */
  private fun jump() {
    move?.let { m ->
      for (e in listOf(m.front, m.back)) e.rest()
    }
    move = null
  }

  private fun PageEntry.rest() {
    moving = false
    leaving = false
    for (s in phones.values) s.flying = false
    for (s in names.values) s.flying = false
  }

  private fun settle() {
    jump()
    dropPeek()
  }

  private fun dropPeek() {
    peek?.let {
      it.front.rest()
      it.back.rest()
    }
    peek = null
  }

  /** 这台已经删了：不留一张空白的旧页在那里动 */
  private fun PageEntry.lost(): Boolean = (route as? VmRoute)?.let { store.find(it.id) == null } == true

  /** 真的离开了的那些页，存着的滚动位置也不要了 */
  fun bury(h: SaveableStateHolder) {
    if (dead.isEmpty()) return
    val m = move
    val it = dead.iterator()
    while (it.hasNext()) {
      val e = it.next()
      if (m != null && (e === m.front || e === m.back)) continue
      if (!e.id.startsWith(TAB)) h.removeState(e.id)
      it.remove()
    }
  }

  /** 现在要画的：动的时候两页，平时一页 */
  fun shown(top: PageEntry): List<PageEntry> {
    val m = move
    val k = peek
    // 画面页动的时候不组合（真画面不能动，进去、出来还会藏系统栏），下面垫 Under；只在取静态图那一下、拖把手时还留着旧的
    return if (k != null) listOf(k.back, k.front).filter { it.route !is Route.Screen || k.hand && it === k.front } else if (m == null) listOf(top)
    else listOf(m.back, m.front).filter { it.route !is Route.Screen || it === m.from && m.hold }
  }

  /** 返回手势从画面页上叠着的那页滑出来时，下面露出的那台画面：这时用静态图，停下来才挂真的 */
  fun under(): String? {
    val e = peek?.let { if (it.hand) null else it.back } ?: move?.let { if (it.kind == MoveKind.Slide) it.back else null }
    return (e?.route as? Route.Screen)?.id
  }

  /** 等刚挂上的那页排好，才知道手机图在哪：这一帧里先轮到我们、后排版，所以多半要等到下一帧。有的页没有手机图，不一直等 */
  private suspend fun until(e: PageEntry, vm: String?) {
    withFrameNanos { }
    if (vm != null && e.route !is Route.Screen && rect(e.phones[vm]?.at) == null) withFrameNanos { }
  }

  suspend fun run(m: Move, density: Float) {
    if (m.hold) LastFrame.grab()
    until(if (m.forward) m.to else m.back, if (m.kind == MoveKind.Shared || m.kind == MoveKind.Zoom) m.vm else null)
    aim(m, density)
    if (m.hold) {
      m.hold = false
      m.from.moving = true
    }
    val to = if (m.forward) 1f else 0f
    when (m.kind) {
      MoveKind.Push -> m.at.animateTo(to, tween(if (m.forward) Motion.PUSH else Motion.POP, easing = Motion.Ease))
      MoveKind.Fade, MoveKind.Black -> m.at.animateTo(to, tween(Motion.FADE, easing = LinearEasing))
      MoveKind.Zoom -> m.at.animateTo(to, tween(((if (m.forward) Motion.ZOOM else Motion.UNZOOM) * m.part).toInt(), easing = Motion.Ease))
      MoveKind.Slide -> m.at.animateTo(to, tween(Motion.GESTURE, easing = Motion.Ease))
      MoveKind.Shared -> kotlinx.coroutines.coroutineScope {
        launch { m.clock.animateTo(1f, tween(Motion.SHARED, easing = LinearEasing)) }
        m.at.animateTo(to, tween(Motion.SHARED, easing = Motion.Ease))
      }
    }
    if (move === m) jump()
  }

  /** 两边的手机图都看得见才长过去，不然退回普通的推入推出 */
  private fun aim(m: Move, density: Float) {
    if (m.kind == MoveKind.Shared) {
      val a = m.from.phones[m.vm]
      val b = m.to.phones[m.vm]
      if (seen(a, density) && seen(b, density)) {
        m.flying = true
        a!!.flying = true
        b!!.flying = true
        val x = m.from.names[m.vm]
        val y = m.to.names[m.vm]
        if (x?.at?.isAttached == true && y?.at?.isAttached == true) {
          x.flying = true
          y.flying = true
        }
      } else m.kind = MoveKind.Push
    }
    if (m.kind == MoveKind.Zoom && m.img == null) {
      val pic = picture(m.vm, m.back, density)
      if (pic != null) {
        m.img = pic.first
        m.ratio = pic.second
      } else m.kind = MoveKind.Black
    }
  }

  /** 能拿来放大、缩小的静态图和它的高宽比；没有图、防截屏、横屏、比例不符、对面看不见手机图都是 null */
  private fun picture(vm: String, back: PageEntry, density: Float): Pair<ImageBitmap, Float>? {
    val c = store.find(vm) ?: return null
    val h = host ?: return null
    val img = LastFrame.of(c) ?: return null
    val size = engine.screenSize(c)
    val ratio = size[1].toFloat() / size[0]
    if (c.noCapture || h.size.height <= h.size.width || !LastFrame.fits(c, img) || !seen(back.phones[vm], density)) return null
    return img to ratio
  }

  private fun seen(s: PhoneSpot?, density: Float): Boolean {
    val r = rect(s?.at) ?: return false
    return r.width > 0 && r.top > -r.height * 0.6f && r.top < host!!.size.height - 40 * density
  }

  fun rect(at: LayoutCoordinates?): Rect? {
    val h = host
    if (at == null || h == null || !at.isAttached || !h.isAttached) return null
    val o = h.localPositionOf(at, Offset.Zero)
    // 页面自己可能正缩着（返回手势）：宽按画出来的算
    val e = h.localPositionOf(at, Offset(at.size.width.toFloat(), at.size.height.toFloat()))
    return Rect(o, e)
  }

  // ---- 返回手势 ----

  suspend fun gesture(events: Flow<BackEventCompat>, still: Boolean, scope: CoroutineScope) {
    var k: Peek? = null
    try {
      events.collect { e ->
        if (still) return@collect
        val now = k ?: startPeek(scope)?.also { k = it } ?: return@collect
        now.side = if (e.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
        now.p = e.progress.coerceIn(0f, 1f)
      }
      AppState.sysBack()
    } catch (e: CancellationException) {
      val was = k
      if (was != null && peek === was) scope.launch {
        Animatable(was.p).animateTo(0f, tween(Motion.GESTURE, easing = Motion.Ease)) { was.p = value }
        if (peek === was) dropPeek()
      }
      throw e
    }
  }

  private fun startPeek(scope: CoroutineScope): Peek? {
    jump()
    val top = list.last()
    val under = AppState.sysBackIndex().let { if (it < 0) null else list.getOrNull(it) } ?: return null
    dropPeek()
    val k = Peek(top, under)
    under.moving = true
    under.leaving = true  // 还没松手：不接手指，也别抢返回键
    peek = k
    if (LastFrame.can()) scope.launch {
      LastFrame.grab()
      if (peek === k) {
        top.moving = true
        k.on = true
      }
    } else {
      top.moving = true
      k.on = true
    }
    return k
  }

  // ---- 画面页的把手往里拖 ----

  /** 手指开始拖了。真画面一直挂着，不够远弹回去时马上就能接着用 */
  fun handStart() {
    val top = list.last()
    val under = list.getOrNull(list.size - 2) ?: return
    if (top.route !is Route.Screen || move != null || under.lost()) return
    dropPeek()
    val k = Peek(top, under)
    k.hand = true
    under.moving = true
    under.leaving = true
    peek = k
    scope?.launch {
      if (LastFrame.can()) LastFrame.grab()
      until(under, k.vm)
      if (peek !== k) return@launch
      picture(k.vm, under, density)?.let {
        k.img = it.first
        k.ratio = it.second
      }
      k.on = true
    }
  }

  fun handTo(p: Float) {
    peek?.let { if (it.hand) it.p = p.coerceIn(0f, 1f) }
  }

  /** 松手了、没拖够：弹回整屏 */
  fun handBack() {
    val k = peek ?: return
    if (!k.hand) return
    if (!k.on) return dropPeek()
    scope?.launch {
      Animatable(k.p).animateTo(0f, tween(Motion.GESTURE, easing = Motion.Ease)) { k.p = value }
      if (peek === k) dropPeek()
    }
  }

  companion object {
    /** 测试看动到哪了用 */
    internal val forTest: PageMoves? get() = last?.get()
    private var last: WeakReference<PageMoves>? = null
    private const val TAB = "tab:"
    /** 进程重开以后 id 不能和上次存着的撞上 */
    private val RUN = java.lang.Long.toString(System.nanoTime(), 36)
    private var n = 0
    private fun newId() = "$RUN-${n++}"
    private var saved: List<Pair<String, Route>> = emptyList()
  }
}

// ---------------- 画出来 ----------------

/** 页面栈栈顶那一页；换页的时候有两页。返回手势也在这里接 */
@Composable
fun Pages() {
  val still = rememberReduceMotion()
  val density = LocalDensity.current.density
  val pages = remember { PageMoves() }
  val holder = rememberSaveableStateHolder()
  val scope = rememberCoroutineScope()
  pages.density = density
  pages.scope = scope
  GuardCapture()
  androidx.activity.compose.PredictiveBackHandler(enabled = AppState.stack.size > 1) { pages.gesture(it, still, scope) }
  val top = pages.sync(AppState.stack.toList(), still)
  val m = pages.move
  if (m != null) LaunchedEffect(m) { pages.run(m, density) }
  SideEffect { pages.bury(holder) }
  // 这个 Box 自己不写 fillMaxSize（里面的页面是满的）：写死了大小，页面里整块换掉时只重画不重排，电脑上的截图测试就是空的
  Box(Modifier.onGloballyPositioned { pages.host = it }) {
    for (e in pages.shown(top)) key(e.id) {
      // 把手往里拖时反过来：真画面跟不上手，垫在最下面，露出来的是另外那页和静态图
      val pk = pages.peek
      val front = m?.front === e || pk != null && if (pk.hand && pk.on && pk.img != null) pk.back === e else pk.front === e
      val how = Modifier.zIndex(if (front) 1f else 0f).then(moved(e, m, pages.peek)).then(if (e.leaving) Gone else Modifier)
      holder.SaveableStateProvider(e.id) {
        CompositionLocalProvider(LocalPage provides e, LocalMoves provides pages) { PageWithNav(e.route, how) }
      }
    }
    pages.under()?.let { Under(it) }
    if (m != null && !m.hold) {
      if (m.flying) Flying(pages, m)
      else if (m.kind == MoveKind.Zoom || m.kind == MoveKind.Black) ScreenCover(pages, m.back, m.vm, m.img, m.ratio) { m.at.value }
    }
    pages.peek?.let { k -> if (k.hand && k.on) ScreenCover(pages, k.back, k.vm, k.img, k.ratio) { k.at } }
  }
}

/** 顶替画面页的那一层：黑底、静态图，和 [Handover] 摆的地方一样，停下来换成真的看不出来 */
@Composable
private fun BoxScope.Under(vm: String) {
  val img = remember(vm) { store.find(vm)?.let { c -> LastFrame.of(c)?.let { it to engine.screenSize(c) } } }
  Canvas(Modifier.matchParentSize()) {
    drawRect(Color.Black)
    img?.let { (b, s) -> cover(b, fitted(s[1].toFloat() / s[0])) }
  }
}

/** 正在离开的那一页：手指按上去没反应，读屏读不到 */
internal val Gone = Modifier.pointerInput(Unit) {
  awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
}.clearAndSetSemantics { }

/**
 * 一页：最下面是静止的光晕（画面页没有，它整屏是虚拟机），中间是内容，三个导航页上面再浮着自己的底栏。
 * 底栏模糊的只是光晕那一层，内容滚动时它不用重算。底栏先量，好告诉内容底下要留多少
 */
@Composable
private fun PageWithNav(r: Route, modifier: Modifier) {
  if (r is Route.Screen) return Box(modifier.fillMaxSize().background(Color.Black)) { RouteHost(r) }
  val isTab = r in AppState.tabs
  Box(modifier.fillMaxSize()) {
    AuroraBack {
      CompositionLocalProvider(LocalAurora provides true) {
        if (!isTab) RouteHost(r)
        else SubcomposeLayout { c ->
          val loose = c.copy(minWidth = 0, minHeight = 0)
          val nav = subcompose("nav") { BottomNav(r, Modifier.navigationBarsPadding()) }.map { it.measure(loose) }
          val high = nav.maxOfOrNull { it.height } ?: 0
          val page = subcompose("page") { CompositionLocalProvider(LocalNavInset provides high.toDp() + Dim.Bottom, LocalPageHeight provides c.maxHeight.toDp()) { RouteHost(r) } }.map { it.measure(c) }
          layout(c.maxWidth, c.maxHeight) {
            page.forEach { it.place(0, 0) }
            nav.forEach { it.place((c.maxWidth - it.width) / 2, c.maxHeight - it.height) }
          }
        }
      }
    }
  }
}

/** 这一页现在该挪到哪。进度只在画的时候读，动的时候不重组、不重新排 */
private fun moved(e: PageEntry, m: Move?, k: Peek?): Modifier {
  if (k != null) return if (e !== k.front || k.hand) Modifier else Modifier.graphicsLayer { if (k.on) pulled(k.p, k.side, 0f) }
  if (m == null) return Modifier
  val front = e === m.front
  return when (m.kind) {
    MoveKind.Push -> if (front) Modifier.graphicsLayer { translationX = (1f - m.at.value) * size.width }.drawBehind {
      // 左边的影子：越靠边越淡
      val w = 32.dp.toPx()
      drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.2f * (1f - m.at.value))), -w, 0f), Offset(-w, 0f), Size(w, size.height))
    } else Modifier.graphicsLayer { translationX = -0.2f * m.at.value * size.width }
    MoveKind.Fade -> if (front) Modifier.graphicsLayer { alpha = m.at.value } else Modifier
    // 还没开始（at 在起点、clock 是 0）时：旧的整页看得见，新的看不见
    MoveKind.Shared -> if (e === m.from) Modifier.graphicsLayer { alpha = 1f - (m.clock.value / Motion.SHARED_OUT).coerceIn(0f, 1f) }
    else Modifier.graphicsLayer { alpha = ((m.clock.value - Motion.SHARED_OUT) / (Motion.SHARED_IN - Motion.SHARED_OUT)).coerceIn(0f, 1f) }
    MoveKind.Slide -> if (front) Modifier.graphicsLayer { pulled(m.pulled, m.side, 1f - m.at.value) } else Modifier
    MoveKind.Zoom, MoveKind.Black -> Modifier
  }
}

/** 返回手势：跟着手挪一点、缩一点、变圆；out 是松手以后推出去走了多少 */
private fun androidx.compose.ui.graphics.GraphicsLayerScope.pulled(p: Float, side: Float, out: Float) {
  val x = side * p * 24.dp.toPx()
  val s = 1f - 0.1f * p
  translationX = x + (side * 1.02f * size.width - x) * out
  scaleX = s + (0.9f - s) * out
  scaleY = scaleX
  shape = RoundedCornerShape(28.dp * (p + (1f - p) * out))
  clip = true
}

/** 飞在最上面的手机图和名字：照新的那页的大小画好，从旧位置长（缩）到新位置 */
@Composable
private fun BoxScope.Flying(pages: PageMoves, m: Move) {
  val a = m.from.phones[m.vm] ?: return
  val b = m.to.phones[m.vm] ?: return
  fun t() = if (m.forward) m.at.value else 1f - m.at.value
  Box(Modifier.zIndex(2f).graphicsLayer {
    val x = pages.rect(a.at)
    val y = pages.rect(b.at)
    if (x == null || y == null || y.width <= 0f) alpha = 0f else fly(x, y, t(), x.width / y.width)
  }) { PhonePicture(b.face, b.width, still = b.still ?: a.still, step = b.step, wall = wallOf(m.vm)) }
  val n = m.from.names[m.vm] ?: return
  val o = m.to.names[m.vm] ?: return
  if (!n.flying || !o.flying) return
  val w = with(LocalDensity.current) { (o.at?.size?.width ?: 0).toDp() }
  Box(Modifier.zIndex(2f).graphicsLayer {
    val x = pages.rect(n.at)
    val y = pages.rect(o.at)
    if (x == null || y == null) alpha = 0f else fly(x, y, t(), n.ts.size.toFloat() / o.ts.size)
  }) { Txt(o.text, o.ts, modifier = Modifier.width(w), maxLines = 3) }
}

private fun androidx.compose.ui.graphics.GraphicsLayerScope.fly(from: Rect, to: Rect, t: Float, scale: Float) {
  transformOrigin = TransformOrigin(0f, 0f)
  translationX = from.left + (to.left - from.left) * t
  translationY = from.top + (to.top - from.top) * t
  scaleX = scale + (1f - scale) * t
  scaleY = scaleX
}

/** 进出画面时盖在最上面的：黑底 + 从手机图屏幕那块长到整屏的静态图；没有图就只有黑底。画完把图交给画面页盖着，等真画面接上 */
@Composable
private fun BoxScope.ScreenCover(pages: PageMoves, back: PageEntry, vm: String, img: ImageBitmap?, ratio: Float, at: () -> Float) {
  val path = remember { Path() }
  Canvas(Modifier.zIndex(2f).fillMaxSize()) {
    val t = at()
    drawRect(Color.Black, alpha = t.coerceIn(0f, 1f))
    if (img == null) return@Canvas
    val r = pages.rect(back.phones[vm]?.at) ?: return@Canvas
    val u = r.width * PHONE_PAD
    val small = Rect(r.left + u, r.top + u, r.right - u, r.bottom - u)
    val full = fitted(ratio)
    val now = Rect(mix(small.left, full.left, t), mix(small.top, full.top, t), mix(small.right, full.right, t), mix(small.bottom, full.bottom, t))
    path.rewind()
    path.addRoundRect(RoundRect(now, CornerRadius(r.width * PHONE_INNER * (1f - t))))
    clipPath(path) { cover(img, now) }
  }
}

private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
