package com.xycs.vmbench;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * 往手机相册里存图片 / 视频（MediaStore，安卓 10 起不用存储权限）。先建一个「还没写完」的条目，写完才公开；
 * 中途失败就删掉，相册里不会留下打不开的空条目。
 */
final class MediaOut {
  private MediaOut() {}

  interface Write {
    void to(OutputStream o) throws IOException;
  }

  /** 新建条目（别的 App 暂时看不见） */
  static Uri create(ContentResolver cr, Uri collection, String name, String mime, String dir) throws IOException {
    ContentValues v = new ContentValues();
    v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
    v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
    v.put(MediaStore.MediaColumns.RELATIVE_PATH, dir);
    v.put(MediaStore.MediaColumns.IS_PENDING, 1);
    Uri u;
    try {
      u = cr.insert(collection, v);
    } catch (RuntimeException e) {  // 空间满、媒体库没好时各家抛的不一样
      throw new IOException("相册不让写（" + e.getMessage() + "）");
    }
    if (u == null) throw new IOException("相册不让写");
    return u;
  }

  /** 写完了，公开 */
  static void publish(ContentResolver cr, Uri u) throws IOException {
    ContentValues v = new ContentValues();
    v.put(MediaStore.MediaColumns.IS_PENDING, 0);
    try {
      cr.update(u, v, null, null);
    } catch (RuntimeException e) {
      throw new IOException("相册不让写（" + e.getMessage() + "）");
    }
  }

  static void drop(ContentResolver cr, Uri u) {
    try {
      if (u != null) cr.delete(u, null, null);
    } catch (RuntimeException ignored) {
    }
  }

  /** 建条目、写、公开；任何一步失败都把条目删掉再抛 */
  static Uri save(ContentResolver cr, Uri collection, String name, String mime, String dir, Write w) throws IOException {
    Uri u = create(cr, collection, name, mime, dir);
    boolean ok = false;
    try {
      OutputStream raw = cr.openOutputStream(u);
      if (raw == null) throw new IOException("相册不让写");
      try (OutputStream o = new BufferedOutputStream(raw, 1 << 16)) {
        w.to(o);
      }
      publish(cr, u);
      ok = true;
      return u;
    } finally {
      if (!ok) drop(cr, u);
    }
  }
}
