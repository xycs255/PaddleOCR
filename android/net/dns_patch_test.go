package dns

import (
	"bytes"
	"context"
	"errors"
	"net"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/miekg/dns"
	log "github.com/sirupsen/logrus"
)

type fakeSystem struct {
	upstreamResolver
	wait time.Duration
	ips  []net.IPAddr
	err  error
	n    atomic.Int32
}

func (f *fakeSystem) LookupIPAddr(ctx context.Context, host string) ([]net.IPAddr, error) {
	f.n.Add(1)
	time.Sleep(f.wait) // 真的 getaddrinfo 也不理会取消
	return f.ips, f.err
}

func ip(s string) []net.IPAddr { return []net.IPAddr{{IP: net.ParseIP(s)}} }

func vmTestResolver(sys *fakeSystem, servers []string, direct func(string) ([]net.IPAddr, error)) *vmResolver {
	r := newVmResolver(sys)
	r.hedge, r.total, r.tellWait = 60*time.Millisecond, 600*time.Millisecond, time.Hour
	r.network = func() vmNet {
		if servers == nil {
			return vmNet{why: "没有拿到"}
		}
		return vmNet{servers: servers}
	}
	r.query = func(_ context.Context, server, _ string) ([]net.IPAddr, error) { return direct(server) }
	return r
}

func TestVmnetDNSPaths(t *testing.T) {
	var logs bytes.Buffer
	log.SetOutput(&logs)
	defer log.SetOutput(os.Stderr)
	one := []string{"192.0.2.1:53"}
	fail := &net.DNSError{Err: "No address associated with hostname", Name: "secret.example."}
	dirOK := func(string) ([]net.IPAddr, error) { return ip("203.0.113.9"), nil }
	never := func(string) ([]net.IPAddr, error) { t.Error("不该直接问"); return nil, errors.New("x") }
	for _, c := range []struct {
		name     string
		sys      *fakeSystem
		servers  []string
		direct   func(string) ([]net.IPAddr, error)
		want     string // 空 = 应该失败
		notFound bool
		log      string
	}{
		{"系统正常就不问别人", &fakeSystem{ips: ip("198.51.100.1")}, one, never, "198.51.100.1", false, "手机系统的解析器正常"},
		{"系统失败换另一条路", &fakeSystem{err: fail}, one, dirOK, "203.0.113.9", false, "改问手机网络的 DNS 服务器"},
		{"系统说没有也再问一次", &fakeSystem{err: vmNotFound("a")}, one, dirOK, "203.0.113.9", false, "改问"},
		{"系统卡住不等它", &fakeSystem{wait: 3 * time.Second}, one, dirOK, "203.0.113.9", false, "改问"},
		{"系统慢但比直接问快", &fakeSystem{wait: 100 * time.Millisecond, ips: ip("198.51.100.2")}, one,
			func(string) ([]net.IPAddr, error) { time.Sleep(300 * time.Millisecond); return ip("203.0.113.9"), nil }, "198.51.100.2", false, "正常"},
		{"系统只给 IPv6，另一条路有 IPv4", &fakeSystem{ips: ip("2001:db8::1")}, one, dirOK, "203.0.113.9", false, "只给了 IPv6"},
		{"真的只有 IPv6", &fakeSystem{ips: ip("2001:db8::1")}, one, func(string) ([]net.IPAddr, error) { return ip("2001:db8::1"), nil }, "2001:db8::1", false, "手机系统的解析器正常"},
		{"没有服务器可问", &fakeSystem{err: fail}, nil, never, "", false, "没有拿到"},
		{"没有服务器，系统只会说没有", &fakeSystem{err: vmNotFound("a")}, nil, never, "", true, "没有拿到"},
		{"系统卡住，另一条路说没有", &fakeSystem{wait: 3 * time.Second}, one, func(string) ([]net.IPAddr, error) { return nil, vmNotFound("a") }, "", true, "没答"},
		{"系统说没有、有一个服务器坏了也要快", &fakeSystem{err: vmNotFound("a")}, []string{"bad", "none"}, func(s string) ([]net.IPAddr, error) {
			if s == "bad" {
				time.Sleep(3 * time.Second)
			}
			return nil, vmNotFound("a")
		}, "", true, "no such host"},
		{"真的没有这个名字", &fakeSystem{err: vmNotFound("a")}, one, func(string) ([]net.IPAddr, error) { return nil, vmNotFound("a") }, "", true, "no such host"},
		{"两边说的不一样，不能说没有", &fakeSystem{err: vmNotFound("a")}, one, func(string) ([]net.IPAddr, error) { return nil, errors.New("timeout") }, "", false, "查不了"},
		{"都卡住也要按时答", &fakeSystem{wait: 3 * time.Second}, one, func(string) ([]net.IPAddr, error) {
			time.Sleep(200 * time.Millisecond)
			return nil, errors.New("timeout")
		}, "", false, "查不了"},
		{"一个服务器坏了用另一个", &fakeSystem{err: fail}, []string{"bad", "good"}, func(s string) ([]net.IPAddr, error) {
			if s == "bad" {
				return nil, errors.New("REFUSED")
			}
			time.Sleep(20 * time.Millisecond)
			return ip("203.0.113.8"), nil
		}, "203.0.113.8", false, "改问"},
	} {
		logs.Reset()
		r := vmTestResolver(c.sys, c.servers, c.direct)
		start := time.Now()
		ips, err := r.LookupIPAddr(context.TODO(), "secret.example.")
		if d := time.Since(start); d > 900*time.Millisecond {
			t.Errorf("%s：用了 %v", c.name, d)
		}
		if c.want == "" {
			if err == nil || vmIsNotFound(err) != c.notFound {
				t.Errorf("%s：%v %v", c.name, ips, err)
			}
		} else if err != nil || len(ips) != 1 || ips[0].String() != c.want {
			t.Errorf("%s：%v %v", c.name, ips, err)
		}
		if c.log == "" && logs.Len() > 0 || !strings.Contains(logs.String(), c.log) {
			t.Errorf("%s：日志 %q", c.name, logs.String())
		}
		if strings.Contains(logs.String(), "secret") {
			t.Errorf("%s：日志里有域名", c.name)
		}
	}
}

