package dns

// vmnet 编译时复制进 gvisor-tap-vsock 的 pkg/services/dns：A / AAAA 先问手机系统的解析器（getaddrinfo），
// 它失败、或者 vmHedge 之内没答，就再直接问手机当前网络的 DNS 服务器（App 从 ConnectivityManager 拿到，经标准输入送来），
// 谁先答对用谁。以前只有前一条路，它一失败虚拟机就什么域名都解析不了，日志里也看不出为什么。
//
// 日志只写走了哪条路、错误和耗时，不写域名。用户指定了私人 DNS 时 App 不送服务器过来：那时不能绕开它用明文查。

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"strings"
	"sync"
	"time"

	"github.com/miekg/dns"
	log "github.com/sirupsen/logrus"
)

const (
	vmHedge   = 1200 * time.Millisecond // 系统解析器这么久没答就同时问另一条路
	vmTotal   = 4500 * time.Millisecond // 安卓的解析器一个服务器等 5 秒，晚于它的答复没人收
	vmPerTry  = 1500 * time.Millisecond
	vmTries   = 2                      // UDP 会丢包，没答就重发一次
	vmGrace   = 400 * time.Millisecond // 有人说「没有这个名字」以后，再等别人这么久，看有没有答得出来的
	vmServers = 4
	vmSysMax  = 32 // 同时最多这么多个系统解析：它可能卡很久，又没法取消，每个占一条线程
)

// 手机网络的情况，App 送来的
type vmNet struct {
	servers []string // 「地址:53」
	why     string   // 没有服务器的原因，写进日志用
	offline bool     // 手机现在没有网络：系统解析器这时也会说「没有这个名字」，不能信
}

var vmHost struct {
	sync.Mutex
	net vmNet
}

// VmnetSetNetwork 收下 App 送来的「地址,地址…」；「-」= 手机没有网络，「private」= 指定了私人 DNS，不许直接问。
// 看不懂的地址跳过。返回写日志用的一句话
func VmnetSetNetwork(arg string) string {
	var n vmNet
	switch arg = strings.TrimSpace(arg); arg {
	case "-":
		n = vmNet{why: "手机现在没有网络", offline: true}
	case "private":
		n = vmNet{why: "手机指定了私人 DNS，不直接问"}
	default:
		for _, a := range strings.Split(arg, ",") {
			ip, err := netip.ParseAddr(strings.TrimSpace(a))
			if err != nil || ip.IsUnspecified() || len(n.servers) == vmServers {
				continue
			}
			n.servers = append(n.servers, net.JoinHostPort(ip.String(), "53"))
		}
		if len(n.servers) == 0 {
			n.why = "没有拿到"
		}
	}
	vmHost.Lock()
	defer vmHost.Unlock()
	vmHost.net = n
	return vmCount(n)
}

func vmHostNet() vmNet {
	vmHost.Lock()
	defer vmHost.Unlock()
	return vmHost.net
}

type vmResult struct {
	ips  []net.IPAddr
	err  error
	took time.Duration
}

type vmCall struct {
	done chan struct{}
	res  vmResult
}

type vmResolver struct {
	upstreamResolver // 别的记录类型照旧
	network          func() vmNet
	query            func(ctx context.Context, server, host string) ([]net.IPAddr, error)
	hedge, total     time.Duration

	mu     sync.Mutex
	calls  map[string]*vmCall
	sys    map[string]*vmCall // 还没返回的系统解析，可能比 calls 里那次活得久
	state  string
	misses int // 连着几次都是「没有这个名字」
}

func newVmResolver(system upstreamResolver) *vmResolver {
	return &vmResolver{upstreamResolver: system, network: vmHostNet, query: vmQuery, hedge: vmHedge, total: vmTotal, calls: map[string]*vmCall{}, sys: map[string]*vmCall{}}
}

// LookupIPAddr：同一个名字同时只查一次（A 和 AAAA 是两个请求，客户机还会重发）
func (r *vmResolver) LookupIPAddr(_ context.Context, host string) ([]net.IPAddr, error) {
	key := strings.ToLower(host)
	r.mu.Lock()
	c := r.calls[key]
	if c == nil {
		c = &vmCall{done: make(chan struct{})}
		r.calls[key] = c
		go func() {
			res := r.lookup(host)
			r.mu.Lock()
			c.res = res
			delete(r.calls, key)
			r.mu.Unlock()
			close(c.done)
		}()
	}
	r.mu.Unlock()
	<-c.done
	return c.res.ips, c.res.err
}

