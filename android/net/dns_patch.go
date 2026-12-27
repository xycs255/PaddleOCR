package dns

// vmnet 编译时复制进 gvisor-tap-vsock 的 pkg/services/dns：A / AAAA 先问手机系统的解析器（getaddrinfo），
// 它失败、或者 vmHedge 之内没答，就再直接问手机当前网络的 DNS 服务器（App 从 ConnectivityManager 拿到，经标准输入送来），
// 谁先答对用谁。以前只有前一条路，它一失败虚拟机就什么域名都解析不了，日志里也看不出为什么。
//
// 日志只写走了哪条路、错误和耗时，不写域名。用户指定了私人 DNS 时 App 不送服务器过来：那时不能绕开它用明文查。
//
// 两条路都没答案的名字，每查一次要等 3–4.5 秒。有的手机网络就是解析不了某些域名（v166 真机日志：.cn 和厂商自己的服务器），
// 虚拟机里的程序又反复查，所以这种名字记一小会儿（vmMemo），期间直接说「查不了」。只在能证明是它自己的问题时才算数：
// 开始查它以后，手机网络答出来过别的名字。整个网络断了一下不算；换网络就全忘掉；迟到的答案来了也马上忘掉。

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sort"
	"strconv"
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

	vmMemo     = 10 * time.Second // 第一次查不了记这么久
	vmMemoMore = 30 * time.Second // 到期再查还是不行，记这么久
	vmMemoMax  = 512
	vmTellWait = 20 * time.Second // 有新的查不了，攒这么久才写一行
)

