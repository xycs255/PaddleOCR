package main

import (
	"testing"

	"github.com/containers/gvisor-tap-vsock/pkg/types"
)

func TestVmnetArgs(t *testing.T) {
	// 旧用法：只有 socket 路径
	p, f, err := parseArgs([]string{"/data/x/vmnet.sock"})
	if err != nil || p != "/data/x/vmnet.sock" || len(f) != 0 {
		t.Fatal(p, f, err)
	}
	p, f, err = parseArgs([]string{"s", "-L", "127.0.0.1:15555=192.168.127.2:5555", "-L", "udp:127.0.0.1:53=192.168.127.2:53"})
	if err != nil || p != "s" || len(f) != 2 {
		t.Fatal(p, f, err)
	}
	if f[0] != (forward{types.TCP, "127.0.0.1:15555", "192.168.127.2:5555"}) || f[1] != (forward{types.UDP, "127.0.0.1:53", "192.168.127.2:53"}) {
		t.Fatal(f)
	}
}

func TestVmnetBadArgs(t *testing.T) {
	ok := "127.0.0.1:1=192.168.127.2:5555"
	for _, a := range [][]string{
		{}, {""}, {"-L", ok}, {"s", ok}, {"s", "-L"}, {"s", "-x", ok}, {"s", "-L", ok, "more"},
		{"s", "-L", ""}, {"s", "-L", "127.0.0.1:15555"}, {"s", "-L", "127.0.0.1=192.168.127.2:5555"},
		{"s", "-L", "127.0.0.1:0=192.168.127.2:5555"}, {"s", "-L", "127.0.0.1:70000=192.168.127.2:5555"},
		{"s", "-L", "127.0.0.1:1=192.168.127.2"}, {"s", "-L", "127.0.0.1:1=host:5555"},
		// 不能听到局域网上去
		{"s", "-L", "0.0.0.0:15555=192.168.127.2:5555"}, {"s", "-L", ":15555=192.168.127.2:5555"},
		{"s", "-L", "192.168.1.5:15555=192.168.127.2:5555"}, {"s", "-L", "[::]:15555=192.168.127.2:5555"},
	} {
		if _, f, err := parseArgs(a); err == nil {
			t.Errorf("%q 应当报错，得到 %v", a, f)
		}
	}
}
