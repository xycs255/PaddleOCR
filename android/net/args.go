package main

import (
	"fmt"
	"net"
	"strconv"
	"strings"

	"github.com/containers/gvisor-tap-vsock/pkg/types"
)

// 一条端口转发：手机本机的 local → 虚拟网段里的 remote
type forward struct {
	proto         types.TransportProtocol
	local, remote string
}

const (
	gatewayMAC = "5a:94:ef:e4:0c:dd"
	defaultMAC = "5a:94:ef:e4:0c:ee" // 没有 -mac 时虚拟机网卡的地址，和 App 里写死的旧值一样
)

// 收发一大段的几个开关，平时都开着；关掉就和 v166 一样。见 offload_patch.go、bulk_patch.go
type tuning struct {
	gso, vnet bool
	bulk      int // 字节
}

var defaultTuning = tuning{gso: true, vnet: true, bulk: 256 << 10}

// vmnet <socket 路径> [-mac 虚拟机网卡的地址] [-gso 0|1] [-vnet 0|1] [-bulk KB] [-L [udp:]127.0.0.1:端口=地址:端口]…
func parseArgs(args []string) (path, mac string, fw []forward, tun tuning, err error) {
	path, mac, fw, tun, err = parse(args)
	if err != nil {
		return "", "", nil, tuning{}, err
	}
	return path, mac, fw, tun, nil
}

func parse(args []string) (path, mac string, fw []forward, tun tuning, err error) {
	tun = defaultTuning
	if len(args) == 0 || args[0] == "" || strings.HasPrefix(args[0], "-") {
		err = fmt.Errorf("缺 socket 路径")
		return
	}
	path = args[0]
	for i := 1; i < len(args); i += 2 {
		k := args[i]
		if i+1 >= len(args) {
			err = fmt.Errorf("不认识的参数：%s", k)
			return
		}
		v := args[i+1]
		switch k {
		case "-mac":
			if mac != "" {
				err = fmt.Errorf("-mac 写了两次")
				return
			}
			mac, err = parseMAC(v)
		case "-gso", "-vnet":
			if v != "0" && v != "1" {
				err = fmt.Errorf("%s 只能写 0 或 1：%s", k, v)
			} else if k == "-gso" {
				tun.gso = v == "1"
			} else {
				tun.vnet = v == "1"
			}
		case "-bulk":
			n, e := strconv.ParseUint(v, 10, 16)
			if e != nil || n > 1024 {
				err = fmt.Errorf("-bulk 是 0–1024（KB）：%s", v)
			}
			tun.bulk = int(n) << 10
		case "-L":
			var f forward
			f, err = parseForward(v)
			fw = append(fw, f)
		default:
			err = fmt.Errorf("不认识的参数：%s", k)
		}
		if err != nil {
			return
		}
	}
	if mac == "" {
		mac = defaultMAC
	}
	return
}

// 虚拟机网卡的地址。返回小写的写法：DHCP 按字符串比。地址不写进错误信息，它会进日志。
// 只收单播（最低位是 0）、本地管理（次低位是 1，不冒充哪家厂商）的，也不能和网关一样
func parseMAC(s string) (string, error) {
	m, err := net.ParseMAC(s)
	if err != nil || len(m) != 6 || strings.Count(s, ":") != 5 {
		return "", fmt.Errorf("-mac 要写成六段、用冒号隔开的地址")
	}
	if m[0]&3 != 2 {
		return "", fmt.Errorf("-mac 的第一段不对：要单播、本地管理的地址")
	}
	if m.String() == gatewayMAC {
		return "", fmt.Errorf("-mac 和网关的地址一样")
	}
	return m.String(), nil
}

func parseForward(s string) (forward, error) {
	f := forward{proto: types.TCP}
	spec := s
	if r, ok := strings.CutPrefix(spec, "udp:"); ok {
		f.proto, spec = types.UDP, r
	}
	var ok bool
	if f.local, f.remote, ok = strings.Cut(spec, "="); !ok {
		return f, fmt.Errorf("转发写错了：%s", s)
	}
	for _, a := range []string{f.local, f.remote} {
		host, port, err := net.SplitHostPort(a)
		if err != nil {
			return f, fmt.Errorf("转发写错了：%s", s)
		}
		n, err := strconv.ParseUint(port, 10, 16)
		if err != nil || n == 0 || net.ParseIP(host) == nil {
			return f, fmt.Errorf("转发写错了：%s", s)
		}
		// 虚拟机里的 adbd 不要授权：监听别的地址就等于把它交给整个局域网，这里直接不认
		if a == f.local && !net.ParseIP(host).IsLoopback() {
			return f, fmt.Errorf("只能监听本机：%s", s)
		}
	}
	return f, nil
}
