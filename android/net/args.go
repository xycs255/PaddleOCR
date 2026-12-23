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

// vmnet <socket 路径> [-L [udp:]127.0.0.1:端口=地址:端口]…
func parseArgs(args []string) (path string, fw []forward, err error) {
	if len(args) == 0 || args[0] == "" || strings.HasPrefix(args[0], "-") {
		return "", nil, fmt.Errorf("缺 socket 路径")
	}
	for i := 1; i < len(args); i += 2 {
		if args[i] != "-L" || i+1 >= len(args) {
			return "", nil, fmt.Errorf("不认识的参数：%s", args[i])
		}
		f, err := parseForward(args[i+1])
		if err != nil {
			return "", nil, err
		}
		fw = append(fw, f)
	}
	return args[0], fw, nil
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
