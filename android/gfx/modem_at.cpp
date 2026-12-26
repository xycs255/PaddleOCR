#include "modem_at.h"

#include <string.h>
#include <strings.h>

#include <utility>

// rild 是 vendor 里的 reference-ril 那一系（安卓 13、14 的 libcuttlefish-ril-2.so）。它一条一条地问，没有等待的时限：
// 每条都要有结尾的一行，不认识的也要答错误，不然它就停在那里；反过来，答了它就只问一遍，不会来回转。
// 这边从不主动说话。
namespace {

constexpr size_t kLineMax = 2048;
constexpr char kOk[] = "OK", kError[] = "ERROR";
constexpr char kNoSim[] = "+CME ERROR: 10";        // 没有插 SIM 卡
constexpr char kNotSupported[] = "+CME ERROR: 4";  // 不支持

// 「没有」的写法见安卓的 ril.h：信号强度 99，别的是 INT_MAX。
// 次序：GSM 2 个，CDMA、EVDO 5 个，LTE 6 个，TD-SCDMA 1 个，WCDMA 2 个，NR 6 个。少于 12 个它当成出错
#define NONE "2147483647"
constexpr char kNoSignal[] =
    "+CSQ: 99,99," NONE "," NONE "," NONE "," NONE "," NONE ",99," NONE "," NONE "," NONE "," NONE "," NONE "," NONE
    ",99,99," NONE "," NONE "," NONE "," NONE "," NONE "," NONE;
#undef NONE

// 开头那一串设置：记不记都没有区别，说好就行
constexpr const char* kSettings[] = {"CMEE", "CCWA", "CMOD", "CMUT", "CSSN",  "COLP", "CSCS", "CUSD",  "CGEREP",
                                     "CMGF", "CNMI", "CSMS", "CLIP", "CLIR",  "CRC",  "CTZR", "CTZU",  "CGAUTO",
                                     "CREG", "CGREG", "CEREG", "COPS", "CGATT"};

void add(std::string& out, const std::string& s) { out += "\r\n" + s + "\r\n"; }

}  // namespace

bool ModemAt::imeiOk(const char* s) {
    if (!s || strlen(s) != 15) return false;
    int sum = 0, any = 0;
    for (int i = 0; i < 15; i++) {
        if (s[i] < '0' || s[i] > '9') return false;
        int d = s[i] - '0';
        any |= d;
        if (i & 1 && (d *= 2) > 9) d -= 9;
        sum += d;
    }
    return any && sum % 10 == 0;
}

std::string ModemAt::feed(const char* data, size_t len) {
    std::string out;
    if (mImei.empty()) return out;
    for (size_t i = 0; i < len; i++) {
        const char c = data[i];
        if (c == '\r') {
            if (std::exchange(mLong, false)) {
                add(out, kError);
                answered++, unknown++;
            } else {
                out += line(std::move(mLine));
            }
            mLine.clear();
        } else if (c == 0x1a) {  // 短信的正文，不要；命令那时已经答过错误了
            mLine.clear();
            mLong = false;
        } else if (c != '\n' && !mLong) {
            mLine += c;
            if (mLine.size() > kLineMax) mLine.clear(), mLong = true;
        }
    }
    return out;
}

std::string ModemAt::line(std::string s) {
    s.erase(0, s.find_first_not_of(' '));
    if (s.size() < 2 || strncasecmp(s.c_str(), "AT", 2)) return "";  // 不是命令：基带也不理
    std::string out;
    const char* end = kOk;
    answered++;
    // 「AT+COPS=3,0;+COPS?;…」：用分号连着的几条，出错就停。引号里的分号不算，拨号的分号也不算
    const bool dial = s.size() > 2 && (s[2] == 'D' || s[2] == 'd');
    for (size_t at = 2; at < s.size() && end == kOk;) {
        size_t to = at;
        for (bool quoted = false; to < s.size() && (quoted || dial || s[to] != ';'); to++) quoted ^= s[to] == '"';
        end = one(s.substr(at, to - at), out);
        at = to + 1;
    }
    if (end == kNotSupported) unknown++;
    add(out, end);
    return out;
}

const char* ModemAt::one(const std::string& c, std::string& out) {
    if (c.empty()) return kOk;
    if (c[0] != '+') {
        switch (c[0] & ~0x20) {
            case 'D': case 'A': return kError;  // 拨号、接听
            case 'E': case 'Q': case 'V': case 'S': case 'H': case 'Z': return kOk;  // E0Q0V1、S0=0
            default: return kNotSupported;
        }
    }
    const size_t n = c.find_first_of("=?");
    std::string name = c.substr(1, n == std::string::npos ? n : n - 1), arg = n == std::string::npos ? "" : c.substr(n);
    for (char& ch : name)
        if (ch >= 'a' && ch <= 'z') ch &= ~0x20;
    const bool ask = arg == "?", set = arg.size() > 1 && arg[0] == '=' && arg[1] != '?';

    if (name == "CGSN" && arg.empty()) return add(out, mImei), kOk;
    if (name == "CPIN" && ask) return kNoSim;
    if (name == "CFUN") {
        if (ask) return add(out, "+CFUN: " + std::to_string(mFun)), kOk;
        if (set && (arg[1] == '0' || arg[1] == '1') && (arg.size() == 2 || arg[2] == ',')) return mFun = arg[1] - '0', kOk;
        return kNotSupported;
    }
    if (name == "CREG" || name == "CGREG" || name == "CEREG") {
        if (ask) return add(out, "+" + name + ": " + std::to_string(mReg[name]) + ",0"), kOk;  // 0 = 没有注册，也没在找
        if (set && arg.size() == 2 && arg[1] >= '0' && arg[1] <= '5') return mReg[name] = arg[1] - '0', kOk;
        return kNotSupported;
    }
    if (name == "CSQ" && arg.empty()) return add(out, kNoSignal), kOk;
    if (name == "COPS" && ask) return add(out, "+COPS: 0"), kOk;  // 没有运营商
    if (name == "CGATT" && ask) return add(out, "+CGATT: 0"), kOk;
    if ((name == "CLCC" && arg.empty()) || ((name == "CGACT" || name == "CGDCONT") && ask)) return kOk;  // 没有通话、没有数据连接
    if (name == "CHLD") return kError;
    if (set)
        for (const char* k : kSettings)
            if (name == k) return kOk;
    return kNotSupported;
}
