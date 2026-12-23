package com.xycs.vmbench;

import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

/** 把异常变成给人看的中文原因：系统给的多半是英文原文，看不出该怎么办。认不出的保留原文。 */
final class FriendlyError {
  private FriendlyError() {}

  static String of(Throwable e) {
    if (e instanceof OutOfMemoryError) return "手机给 App 的内存不够";
    for (Throwable t = e; t != null; t = t.getCause()) {
      String m = t.getMessage();
      if (m != null && (m.contains("ENOSPC") || m.contains("No space left"))) return "手机空间不够";
      if (t instanceof UnknownHostException) return "连不上下载服务器，检查手机网络";
      if (t instanceof SocketTimeoutException) return "网络太慢或断了";
      if (t instanceof javax.net.ssl.SSLException) return "和下载服务器的加密连接没建成，换个网络试试（有的公共 Wi-Fi 要先登录）";
      if (t instanceof java.net.SocketException) return "网络断了";
      // Os / IO 的英文原文：只认几种常见的，其余原样
      if (m != null && m.contains("EACCES")) return "系统不让读写这个文件";
      if (m != null && m.contains("EIO")) return "读写出错（EIO），文件或存储可能坏了";
      if (t.getCause() == t) break;
    }
    if (e instanceof java.io.EOFException && (e.getMessage() == null || e.getMessage().isEmpty())) return "文件不完整，提前结束了";
    return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
  }
}
