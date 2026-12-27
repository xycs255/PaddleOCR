package main

import (
	"encoding/hex"
	"net"
	"strings"
	"testing"

	"github.com/containers/gvisor-tap-vsock/pkg/types"
	"github.com/google/gopacket"
	"github.com/google/gopacket/layers"
)

func TestVmnetArgs(t *testing.T) {
	// 旧用法：只有 socket 路径
	p, mac, f, tun, err := parseArgs([]string{"/data/x/vmnet.sock"})
	if err != nil || p != "/data/x/vmnet.sock" || len(f) != 0 || mac != "5a:94:ef:e4:0c:ee" || tun != defaultTuning {
		t.Fatal(p, mac, f, err)
	}
	p, mac, f, tun, err = parseArgs([]string{"s", "-L", "127.0.0.1:15555=192.168.127.2:5555", "-L", "udp:127.0.0.1:53=192.168.127.2:53"})
	if err != nil || p != "s" || len(f) != 2 || mac != defaultMAC || tun != defaultTuning {
		t.Fatal(p, mac, f, err)
	}
	if f[0] != (forward{types.TCP, "127.0.0.1:15555", "192.168.127.2:5555"}) || f[1] != (forward{types.UDP, "127.0.0.1:53", "192.168.127.2:53"}) {
		t.Fatal(f)
	}
	// 退回 v166 的收发方式
	if _, _, f, tun, err = parseArgs([]string{"s", "-gso", "0", "-vnet", "0", "-bulk", "0", "-L", "127.0.0.1:1=192.168.127.2:5555"}); err != nil || len(f) != 1 || tun != (tuning{}) {
		t.Fatal(f, tun, err)
	}
	if _, _, _, tun, err = parseArgs([]string{"s", "-bulk", "64"}); err != nil || tun != (tuning{true, true, 64 << 10}) {
		t.Fatal(tun, err)
	}
}

func TestVmnetBadArgs(t *testing.T) {
	ok := "127.0.0.1:1=192.168.127.2:5555"
	for _, a := range [][]string{
		{}, {""}, {"-L", ok}, {"s", ok}, {"s", "-L"}, {"s", "-mac"}, {"s", "-x", ok}, {"s", "-L", ok, "more"},
		{"s", "-gso"}, {"s", "-gso", "2"}, {"s", "-vnet", ""}, {"s", "-bulk", "-1"}, {"s", "-bulk", "1025"}, {"s", "-bulk", "x"},
		{"s", "-L", ""}, {"s", "-L", "127.0.0.1:15555"}, {"s", "-L", "127.0.0.1=192.168.127.2:5555"},
		{"s", "-L", "127.0.0.1:0=192.168.127.2:5555"}, {"s", "-L", "127.0.0.1:70000=192.168.127.2:5555"},
		{"s", "-L", "127.0.0.1:1=192.168.127.2"}, {"s", "-L", "127.0.0.1:1=host:5555"},
		// 不能听到局域网上去
		{"s", "-L", "0.0.0.0:15555=192.168.127.2:5555"}, {"s", "-L", ":15555=192.168.127.2:5555"},
		{"s", "-L", "192.168.1.5:15555=192.168.127.2:5555"}, {"s", "-L", "[::]:15555=192.168.127.2:5555"},
	} {
		if _, _, f, _, err := parseArgs(a); err == nil {
			t.Errorf("%q 应当报错，得到 %v", a, f)
		}
	}
}

func TestVmnetMac(t *testing.T) {
	for _, a := range [][]string{
		{"s", "-mac", "02:1A:2b:3C:4d:5E"}, {"s", "-mac", "02:1a:2b:3c:4d:5e", "-L", "127.0.0.1:1=192.168.127.2:5555"},
		{"s", "-L", "127.0.0.1:1=192.168.127.2:5555", "-mac", "02:1a:2b:3c:4d:5e"},
	} {
		// 转成小写：租约是按字符串找的
		if p, mac, f, _, err := parseArgs(a); err != nil || p != "s" || mac != "02:1a:2b:3c:4d:5e" || len(f) != len(a)/2-1 {
			t.Errorf("%q：%v %v %v %v", a, p, mac, f, err)
		}
	}
	for _, m := range []string{
		"", "x", "02:1a:2b:3c:4d", "02:1a:2b:3c:4d:5e:6f:70", "02-1a-2b-3c-4d-5e", "021a.2b3c.4d5e", "021a2b3c4d5e", " 02:1a:2b:3c:4d:5e", "02:1a:2b:3c:4d:5g",
		"03:1a:2b:3c:4d:5e", "00:1a:2b:3c:4d:5e", "ff:ff:ff:ff:ff:ff", "00:00:00:00:00:00", // 组播、厂商的、广播、全 0
		"5A:94:EF:E4:0C:DD", // 网关
	} {
		_, _, _, _, err := parseArgs([]string{"s", "-mac", m})
		if err == nil {
			t.Errorf("%q 应当报错", m)
		} else if m != "" && m != "x" && strings.Contains(err.Error(), strings.TrimSpace(m)) {
			t.Errorf("错误里不能有地址：%v", err)
		}
	}
	if _, _, _, _, err := parseArgs([]string{"s", "-mac", "02:1a:2b:3c:4d:5e", "-mac", "02:1a:2b:3c:4d:5e"}); err == nil {
		t.Error("写两次应当报错")
	}
}

