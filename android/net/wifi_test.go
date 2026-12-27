package virtualnetwork

import (
	"context"
	"fmt"
	"io"
	"net"
	"testing"
	"time"

	"github.com/containers/gvisor-tap-vsock/pkg/types"
	"github.com/google/gopacket"
	"github.com/google/gopacket/layers"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/network/arp"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
)

// build.sh test 复制进 pkg/virtualnetwork。
// 虚拟机里 Wi-Fi 断开再连：网卡 down 再 up（socket 断了重连），每次换一个网卡地址。
// 五十次里每次 DHCP 都给 .2；同一条端口转发一直不动，每次都能通到虚拟机。
func TestVmnetWifiReconnects(t *testing.T) {
	vn, err := New(&types.Configuration{MTU: 1500, Subnet: "192.168.127.0/24", GatewayIP: "192.168.127.1",
		GatewayMacAddress: "5a:94:ef:e4:0c:dd", DHCPStaticLeases: map[string]string{"192.168.127.2": "5a:94:ef:e4:0c:ee"},
		Protocol: types.BessProtocol})
	if err != nil {
		t.Fatal(err)
	}
	path := t.TempDir() + "/s"
	ln, err := net.ListenUnix("unixpacket", &net.UnixAddr{Name: path, Net: "unixpacket"})
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() {
		for {
			c, e := ln.Accept()
			if e != nil {
				return
			}
			go func() { _ = vn.AcceptBess(ctx, c) }()
		}
	}()
	free, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	local := free.Addr().String()
	_ = free.Close()
	if err := vn.Expose(types.TCP, local, "192.168.127.2:5555"); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 50; i++ {
		mac := net.HardwareAddr{2, 0x10, 0x20, 0x30, 0x40, byte(i)}
		g, err := net.DialUnix("unixpacket", nil, &net.UnixAddr{Name: path, Net: "unixpacket"})
		if err != nil {
			t.Fatal(i, err)
		}
		if ip := lease(t, g, mac); !ip.Equal(net.IPv4(192, 168, 127, 2)) {
			t.Fatalf("第 %d 次分到 %v", i, ip)
		}
		ch := &fakeLink{c: g, mac: tcpip.LinkAddress(mac)}
		s := stack.New(stack.Options{NetworkProtocols: []stack.NetworkProtocolFactory{ipv4.NewProtocol, arp.NewProtocol},
			TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol}})
		if e := s.CreateNIC(1, ch); e != nil {
			t.Fatal(e)
		}
		if e := s.AddProtocolAddress(1, tcpip.ProtocolAddress{Protocol: ipv4.ProtocolNumber,
			AddressWithPrefix: tcpip.AddrFrom4([4]byte{192, 168, 127, 2}).WithPrefix()}, stack.AddressProperties{}); e != nil {
			t.Fatal(e)
		}
		sn, _ := tcpip.NewSubnet(tcpip.AddrFrom4([4]byte{192, 168, 127, 0}), tcpip.MaskFromBytes([]byte{255, 255, 255, 0}))
		s.SetRouteTable([]tcpip.Route{{Destination: sn, NIC: 1}})
		done := make(chan struct{})
		go func() {
			defer close(done)
			ch.pump()
		}()
		l, err := gonet.ListenTCP(s, tcpip.FullAddress{NIC: 1, Port: 5555}, ipv4.ProtocolNumber)
		if err != nil {
			t.Fatal(err)
		}
		go func() {
			if c, e := l.Accept(); e == nil {
				_, _ = io.Copy(c, c)
			}
		}()
		// 真客户机一拿到地址就先问网关是谁，网关从这一问里认得新的网卡地址
		s.GetLinkAddress(1, tcpip.AddrFrom4([4]byte{192, 168, 127, 1}), tcpip.AddrFrom4([4]byte{192, 168, 127, 2}), header.IPv4ProtocolNumber, nil)
		time.Sleep(20 * time.Millisecond)
		c, err := net.DialTimeout("tcp", local, 3*time.Second)
		if err != nil {
			t.Fatal(i, err)
		}
		_ = c.SetDeadline(time.Now().Add(5 * time.Second))
		want := fmt.Sprintf("round %02d", i)
		_, _ = c.Write([]byte(want))
		b := make([]byte, len(want))
		if _, err := io.ReadFull(c, b); err != nil || string(b) != want {
			t.Fatalf("第 %d 次重连以后转发不通：%v %q", i, err, b)
		}
		_ = c.Close()
		_ = l.Close()
		_ = g.Close()
		<-done // 收包的停了才拆，不然是测试自己的数据竞争
		s.Destroy()
	}
}

func lease(t *testing.T, g *net.UnixConn, mac net.HardwareAddr) net.IP {
	t.Helper()
	ip := &layers.IPv4{Version: 4, TTL: 64, Protocol: layers.IPProtocolUDP, SrcIP: net.IPv4zero.To4(), DstIP: net.IPv4bcast.To4()}
	udp := &layers.UDP{SrcPort: 68, DstPort: 67}
	_ = udp.SetNetworkLayerForChecksum(ip)
	b := gopacket.NewSerializeBuffer()
	if err := gopacket.SerializeLayers(b, gopacket.SerializeOptions{FixLengths: true, ComputeChecksums: true},
		&layers.Ethernet{SrcMAC: mac, DstMAC: layers.EthernetBroadcast, EthernetType: layers.EthernetTypeIPv4}, ip, udp,
		&layers.DHCPv4{Operation: layers.DHCPOpRequest, HardwareType: layers.LinkTypeEthernet, HardwareLen: 6, Xid: 7, ClientHWAddr: mac,
			Options: layers.DHCPOptions{layers.NewDHCPOption(layers.DHCPOptMessageType, []byte{byte(layers.DHCPMsgTypeRequest)})}}); err != nil {
		t.Fatal(err)
	}
	if _, err := g.Write(b.Bytes()); err != nil {
		t.Fatal(err)
	}
	_ = g.SetReadDeadline(time.Now().Add(5 * time.Second))
	defer g.SetReadDeadline(time.Time{})
	for buf := make([]byte, 2000); ; {
		n, err := g.Read(buf)
		if err != nil {
			t.Fatal("没等到 DHCP 的回复", err)
		}
		p := gopacket.NewPacket(buf[:n], layers.LayerTypeEthernet, gopacket.Default)
		if d, ok := p.Layer(layers.LayerTypeDHCPv4).(*layers.DHCPv4); ok {
			return d.YourClientIP
		}
	}
}