// system 问手机系统的解析器。它取消不了（getaddrinfo），所以同一个名字上次的还没回来就接着等那次，不再开一条线程
func (r *vmResolver) system(host string) *vmCall {
	key := strings.ToLower(host)
	r.mu.Lock()
	defer r.mu.Unlock()
	if c := r.sys[key]; c != nil {
		return c
	}
	c := &vmCall{done: make(chan struct{})}
	if len(r.sys) >= vmSysMax {
		c.res.err = errors.New("还有太多没答完的，这次不问它")
		close(c.done)
		return c
	}
	r.sys[key] = c
	go func() {
		ips, err := r.upstreamResolver.LookupIPAddr(context.Background(), host)
		if err == nil && len(ips) == 0 {
			err = vmNotFound(host)
		}
		r.mu.Lock()
		c.res = vmResult{ips: ips, err: err}
		delete(r.sys, key)
		r.mu.Unlock()
		close(c.done)
	}()
	return c
}

func (r *vmResolver) lookup(host string) vmResult {
	start := time.Now()
	ctx, cancel := context.WithTimeout(context.Background(), r.total)
	defer cancel()
	sc := r.system(host)
	sysDone := sc.done
	dirCh := make(chan vmResult, 1)
	hedge := time.NewTimer(r.hedge)
	defer hedge.Stop()
	var grace <-chan time.Time
	asked, waiting := false, false
	ask := func() {
		servers := r.network().servers
		if asked || len(servers) == 0 {
			return
		}
		asked, waiting = true, true
		go func() {
			t := time.Now()
			ips, err := r.queryAll(ctx, servers, host)
			dirCh <- vmResult{ips: ips, err: err, took: time.Since(t)}
		}()
	}
	var sys, dir *vmResult
loop:
	for sysDone != nil || waiting {
		select {
		case <-hedge.C:
			ask()
		case <-sysDone:
			sysDone = nil
			v := sc.res
			v.took = time.Since(start)
			if vmIsNotFound(v.err) && r.network().offline {
				v.err = errors.New("手机现在没有网络")
			}
			sys = &v
			if v.err == nil && vmHas4(v.ips) {
				break loop
			}
			ask() // 只有 IPv6 地址也再问一次：可能是 IPv4 那半没查成
		case v := <-dirCh:
			waiting = false
			dir = &v
			if v.err == nil {
				break loop
			}
			if vmIsNotFound(v.err) {
				grace = time.After(vmGrace)
			}
		case <-grace:
			break loop
		case <-ctx.Done():
			break loop
		}
	}
	r.note(sys, dir)
	switch {
	case sys != nil && sys.err == nil && !vmDirWins(sys, dir):
		return *sys
	case dir != nil: // 直接问到的最可信；系统解析器在没有网络时也会说「没有这个名字」
		return *dir
	case sys != nil && !waiting:
		return *sys
	}
	return vmResult{err: errors.New("timeout")}
}

func (r *vmResolver) queryAll(ctx context.Context, servers []string, host string) ([]net.IPAddr, error) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	type one struct {
		ips []net.IPAddr
		err error
	}
	ch := make(chan one, len(servers))
	for _, s := range servers {
		go func() {
			ips, err := r.query(ctx, s, host)
			ch <- one{ips, err}
		}()
	}
	var last error
	var grace <-chan time.Time
	for range servers {
		select {
		case v := <-ch:
			if v.err == nil {
				return v.ips, nil
			}
			if last == nil || !vmIsNotFound(last) {
				last = v.err
			}
			if vmIsNotFound(v.err) && grace == nil {
				grace = time.After(vmGrace)
			}
		case <-grace: // 坏掉的服务器不等到底
			return nil, last
		}
	}
	return nil, last
}

func vmHas4(ips []net.IPAddr) bool {
	for _, a := range ips {
		if a.IP.To4() != nil {
			return true
		}
	}
	return false
}

// vmDirWins：直接问到了，而系统解析器没答出来，或者只答了虚拟机用不上的 IPv6
func vmDirWins(sys, dir *vmResult) bool {
	if dir == nil || dir.err != nil {
		return false
	}
	return sys == nil || sys.err != nil || !vmHas4(sys.ips) && vmHas4(dir.ips)
}

