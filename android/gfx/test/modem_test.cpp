// 虚拟基带的应答（modem_at.cpp）。命令照安卓 13、14 模拟器 vendor 里 rild 实际发的（反汇编里的字符串），一条条看答得对不对。
// 由 check-gfx.sh 运行，不要渲染器。
#include "../modem_at.h"

#include <stdio.h>
#include <string.h>

#include <vector>

static int gFail = 0, gPass = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (c) gPass++;                                                         \
        else { gFail++; fprintf(stderr, "失败 %s:%d  %s\n", __FILE__, __LINE__, #c); } \
    } while (0)

static const char IMEI[] = "001001001234563";  // 001 是测试用的号段

static std::string say(ModemAt& m, const std::string& s) { return m.feed(s.data(), s.size()); }
// 照 rild 的 readChannel：去掉前面的 \r\n，按 \r 分行；最后一行要是结束的那种
struct Reply { std::vector<std::string> mid; std::string end; };
static Reply ask(ModemAt& m, const std::string& cmd) {
    Reply r;
    const std::string s = say(m, cmd + "\r");
    for (size_t at = 0; (at = s.find_first_not_of("\r\n", at)) != std::string::npos;) {
        size_t to = s.find('\r', at);
        if (to == std::string::npos) { r.end = "没有行尾"; break; }
        if (!r.end.empty()) r.mid.push_back(r.end);
        r.end = s.substr(at, to - at);
        at = to;
    }
    return r;
}
static bool is(const Reply& r, const std::string& end, const std::vector<std::string>& mid = {}) {
    if (r.end == end && r.mid == mid) return true;
    fprintf(stderr, "得到：");
    for (auto& s : r.mid) fprintf(stderr, "%s | ", s.c_str());
    fprintf(stderr, "%s\n", r.end.c_str());
    return false;
}

int main() {
    CHECK(ModemAt::imeiOk(IMEI));
    for (const char* bad : {"", "001001001234564", "000000000000000", "00100100123456", "0010010012345630", "00100100123456a", " 01001001234563"})
        CHECK(!ModemAt::imeiOk(bad));
    CHECK(!ModemAt::imeiOk(nullptr));

    ModemAt m(IMEI);
    CHECK(say(m, "ATE0Q0V1\r") == "\r\nOK\r\n");  // 逐字节看一次，下面只看行
    // 起来时的那一串，每条都要 OK，不然它会当成基带坏了
    for (const char* c : {"ATS0=0", "AT+CMEE=1", "AT+CREG=2", "AT+CREG=1", "AT+CGREG=1", "AT+CEREG=1", "AT+CCWA=1", "AT+CMOD=0", "AT+CMUT=0", "AT+CSSN=0,1",
                          "AT+COLP=0", "AT+CSCS=\"HEX\"", "AT+CUSD=1", "AT+CGEREP=1,0", "AT+CMGF=0", "AT", "at+cmee=1"})
        CHECK(is(ask(m, c), "OK"));
    CHECK(m.unknown == 0 && m.answered == 18);
    CHECK(is(ask(m, "AT+CGSN"), "OK", {IMEI}));
    CHECK(is(ask(m, "AT+CPIN?"), "+CME ERROR: 10"));  // 它看到这一条就认定没有卡，不再每秒问一次
    CHECK(is(ask(m, "AT+CFUN?"), "OK", {"+CFUN: 0"}) && is(ask(m, "AT+CFUN=1"), "OK") && is(ask(m, "AT+CFUN?"), "OK", {"+CFUN: 1"}));
    CHECK(is(ask(m, "AT+CFUN=0"), "OK") && is(ask(m, "AT+CFUN?"), "OK", {"+CFUN: 0"}) && is(ask(m, "AT+CFUN=9"), "+CME ERROR: 4"));
    CHECK(is(ask(m, "AT+CREG?"), "OK", {"+CREG: 1,0"}) && is(ask(m, "AT+CREG=2"), "OK") && is(ask(m, "AT+CREG?"), "OK", {"+CREG: 2,0"}));
    CHECK(is(ask(m, "AT+CGREG?"), "OK", {"+CGREG: 1,0"}) && is(ask(m, "AT+CEREG?"), "OK", {"+CEREG: 1,0"}));
    CHECK(is(ask(m, "AT+COPS=3,0;+COPS?;+COPS=3,1;+COPS?;+COPS=3,2;+COPS?"), "OK", {"+COPS: 0", "+COPS: 0", "+COPS: 0"}));
    CHECK(is(ask(m, "AT+CLCC"), "OK") && is(ask(m, "AT+CGACT?"), "OK") && is(ask(m, "AT+CGDCONT?"), "OK"));
    const Reply csq = ask(m, "AT+CSQ");
    int fields = 1;
    for (char c : csq.mid.empty() ? "" : csq.mid[0]) fields += c == ',';
    CHECK(csq.end == "OK" && csq.mid.size() == 1 && csq.mid[0].rfind("+CSQ: 99,99,", 0) == 0 && fields == 22);
    // 打不了电话、发不了短信、没有卡；也不能回「> 」，它会接着发正文再等
    for (const char* c : {"ATD10086;", "ATA", "AT+CHLD=1"}) CHECK(is(ask(m, c), "ERROR"));
    const unsigned before = m.unknown;
    for (const char* c : {"AT+CIMI", "AT+CICCID", "AT+CMGS=22", "AT+CMGW=22,1", "AT+CTEC?", "AT+CTEC=?", "AT+WNAM", "AT+CRSM=176,28589,0,0,10", "AT+CSIM=10,\"A0\"", "AT+CGDATA=\"PPP\"",
                          "AT+XYZ", "AT+", "AT+=1", "AT?", "AT%A"})
        CHECK(is(ask(m, c), "+CME ERROR: 4"));
    CHECK(m.unknown == before + 15);
    CHECK(is(ask(m, "AT+COPS?;+XYZ;+COPS?"), "+CME ERROR: 4", {"+COPS: 0"}));  // 出错就停
    CHECK(is(ask(m, "AT+CUSD=1,\"a;b\",15"), "OK"));
    CHECK(say(m, "0011000b91\x1a") == "" && is(ask(m, "AT"), "OK"));  // 短信正文

    // 不是命令的不理；半句、一次好几句、\r\n 结尾
    CHECK(say(m, "\r\n\r\r\nhello\r") == "" && say(m, "A") == "" && say(m, "T+CG") == "" && say(m, "SN") == "");
    CHECK(say(m, "\r\nAT\r") == std::string("\r\n") + IMEI + "\r\n\r\nOK\r\n\r\nOK\r\n");
    std::string all = "ATE0Q0V1\rAT+CGSN\rAT+CREG?\r", whole, bytes;
    ModemAt a(IMEI), b(IMEI);
    whole = say(a, all);
    for (char c : all) bytes += say(b, std::string(1, c));
    CHECK(whole == bytes && whole.size() > 40);
    // 太长的一句：丢掉，答一次错误，下一句照常；不会一直攒
    std::string big = "AT+CMGS=" + std::string(1 << 20, 'x');
    CHECK(say(m, big) == "" && say(m, big + "\r") == "\r\nERROR\r\n" && is(ask(m, "AT"), "OK"));
    CHECK(is(ask(m, "AT+CMEE=" + std::string(2000, '1')), "OK"));
    // 任意字节
    ModemAt j(IMEI);
    unsigned x = 1;
    std::string junk;
    for (int i = 0; i < 300000; i++) x = x * 1103515245 + 12345, junk += (x >> 16) % 5 ? "AT+CGSNCREG=?;\"\r\n1D"[(x >> 20) % 20] : (char)(x >> 24);
    say(j, junk + "\r");
    CHECK(is(ask(j, "AT+CGSN"), "OK", {IMEI}));

    ModemAt off("");  // 没打开：什么也不答
    CHECK(say(off, "ATE0Q0V1\rAT+CGSN\r") == "" && off.answered == 0);
    fprintf(stderr, "modem_test：%d 项通过，%d 项失败\n", gPass, gFail);
    return gFail ? 1 : 0;
}
