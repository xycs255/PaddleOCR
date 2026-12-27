package com.xycs.vmbench;

import org.junit.Before;

/** 「厂商系统：跟上实际的刷新率」关着：和 v166 一样。带 adopt 的那几个自己打开，在这里等于多跑一遍 */
public class GuestRefreshOldWayTest extends GuestRefreshTest {
  @Before public void off() {
    adopt = false;
  }
}
