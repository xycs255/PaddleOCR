package com.xycs.vmbench.rom;

import java.io.IOException;

/** 检查做不下去的原因。{@link #getMessage} 是一句能直接给用户看的话 */
public final class RomException extends IOException {
  public enum Kind {
    /** 不是手机系统的包，或者里面没有 system */
    NOT_ROM,
    /** 认得，但现在不会读 */
    UNSUPPORTED,
    /** 认得，只是里面压缩着，不能随机读：要先整个解开（{@link RomStage}）再查。不给用户看 */
    UNPACK,
    /** 增量包 */
    INCREMENTAL,
    /** 加密的刷机包 */
    ENCRYPTED,
    /** 包坏了或者不完整 */
    BROKEN,
    /** 大小超过了检查的上限 */
    TOO_BIG,
    /** 这个文件不能随机读（多半在网盘里） */
    NOT_SEEKABLE,
    TIMEOUT,
    CANCELLED
  }

  public final Kind kind;

  RomException(Kind kind, String msg) {
    super(RomReport.plain(msg));  // 里面可能有包里的文件名
    this.kind = kind;
  }

  static RomException broken(String what) {
    return new RomException(Kind.BROKEN, "包里的数据不对（" + what + "），可能没下完整");
  }

  static RomException unsupported(String what) {
    return new RomException(Kind.UNSUPPORTED, what);
  }

  static RomException unpack() {
    return new RomException(Kind.UNPACK, "里面是压缩着的，要先解开");
  }

  static RomException big(String what) {
    return new RomException(Kind.TOO_BIG, what);
  }

  /** 整个检查都要停下来的，不是某一处读不了 */
  boolean stops() {
    return kind == Kind.CANCELLED || kind == Kind.TIMEOUT;
  }
}
