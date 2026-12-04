package com.xycs.vmbench;

import android.content.Context;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

/**
 * 虚拟机的屏幕：按客户机画面的宽高比摆放的 SurfaceView。surface 交给 gfxstream 渲染器
 * （{@link VmGfx#setSurface}），客户机 SurfaceFlinger 每 post 一帧，渲染器就用手机 GPU 直接画上来。
 */
final class VmScreen extends SurfaceView implements SurfaceHolder.Callback {
  private final int guestWidth, guestHeight;

  VmScreen(Context context, int guestWidth, int guestHeight) {
    super(context);
    this.guestWidth = guestWidth;
    this.guestHeight = guestHeight;
    getHolder().addCallback(this);
  }

  @Override
  protected void onMeasure(int widthSpec, int heightSpec) {
    int w = MeasureSpec.getSize(widthSpec), h = MeasureSpec.getSize(heightSpec);
    // 放得下的最大尺寸，保持客户机的宽高比
    if ((long) w * guestHeight > (long) h * guestWidth) w = (int) ((long) h * guestWidth / guestHeight);
    else h = (int) ((long) w * guestHeight / guestWidth);
    setMeasuredDimension(w, h);
  }

  @Override
  public void surfaceCreated(SurfaceHolder holder) {}

  @Override
  public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    VmGfx.setSurface(holder.getSurface(), width, height);
  }

  @Override
  public void surfaceDestroyed(SurfaceHolder holder) {
    // 返回之前渲染器必须已经放开这个 surface
    VmGfx.setSurface(null, 0, 0);
  }
}
