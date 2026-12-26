// 虚拟基带（v161）：虚拟机自带的 rild 用 vsock 5001 说 AT 命令，这里答。没有 SIM 卡、没有信号、打不了电话，只有一个 IMEI。
// 不碰 Android 和渲染器，单测 test/modem_test.cpp。
#pragma once

#include <stddef.h>

#include <map>
#include <string>

class ModemAt {
  public:
    // 空的 = 没有打开：收下来，什么也不答
    explicit ModemAt(std::string imei) : mImei(std::move(imei)) {}
    // 虚拟机发来一段（可能是半句，也可能好几句连着），返回要送回去的
    std::string feed(const char* data, size_t len);

    // 15 位数字，最后一位是校验位，不能全是 0
    static bool imeiOk(const char* s);

    unsigned answered = 0, unknown = 0;  // 答了几条、其中不认识几条

  private:
    std::string line(std::string s);
    // 一条命令（没有前面的 AT）。中间的结果接在 out 后面，返回最后那一行
    const char* one(const std::string& c, std::string& out);

    const std::string mImei;
    std::string mLine;
    bool mLong = false;  // 这一行太长，丢到行尾
    std::map<std::string, int> mReg;  // CREG、CGREG、CEREG 设的值，问的时候要一起答
    int mFun = 0;  // 射频开关：rild 起来时是关的，系统再来打开
};