// 帧日志里不能有网卡的地址，文字和十六进制原文都不行；别的还照样能看
func TestVmnetFrameLogHidesMac(t *testing.T) {
	guest, _ := net.ParseMAC("02:1a:2b:3c:4d:5e")
	gw, _ := net.ParseMAC(gatewayMAC)
	all := net.HardwareAddr{255, 255, 255, 255, 255, 255}
	pack := func(l ...gopacket.SerializableLayer) []byte {
		b := gopacket.NewSerializeBuffer()
		if err := gopacket.SerializeLayers(b, gopacket.SerializeOptions{FixLengths: true, ComputeChecksums: true}, l...); err != nil {
			t.Fatal(err)
		}
		return b.Bytes()
	}
	ip := &layers.IPv4{Version: 4, TTL: 64, Protocol: layers.IPProtocolUDP, SrcIP: net.IPv4zero, DstIP: net.IPv4bcast}
	udp := &layers.UDP{SrcPort: 68, DstPort: 67}
	_ = udp.SetNetworkLayerForChecksum(ip)
	dhcp := pack(&layers.Ethernet{SrcMAC: guest, DstMAC: all, EthernetType: layers.EthernetTypeIPv4}, ip, udp,
		&layers.DHCPv4{Operation: layers.DHCPOpRequest, HardwareType: layers.LinkTypeEthernet, HardwareLen: 6, Xid: 0x1234, ClientHWAddr: guest, ClientIP: net.IPv4zero, YourClientIP: net.IPv4zero,
			NextServerIP: net.IPv4zero, RelayAgentIP: net.IPv4zero, Options: layers.DHCPOptions{
				layers.NewDHCPOption(layers.DHCPOptMessageType, []byte{1}), layers.NewDHCPOption(layers.DHCPOptClientID, append([]byte{1}, guest...))}})
	arp := pack(&layers.Ethernet{SrcMAC: gw, DstMAC: guest, EthernetType: layers.EthernetTypeARP},
		&layers.ARP{AddrType: layers.LinkTypeEthernet, Protocol: layers.EthernetTypeIPv4, HwAddressSize: 6, ProtAddressSize: 4, Operation: 1,
			SourceHwAddress: gw, SourceProtAddress: []byte{192, 168, 127, 1}, DstHwAddress: guest, DstProtAddress: []byte{192, 168, 127, 2}})
	// 从地址拼出来的 IPv6 本地地址也认得出是哪个
	ll := net.IP{0xfe, 0x80, 0, 0, 0, 0, 0, 0, guest[0] ^ 2, guest[1], guest[2], 0xff, 0xfe, guest[3], guest[4], guest[5]}
	ip6 := pack(&layers.Ethernet{SrcMAC: guest, DstMAC: net.HardwareAddr{0x33, 0x33, 0xff, 0x3c, 0x4d, 0x5e}, EthernetType: layers.EthernetTypeIPv6},
		&layers.IPv6{Version: 6, NextHeader: layers.IPProtocolNoNextHeader, HopLimit: 255, SrcIP: ll, DstIP: net.ParseIP("ff02::1:ff3c:4d5e")})
	for _, f := range [][]byte{dhcp, arp, ip6} {
		s := describeFrame(f)
		if &f[0] == &dhcp[0] { // 只有虚拟机发出的 IPv4 帧打原文
			s += " " + frameHex(f)
		}
		for _, bad := range []string{"4d:5e", "4d5e", "3c4d", "2b3c", "3c:4d"} {
			if strings.Contains(strings.ToLower(s), bad) {
				t.Errorf("日志里有地址（%s）：%s", bad, s)
			}
		}
	}
	if s := describeFrame(dhcp); !strings.Contains(s, " 虚拟机→广播 IPv4 0.0.0.0→255.255.255.255") || !strings.Contains(s, "DHCP Discover xid=0x1234") {
		t.Error(s)
	}
	if s := describeFrame(arp); !strings.Contains(s, " 网关→虚拟机 ARP op=1 192.168.127.1 问 192.168.127.2") {
		t.Error(s)
	}
	// vnet=1 时校验和没算是正常的，不能说成错；真错的照样说
	broken := append([]byte(nil), dhcp...)
	broken[40] ^= 0xff
	if s := describe(broken, true); strings.Contains(s, "错") || !strings.Contains(s, "校验和没算") {
		t.Error(s)
	}
	if s := describe(broken, false); !strings.Contains(s, "UDP校验和错") {
		t.Error(s)
	}
	if h := frameHex(dhcp); len(h) != 2*len(dhcp) || h[24:28] != "0800" || !strings.Contains(h, hex.EncodeToString([]byte{0x63, 0x82, 0x53, 0x63})) {
		t.Error(h)
	}
}
