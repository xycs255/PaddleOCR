package com.xycs.vmbench;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

/** 「图片代替」相机用的那张：用户选的缩小一份放在这台自己的目录里；没选就是一张测试画面 */
final class CamPicture {
  /** 长边最多这么大：给虚拟机的画面最大就是 1280×960 */
  static final int MAX = 1280;

  private CamPicture() {}

  static File file(File vmDir) {
    return new File(vmDir, "camera.jpg");
  }

  /** 把用户选的图片缩小、摆正，存进这台的目录（后台线程里调）。成了才换掉原来那张 */
  static void save(Context c, Uri uri, File vmDir) throws IOException {
    Bitmap b;
    try {
      b = decode(c, uri);
    } catch (IOException | RuntimeException | OutOfMemoryError e) {
      throw new IOException("打不开这张图片", e);
    }
    if (b == null) throw new IOException("打不开这张图片");
    File tmp = new File(vmDir, "camera.tmp");
    boolean ok = false;
    try (FileOutputStream o = new FileOutputStream(tmp)) {
      Bitmap flat = Bitmap.createBitmap(b.getWidth(), b.getHeight(), Bitmap.Config.ARGB_8888);  // 透明的地方变白，不是黑
      Canvas k = new Canvas(flat);
      k.drawColor(Color.WHITE);
      k.drawBitmap(b, 0, 0, null);
      ok = flat.compress(Bitmap.CompressFormat.JPEG, 92, o);
    } finally {
      if (!ok) tmp.delete();
    }
    if (!ok || !tmp.renameTo(file(vmDir))) {
      tmp.delete();
      throw new IOException("图片存不进去");
    }
  }

  private static Bitmap decode(Context c, Uri uri) throws IOException {
    if (Build.VERSION.SDK_INT >= 28) {
      return ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.getContentResolver(), uri), (d, info, src) -> {
        d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        int w = info.getSize().getWidth(), h = info.getSize().getHeight();
        double s = Math.min(1, (double) MAX / Math.max(w, h));
        d.setTargetSize(even(w * s), even(h * s));
      });
    }
    BitmapFactory.Options o = new BitmapFactory.Options();
    o.inJustDecodeBounds = true;
    try (InputStream in = c.getContentResolver().openInputStream(uri)) {
      BitmapFactory.decodeStream(in, null, o);
    }
    if (o.outWidth <= 0 || o.outHeight <= 0) return null;
    o.inJustDecodeBounds = false;
    while (Math.max(o.outWidth, o.outHeight) / (Math.max(1, o.inSampleSize) * 2) >= MAX) o.inSampleSize = Math.max(1, o.inSampleSize) * 2;
    Bitmap b;
    try (InputStream in = c.getContentResolver().openInputStream(uri)) {
      b = BitmapFactory.decodeStream(in, null, o);
    }
    if (b == null) return null;
    int turn = 0;
    if (Build.VERSION.SDK_INT >= 24) {
      try (InputStream in = c.getContentResolver().openInputStream(uri)) {
        int x = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0);
        turn = x == ExifInterface.ORIENTATION_ROTATE_90 ? 90 : x == ExifInterface.ORIENTATION_ROTATE_180 ? 180 : x == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
      } catch (IOException ignored) {  // 不是照片，没有方向
      }
    }
    float s = Math.min(1f, (float) MAX / Math.max(b.getWidth(), b.getHeight()));
    Matrix m = new Matrix();
    m.postScale(s, s);
    m.postRotate(turn);
    return Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
  }

  private static int even(double v) {
    return Math.max(2, (int) Math.round(v / 2) * 2);
  }

  private static Bitmap read(File f) {
    try {
      return f.isFile() ? BitmapFactory.decodeFile(f.getPath()) : null;
    } catch (OutOfMemoryError e) {
      return null;
    }
  }

  /** 这台选的图片；没选、或者读不出来就是测试画面 */
  static CamHub.Pic load(File vmDir) {
    final Bitmap b = read(file(vmDir));
    if (b == null || b.getWidth() < 2 || b.getHeight() < 2) return test();
    int w = b.getWidth() & ~1, h = b.getHeight() & ~1;
    int[] row = new int[w];
    return fill(w, h, (y, out) -> {
      b.getPixels(row, 0, w, 0, y, w, 1);
      System.arraycopy(row, 0, out, 0, w);
    });
  }

  private static final int[] BARS = {0xffffff, 0xffff00, 0x00ffff, 0x00ff00, 0xff00ff, 0xff0000, 0x0000ff, 0x202020};

  /** 测试画面，竖着看是正的：八条彩条，下面三分之一从黑到白，上面有个朝上的白三角 */
  static CamHub.Pic test() {
    int w = 720, h = 960;
    return fill(w, h, (y, out) -> {
      for (int x = 0; x < w; x++) {
        int g = x * 255 / (w - 1);
        out[x] = y >= h * 2 / 3 ? g * 0x010101 : BARS[x * 8 / w];
        int dy = y - 60, dx = Math.abs(x - w / 2);
        if (dy >= 0 && dy < 160 && dx < dy * 2 / 3 + 8) out[x] = dy < 152 && dx < dy * 2 / 3 ? 0xffffff : 0;
      }
    });
  }

  private interface Rows {
    void get(int y, int[] out);
  }

  /** 转成 YUV 4:2:0（全范围 BT.601，和手机相机一样），颜色取四个点的平均 */
  private static CamHub.Pic fill(int w, int h, Rows rows) {
    CamHub.Pic p = new CamHub.Pic();
    p.w = p.yStride = w;
    p.h = h;
    p.uvStride = w / 2;
    p.uvStep = 1;
    p.fit = true;
    byte[] yy = new byte[w * h], uu = new byte[w * h / 4], vv = new byte[w * h / 4];
    int[] a = new int[w], b = new int[w];
    for (int y = 0; y < h; y += 2) {
      rows.get(y, a);
      rows.get(y + 1, b);
      for (int x = 0; x < w; x++) {
        yy[y * w + x] = luma(a[x]);
        yy[(y + 1) * w + x] = luma(b[x]);
      }
      for (int x = 0; x < w; x += 2) {
        int r = 0, g = 0, l = 0;
        for (int i = 0; i < 4; i++) {
          int c = (i < 2 ? a : b)[x + (i & 1)];
          r += c >> 16 & 255;
          g += c >> 8 & 255;
          l += c & 255;
        }
        int at = y / 2 * (w / 2) + x / 2;
        uu[at] = chroma(-43 * r - 85 * g + 128 * l);
        vv[at] = chroma(128 * r - 107 * g - 21 * l);
      }
    }
    p.y = direct(yy);
    p.u = direct(uu);
    p.v = direct(vv);
    return p;
  }

  private static byte luma(int c) {
    return (byte) ((77 * (c >> 16 & 255) + 150 * (c >> 8 & 255) + 29 * (c & 255) + 128) >> 8);
  }

  private static byte chroma(int sum4x256) {
    return (byte) Math.max(0, Math.min(255, 128 + (sum4x256 + 512 >> 10)));
  }

  private static ByteBuffer direct(byte[] b) {
    ByteBuffer d = ByteBuffer.allocateDirect(b.length);
    d.put(b);
    return d;
  }
}