// note：走的路变了才写一行，平时不出声。偶尔查不到名字（域名本来就没有）不算；从没成功过，或者连着几次都这样才说
func (r *vmResolver) note(sys, dir *vmResult) {
	n := r.network()
	var state, line string
	switch {
	case sys != nil && sys.err == nil && !vmDirWins(sys, dir):
		state, line = "sys", "手机系统的解析器正常（"+vmMs(sys.took)+"）"
	case dir != nil && dir.err == nil:
		state, line = "dir", "手机系统的解析器不行（"+vmWhy(sys)+"），改问手机网络的 DNS 服务器，正常（"+vmMs(dir.took)+"）"
	case dir != nil && vmIsNotFound(dir.err), dir == nil && len(n.servers) == 0 && sys != nil && vmIsNotFound(sys.err):
		state = "none"
	default:
		state = "bad"
	}
	if line == "" {
		line = "查不了：手机系统的解析器" + vmWhy(sys) + "；手机网络的 DNS 服务器（" + vmCount(n) + "）" + vmWhy(dir)
	}
	r.mu.Lock()
	if state == "none" {
		r.misses++
	} else {
		r.misses = 0
	}
	if r.state != state && (state != "none" || r.state == "" || r.misses >= 3) {
		r.state = state
		log.Infof("DNS：%s", line) // 拿着锁写：App 只看最后一行，顺序不能乱
	}
	r.mu.Unlock()
}

func vmCount(n vmNet) string {
	if len(n.servers) == 0 {
		return n.why
	}
	return string(rune('0'+len(n.servers))) + " 个"
}

func vmMs(d time.Duration) string { return d.Round(time.Millisecond).String() }

func vmWhy(v *vmResult) string {
	if v == nil {
		return "没答"
	}
	if v.err == nil {
		return "只给了 IPv6 地址"
	}
	var e *net.DNSError
	if errors.As(v.err, &e) { // e.Error() 里有域名，只要原因
		return "说「" + e.Err + "」，用了 " + vmMs(v.took)
	}
	return "说「" + v.err.Error() + "」，用了 " + vmMs(v.took)
}

func vmNotFound(host string) error {
	return &net.DNSError{Err: "no such host", Name: host, IsNotFound: true}
}

func vmIsNotFound(err error) bool {
	var e *net.DNSError
	return errors.As(err, &e) && e.IsNotFound
}

// vmQuery 直接问一个服务器：A 和 AAAA 同时问
func vmQuery(ctx context.Context, server, host string) ([]net.IPAddr, error) {
	type one struct {
		ips []net.IPAddr
		err error
	}
	types := []uint16{dns.TypeA, dns.TypeAAAA}
	ch := make([]chan one, len(types))
	for i, t := range types {
		ch[i] = make(chan one, 1)
		go func() {
			ips, err := vmAsk(ctx, server, host, t)
			ch[i] <- one{ips, err}
		}()
	}
	// 虚拟机只有 IPv4：A 有结果就不等 AAAA（有的网络把 AAAA 的查询丢掉）；A 没查成就算失败，
	// 不能因为 AAAA 有就答「没有 IPv4 地址」
	a := <-ch[0]
	if a.err != nil || len(a.ips) > 0 {
		return a.ips, a.err
	}
	b := <-ch[1]
	if len(b.ips) > 0 {
		return b.ips, nil
	}
	if b.err != nil && !vmIsNotFound(b.err) {
		return nil, b.err
	}
	return nil, vmNotFound(host)
}

func vmAsk(ctx context.Context, server, host string, t uint16) ([]net.IPAddr, error) {
	q := new(dns.Msg)
	q.SetQuestion(dns.Fqdn(host), t)
	// 不带 EDNS0：有的旧路由器见了就报错；答复太长会截断，下面改用 TCP
	c := &dns.Client{Timeout: vmPerTry}
	m, _, err := c.ExchangeContext(ctx, q, server)
	for i := 1; i < vmTries && err != nil && vmTimeout(err) && ctx.Err() == nil; i++ {
		m, _, err = c.ExchangeContext(ctx, q, server)
	}
	if err == nil && m.Truncated {
		c.Net = "tcp"
		m, _, err = c.ExchangeContext(ctx, q, server)
	}
	if err != nil {
		// 只留原因：完整的错误里有手机的地址
		var op *net.OpError
		if errors.As(err, &op) {
			err = op.Err
		}
		if errors.Is(err, context.DeadlineExceeded) || vmTimeout(err) {
			err = errors.New("timeout")
		}
		return nil, err
	}
	if m.Rcode == dns.RcodeNameError {
		return nil, vmNotFound(host)
	}
	if m.Rcode != dns.RcodeSuccess {
		return nil, errors.New(dns.RcodeToString[m.Rcode])
	}
	var ips []net.IPAddr
	for _, rr := range m.Answer {
		switch v := rr.(type) {
		case *dns.A:
			ips = append(ips, net.IPAddr{IP: v.A})
		case *dns.AAAA:
			ips = append(ips, net.IPAddr{IP: v.AAAA})
		}
	}
	return ips, nil
}

func vmTimeout(err error) bool {
	var ne net.Error
	return errors.As(err, &ne) && ne.Timeout()
}