// 同一个名字的几个请求只查一次；状态没变不重复写日志
func TestVmnetDNSShares(t *testing.T) {
	var logs bytes.Buffer
	log.SetOutput(&logs)
	defer log.SetOutput(os.Stderr)
	sys := &fakeSystem{wait: 30 * time.Millisecond, ips: ip("198.51.100.1")}
	r := vmTestResolver(sys, nil, nil)
	done := make(chan error, 20)
	for range 20 {
		go func() { _, err := r.LookupIPAddr(context.TODO(), "A.example."); done <- err }()
	}
	for range 20 {
		if err := <-done; err != nil {
			t.Fatal(err)
		}
	}
	if n := sys.n.Load(); n > 2 {
		t.Errorf("查了 %d 次", n)
	}
	_, _ = r.LookupIPAddr(context.TODO(), "b.example.")
	if n := strings.Count(logs.String(), "DNS："); n != 1 {
		t.Errorf("日志 %d 行：%s", n, logs.String())
	}
}

// 系统解析器卡住时：同一个名字反复查也只占一条线程，很多名字有上限；到时间都要有答复
func TestVmnetDNSStuck(t *testing.T) {
	log.SetOutput(&bytes.Buffer{})
	defer log.SetOutput(os.Stderr)
	sys := &fakeSystem{wait: 5 * time.Second}
	r := vmTestResolver(sys, nil, nil)
	r.total = 20 * time.Millisecond
	for range 5 {
		if _, err := r.LookupIPAddr(context.TODO(), "a.example."); err == nil || vmIsNotFound(err) {
			t.Fatal(err)
		}
	}
	if n := sys.n.Load(); n != 1 {
		t.Errorf("同一个名字问了 %d 次", n)
	}
	var wg sync.WaitGroup
	for i := range 100 {
		wg.Go(func() { _, _ = r.LookupIPAddr(context.TODO(), string(rune('A'+i))+"x.example.") })
	}
	wg.Wait()
	if n := sys.n.Load(); n > vmSysMax {
		t.Errorf("同时问了 %d 个", n)
	}
}