// 手机网络的情况，App 送来的
type vmNet struct {
	servers []string // 「地址:53」
	why     string   // 没有服务器的原因，写进日志用
	offline bool     // 手机现在没有网络：系统解析器这时也会说「没有这个名字」，不能信
	gen     int      // App 每送来一次加一：换了网络，以前查不了的不算数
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
	n.gen = vmHost.net.gen + 1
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

// 一个刚查过、查不了的名字
type vmBad struct {
	err   error
	since time.Time // 这一次是什么时候开始查的
	until time.Time
}

type vmResolver struct {
	upstreamResolver // 别的记录类型照旧
	network          func() vmNet
	query            func(ctx context.Context, server, host string) ([]net.IPAddr, error)
	hedge, total     time.Duration
	memo, memoMore   time.Duration
	tellWait         time.Duration

	mu     sync.Mutex
	calls  map[string]*vmCall
	sys    map[string]*vmCall // 还没返回的系统解析，可能比 calls 里那次活得久
	state  string
	misses int // 连着几次都是「没有这个名字」

	bad     map[string]vmBad
	badGen  int            // bad 是哪个网络的
	okAt    time.Time      // 手机网络最近一次答出名字
	failed  map[string]int // 哪一类名字查不了多少次，从开机算起
	quick   int            // 其中多少次是靠 bad 直接答的
	telling bool
}

func newVmResolver(system upstreamResolver) *vmResolver {
	return &vmResolver{upstreamResolver: system, network: vmHostNet, query: vmQuery, hedge: vmHedge, total: vmTotal,
		memo: vmMemo, memoMore: vmMemoMore, tellWait: vmTellWait,
		calls: map[string]*vmCall{}, sys: map[string]*vmCall{}, bad: map[string]vmBad{}, failed: map[string]int{}}
}

// LookupIPAddr：同一个名字同时只查一次（A 和 AAAA 是两个请求，客户机还会重发）
func (r *vmResolver) LookupIPAddr(_ context.Context, host string) ([]net.IPAddr, error) {
	key := strings.ToLower(host)
	gen := r.network().gen
	r.mu.Lock()
	if err := r.remembered(key, gen); err != nil {
		r.quick++
		r.count(key)
		r.mu.Unlock()
		return nil, err
	}
	c := r.calls[key]
	if c == nil {
		c = &vmCall{done: make(chan struct{})}
		r.calls[key] = c
		go func() {
			start := time.Now()
			res := r.lookup(host)
			r.mu.Lock()
			r.remember(key, gen, start, res.err)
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

// remembered：这个名字刚查过、查不了，而且那以后手机网络答出来过别的名字，返回当时的错误；不然返回 nil，照常查。拿着锁调
func (r *vmResolver) remembered(key string, gen int) error {
	if gen != r.badGen {
		r.badGen = gen
		clear(r.bad)
		r.okAt = time.Time{}
	}
	b, ok := r.bad[key]
	if !ok || !time.Now().Before(b.until) || !r.okAt.After(b.since) {
		return nil
	}
	return b.err
}

// remember 记下这次查的结果。很快就有答复的（包括「没有这个名字」）不记：再查一次也不费时间。拿着锁调
func (r *vmResolver) remember(key string, gen int, start time.Time, err error) {
	now := time.Now()
	if err != nil && !vmIsNotFound(err) {
		r.count(key)
	}
	if gen != r.badGen { // 查的时候换了网络
		return
	}
	if err == nil {
		r.okAt = now
		delete(r.bad, key)
		return
	}
	if vmIsNotFound(err) || now.Sub(start) < r.hedge {
		delete(r.bad, key)
		return
	}
	keep := r.memo
	if old, ok := r.bad[key]; ok && r.okAt.After(old.since) {
		keep = r.memoMore
	}
	if len(r.bad) >= vmMemoMax {
		for k, b := range r.bad {
			if !now.Before(b.until) {
				delete(r.bad, k)
			}
		}
		if len(r.bad) >= vmMemoMax {
			return
		}
	}
	r.bad[key] = vmBad{err: err, since: start, until: now.Add(keep)}
}

// 手机厂商自己的服务器。只有这几个写出名字，别的只说到最后一段，看不出访问了谁
var vmMakers = []string{"allawntech.com", "allawnos.com", "heytapmobi.com", "heytapimage.com", "heytapdownload.com", "oppomobile.com", "coloros.com", "myoppo.com"}

// vmKind：这个名字算哪一类（写日志用，不能写出名字本身）
func vmKind(key string) string {
	key = strings.TrimSuffix(key, ".")
	for _, m := range vmMakers {
		if key == m || strings.HasSuffix(key, "."+m) {
			return m
		}
	}
	i := strings.LastIndexByte(key, '.')
	if i < 0 || len(key)-i > 13 {
		return "别的"
	}
	return key[i:]
}

// count 数一次查不了，攒一会儿写一行。手机没网时不数：那时什么都查不了，不是这些名字的事。拿着锁调
func (r *vmResolver) count(key string) {
	if r.network().offline {
		return
	}
	k := vmKind(key)
	if r.failed[k] == 0 && len(r.failed) >= 40 { // 虚拟机里的程序可以乱写后缀
		k = "别的"
	}
	r.failed[k]++
	if r.telling {
		return
	}
	r.telling = true
	time.AfterFunc(r.tellWait, func() {
		r.mu.Lock()
		defer r.mu.Unlock()
		r.telling = false
		log.Infof("域名查不了：%s", r.tally())
	})
}

// tally：「.cn 12 次、heytapmobi.com 5 次；其中 9 次是刚查过、直接答的」。App 的 LogDigest 认这个写法，两边一起改
func (r *vmResolver) tally() string {
	var l []string
	for k := range r.failed {
		l = append(l, k)
	}
	sort.Slice(l, func(i, j int) bool {
		a, b := r.failed[l[i]], r.failed[l[j]]
		return a > b || a == b && l[i] < l[j]
	})
	rest := 0
	for i, k := range l {
		if i >= 6 {
			rest += r.failed[k]
		}
		l[i] = k + " " + strconv.Itoa(r.failed[k]) + " 次"
	}
	if len(l) > 6 {
		l = append(l[:6], "其余 "+strconv.Itoa(rest)+" 次")
	}
	s := strings.Join(l, "、")
	if r.quick > 0 {
		s += "；其中 " + strconv.Itoa(r.quick) + " 次是刚查过、直接答的"
	}
	return s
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
		if err == nil && vmHas4(ips) { // 迟到的答案也是答案：下次照常查，它多半已经记住了
			delete(r.bad, key)
		}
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
