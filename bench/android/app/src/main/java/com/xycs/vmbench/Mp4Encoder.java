package com.xycs.vmbench;

import android.content.ContentResolver;
import android.content.Context;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.MediaStore;
import android.view.Surface;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 录屏的编码器：手机自带的 H.264 硬件编码，写进相册 Movies/虚拟安卓 的 mp4。只有画面，不碰麦克风（也没有那个权限） */
final class Mp4Encoder implements VmRecorder.Encoder {
  private static final String DIR = "Movies/虚拟安卓";
  /** 给手机留的空间；mp4 用 32 位偏移，再大就写不下了 */
  private static final long KEEP_FREE = 300L << 20, MAX_FILE = 3900L << 20;

  private final ContentResolver cr;
  private final String name;
  private Uri uri;
  private ParcelFileDescriptor fd;
  private MediaRecorder rec;
  private Surface surface;

  @SuppressWarnings("deprecation")  // 不带 Context 的构造：安卓 11 及以下只有它
  Mp4Encoder(Context c, int w, int h, int bitrate, VmRecorder.Trouble trouble) throws Exception {
    if (Build.VERSION.SDK_INT < 29) throw new IOException("安卓 10 以下没有往相册存的权限");
    long room = roomFor();
    if (room <= 0) throw new IOException("手机空间不够");
    cr = c.getContentResolver();
    name = "vm-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".mp4";
    uri = MediaOut.create(cr, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, name, "video/mp4", DIR);
    boolean ok = false;
    try {
      fd = cr.openFileDescriptor(uri, "rw");
      if (fd == null) throw new IOException("相册不让写");
      rec = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(c) : new MediaRecorder();
      rec.setVideoSource(MediaRecorder.VideoSource.SURFACE);
      rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
      rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
      rec.setVideoSize(w, h);
      rec.setVideoFrameRate(60);
      rec.setVideoEncodingBitRate(bitrate);
      rec.setMaxFileSize(room);
      rec.setOutputFile(fd.getFileDescriptor());
      rec.setOnErrorListener((r, what, extra) -> trouble.on("编码器出错（" + what + "）"));
      rec.setOnInfoListener((r, what, extra) -> {
        if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) trouble.on("文件太大或手机空间快满了");
      });
      rec.prepare();
      surface = rec.getSurface();
      ok = true;
    } finally {
      if (!ok) close(false);
    }
  }

  /** 这个文件最多能写多大；空间太小返回 0 */
  private static long roomFor() {
    try {
      long free = new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
      return Math.max(0, Math.min(MAX_FILE, free - KEEP_FREE));
    } catch (RuntimeException e) {
      return MAX_FILE;
    }
  }

  @Override
  public Surface surface() {
    return surface;
  }

  @Override
  public void start() {
    rec.start();
  }

  @Override
  public void finish() {
    rec.stop();
  }

  @Override
  public String close(boolean keep) throws IOException {
    if (surface != null) surface.release();
    if (rec != null) rec.release();
    try {
      if (fd != null) fd.close();
    } catch (IOException ignored) {
    }
    if (!keep) {
      MediaOut.drop(cr, uri);
      return null;
    }
    MediaOut.publish(cr, uri);
    return DIR + "/" + name;
  }
}