// 正常过以后：偶尔查不到名字不写日志，连着三次才写一行，好了再写一行
func TestVmnetDNSMisses(t *testing.T) {
	var logs bytes.Buffer
	log.SetOutput(&logs)
	defer log.SetOutput(os.Stderr)
	sys := &fakeSystem{ips: ip("198.51.100.1")}
	r := vmTestResolver(sys, nil, nil)
	ask := func(want int) {
		t.Helper()
		_, _ = r.LookupIPAddr(context.TODO(), "a.example.")
		if n := strings.Count(logs.String(), "DNS："); n != want {
			t.Errorf("日志 %d 行，应该 %d 行：%s", n, want, logs.String())
		}
	}
	ask(1)
	sys.err = vmNotFound("a")
	ask(1)
	ask(1)
	ask(2)
	ask(2)
	sys.err = nil
	ask(3)
}

func TestVmnetSetNetwork(t *testing.T) {
	defer VmnetSetNetwork("")
	if s := VmnetSetNetwork(" 192.168.1.1,fe80::1%7,bad,0.0.0.0,"); s != "2 个" {
		t.Fatal(s, vmHostNet())
	}
	if l := vmHostNet().servers; l[0] != "192.168.1.1:53" || l[1] != "[fe80::1%7]:53" {
		t.Fatal(l)
	}
	for arg, want := range map[string]string{"-": "没有网络", "private": "私人 DNS", "": "没有拿到"} {
		if s := VmnetSetNetwork(arg); !strings.Contains(s, want) || len(vmHostNet().servers) != 0 || vmHostNet().offline != (arg == "-") {
			t.Error(arg, s, vmHostNet())
		}
	}
}

// 手机断网时系统解析器也说「没有这个名字」：不能照样告诉虚拟机，日志马上要变
func TestVmnetDNSOffline(t *testing.T) {
	var logs bytes.Buffer
	log.SetOutput(&logs)
	defer log.SetOutput(os.Stderr)
	sys := &fakeSystem{ips: ip("198.51.100.1")}
	r := vmTestResolver(sys, nil, nil)
	_, _ = r.LookupIPAddr(context.TODO(), "a.example.")
	sys.ips, sys.err = nil, vmNotFound("a")
	r.network = func() vmNet { return vmNet{why: "手机现在没有网络", offline: true} }
	if _, err := r.LookupIPAddr(context.TODO(), "a.example."); err == nil || vmIsNotFound(err) {
		t.Error(err)
	}
	if !strings.Contains(logs.String(), "查不了") {
		t.Error(logs.String())
	}
}

