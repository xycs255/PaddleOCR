package com.xycs.vmclip;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

/** 读谷歌服务框架给这台发的设备编号（登记未认证设备时要填的那个，十进制）。参数是 gservices.db 的拷贝，不碰原来那份。没有就什么都不写，退出码 3 */
public final class Gsf {
  private Gsf() {}

  /** 没有、不是一个编号返回 null */
  static String read(String path) {
    try (SQLiteDatabase d = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
        Cursor c = d.rawQuery("SELECT value FROM main WHERE name = 'android_id'", null)) {
      String s = c.moveToFirst() ? c.getString(0) : null;
      return s != null && s.matches("[1-9]\\d{5,19}") ? s : null;
    }
  }

  public static void main(String[] args) {
    int rc = 1;
    try {
      String s = read(args[0]);
      if (s != null) System.out.println("gsf=" + s);
      rc = s != null ? 0 : 3;
    } catch (Throwable e) {
      System.err.println((e.getClass().getSimpleName() + " " + e.getMessage()).replace('\n', ' '));
    }
    System.out.flush();
    System.err.flush();
    System.exit(rc);
  }
}
