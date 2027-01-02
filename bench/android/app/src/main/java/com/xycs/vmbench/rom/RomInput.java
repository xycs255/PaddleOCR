package com.xycs.vmbench.rom;

import java.nio.channels.FileChannel;

/** 用户选的一个文件。通道由给的人关 */
public final class RomInput {
  final String name;
  final FileChannel ch;

  public RomInput(String name, FileChannel ch) {
    this.name = name == null ? "" : name;
    this.ch = ch;
  }
}