// 真的走一遍 UDP / TCP：截断了改用 TCP，NXDOMAIN 和 SERVFAIL 分得开
func TestVmnetDNSWire(t *testing.T) {
	pc, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ln, err := net.Listen("tcp", pc.LocalAddr().String())
	if err != nil {
		t.Skip(err)
	}
	var lost atomic.Int32
	h := dns.HandlerFunc(func(w dns.ResponseWriter, q *dns.Msg) {
		m := new(dns.Msg)
		m.SetReply(q)
		name, typ := q.Question[0].Name, q.Question[0].Qtype
		switch {
		case name == "none.example.":
			m.Rcode = dns.RcodeNameError
		case name == "broken.example.":
			m.Rcode = dns.RcodeServerFailure
		case name == "half.example." && typ == dns.TypeA:
			m.Rcode = dns.RcodeServerFailure
		case name == "half.example.":
			m.Answer = append(m.Answer, &dns.AAAA{Hdr: dns.RR_Header{Name: name, Rrtype: typ, Class: dns.ClassINET}, AAAA: net.ParseIP("2001:db8::1")})
		case name == "lossy.example." && typ == dns.TypeA && lost.Add(1) == 1:
			return // 第一个包丢了
		case name == "no6.example." && typ == dns.TypeAAAA:
			return // 把 AAAA 丢掉的网络
		case q.IsEdns0() != nil:
			m.Rcode = dns.RcodeFormatError // 旧路由器
		case name == "big.example." && w.RemoteAddr().Network() == "udp":
			m.Truncated = true
		case typ == dns.TypeA:
			m.Answer = append(m.Answer, &dns.A{Hdr: dns.RR_Header{Name: name, Rrtype: typ, Class: dns.ClassINET}, A: net.ParseIP("203.0.113.1")})
		}
		_ = w.WriteMsg(m)
	})
	u, s := &dns.Server{PacketConn: pc, Handler: h}, &dns.Server{Listener: ln, Handler: h}
	go func() { _ = u.ActivateAndServe() }()
	go func() { _ = s.ActivateAndServe() }()
	defer func() { _ = u.Shutdown(); _ = s.Shutdown() }()
	addr := pc.LocalAddr().String()
	for _, host := range []string{"ok.example", "big.example.", "lossy.example"} {
		if ips, err := vmQuery(context.Background(), addr, host); err != nil || len(ips) != 1 || ips[0].String() != "203.0.113.1" {
			t.Errorf("%s：%v %v", host, ips, err)
		}
	}
	start := time.Now()
	if ips, err := vmQuery(context.Background(), addr, "no6.example"); err != nil || len(ips) != 1 || time.Since(start) > 500*time.Millisecond {
		t.Error("不该等 AAAA：", ips, err, time.Since(start))
	}
	if _, err := vmQuery(context.Background(), addr, "none.example"); !vmIsNotFound(err) {
		t.Error(err)
	}
	if ips, err := vmQuery(context.Background(), addr, "half.example"); err == nil {
		t.Error("A 没查成却算成功：", ips)
	}
	if _, err := vmQuery(context.Background(), addr, "broken.example"); err == nil || vmIsNotFound(err) || err.Error() != "SERVFAIL" {
		t.Error(err)
	}
}

// 查不了的名字记一小会儿：只在别的名字答得出来时才算数，好的名字、断网、换网络、迟到的答案都不受影响
func TestVmnetDNSMemo(t *testing.T) {
	var logs bytes.Buffer
	log.SetOutput(&logs)
	defer log.SetOutput(os.Stderr)
	type host struct {
		n    atomic.Int32
		good atomic.Bool
	}
	bad, good := &host{}, &host{}
	good.good.Store(true)
	var gen atomic.Int32
	r := vmTestResolver(&fakeSystem{wait: time.Hour}, nil, nil)
	r.hedge, r.memo, r.memoMore, r.tellWait = 20*time.Millisecond, 400*time.Millisecond, 1500*time.Millisecond, 400*time.Millisecond
	r.network = func() vmNet { return vmNet{servers: []string{"x"}, gen: int(gen.Load())} }
	r.query = func(_ context.Context, _, name string) ([]net.IPAddr, error) {
		h := good
		if strings.HasPrefix(name, "bad") {
			h = bad
		}
		h.n.Add(1)
		if h.good.Load() {
			return ip("203.0.113.9"), nil
		}
		time.Sleep(20 * time.Millisecond)
		return nil, errors.New("timeout")
	}
	ask := func(name string, ok bool, asked int32, why string) {
		t.Helper()
		h := good
		if strings.HasPrefix(name, "bad") {
			h = bad
		}
		was := h.n.Load()
		_, err := r.LookupIPAddr(context.TODO(), name)
		if (err == nil) != ok || vmIsNotFound(err) || h.n.Load()-was != asked {
			t.Errorf("%s：%v，问了 %d 次", why, err, h.n.Load()-was)
		}
	}
	ask("bad.example.cn.", false, 1, "第一次真的查")
	ask("bad.example.cn.", false, 1, "没有别的名字答出来过：可能是整个网络不通，照常查")
	ask("good.example.com.", true, 1, "好的")
	ask("BAD.example.cn.", false, 0, "刚查过，直接说查不了，大小写一样看待")
	ask("good.example.com.", true, 1, "好的不受影响")
	time.Sleep(420 * time.Millisecond)
	ask("bad.example.cn.", false, 1, "过了时间再查")
	ask("good.example.com.", true, 1, "好的")
	time.Sleep(500 * time.Millisecond)
	ask("bad.example.cn.", false, 0, "连着查不了的记久一点")
	gen.Add(1)
	ask("bad.example.cn.", false, 1, "换了网络就忘掉")
	ask("good.example.com.", true, 1, "好的")
	bad.good.Store(true)
	ask("bad.example.cn.", false, 0, "还记着")
	time.Sleep(420 * time.Millisecond)
	ask("bad.example.cn.", true, 1, "到时间就查得到了")
	ask("bad.example.cn.", true, 1, "查得到就不再记")
	time.Sleep(600 * time.Millisecond)
	r.mu.Lock()
	defer r.mu.Unlock()
	if s := logs.String(); !strings.Contains(s, "域名查不了：.cn 7 次；其中 3 次是刚查过、直接答的") || strings.Contains(s, "example") {
		t.Error(s)
	}
}

// 很快就有答复的失败、「没有这个名字」不记；手机没网时不数；迟到的答案一来就忘掉
func TestVmnetDNSMemoSkips(t *testing.T) {
	log.SetOutput(&bytes.Buffer{})
	defer log.SetOutput(os.Stderr)
	for _, e := range []error{errors.New("SERVFAIL"), vmNotFound("a")} {
		r := vmTestResolver(&fakeSystem{err: e}, []string{"x"}, func(string) ([]net.IPAddr, error) { return nil, e })
		_, _ = r.LookupIPAddr(context.TODO(), "a.example.")
		if len(r.bad) != 0 {
			t.Errorf("%v：不该记", e)
		}
	}
	r := vmTestResolver(&fakeSystem{err: errors.New("x")}, nil, nil)
	r.network = func() vmNet { return vmNet{offline: true} }
	_, _ = r.LookupIPAddr(context.TODO(), "a.example.")
	if len(r.failed) != 0 {
		t.Error(r.failed)
	}
	sys := &fakeSystem{wait: 200 * time.Millisecond, ips: ip("198.51.100.1")}
	r = vmTestResolver(sys, nil, nil)
	r.total = 80 * time.Millisecond
	if _, err := r.LookupIPAddr(context.TODO(), "a.example."); err == nil {
		t.Fatal("该超时")
	}
	r.mu.Lock()
	n := len(r.bad)
	r.mu.Unlock()
	time.Sleep(200 * time.Millisecond)
	r.mu.Lock()
	defer r.mu.Unlock()
	if n != 1 || len(r.bad) != 0 {
		t.Error("迟到的答案来了要忘掉", n, r.bad)
	}
}

func TestVmnetDNSKind(t *testing.T) {
	for h, want := range map[string]string{"conn-service-cn-04.allawntech.com.": "allawntech.com", "api-cn.store.heytapmobi.com": "heytapmobi.com",
		"notheytapmobi.com.": ".com", "www.google.cn.": ".cn", "localhost.": "别的", "a.verylongsuffixhere.": "别的"} {
		if k := vmKind(h); k != want {
			t.Errorf("%s：%s", h, k)
		}
	}
	r := newVmResolver(nil)
	for i, k := range []string{".a", ".b", ".c", ".d", ".e", ".f", ".g", ".h"} {
		r.failed[k] = 10 - i
	}
	if s := r.tally(); s != ".a 10 次、.b 9 次、.c 8 次、.d 7 次、.e 6 次、.f 5 次、其余 7 次" {
		t.Error(s)
	}
}
