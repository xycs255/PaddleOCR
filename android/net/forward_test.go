package virtualnetwork

import (
	"bytes"
	"context"
	"io"
	"math/rand"
	"net"
	"sync/atomic"
	"testing"
	"time"

	"github.com/containers/gvisor-tap-vsock/pkg/tap"
	"github.com/containers/gvisor-tap-vsock/pkg/types"
	"github.com/google/gopacket"
	"github.com/google/gopacket/layers"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/network/arp"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
)

// build.sh test 复制进 pkg/virtualnetwork。假客户机：另一个 gVisor 栈，接在 bess 的 SOCK_SEQPACKET 上，在 5555 上回显
func TestVmnetForwardReachesGuest(t *testing.T) {
	vn, err := New(&types.Configuration{MTU: 1500, Subnet: "192.168.127.0/24", GatewayIP: "192.168.127.1",
		GatewayMacAddress: "5a:94:ef:e4:0c:dd", DHCPStaticLeases: map[string]string{"192.168.127.2": "5a:94:ef:e4:0c:ee"},
		Protocol: types.BessProtocol})
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	ln, err := net.ListenUnix("unixpacket", &net.UnixAddr{Name: dir + "/s", Net: "unixpacket"})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() {
		c, e := ln.AcceptUnix()
		if e != nil {
			return
		}
		if n, e := tap.NewVmnetConn(c); e == nil {
			_ = vn.AcceptBess(ctx, n)
		}
	}()
	g, err := net.DialUnix("unixpacket", nil, &net.UnixAddr{Name: dir + "/s", Net: "unixpacket"})
	if err != nil {
		t.Fatal(err)
	}
	mac, _ := net.ParseMAC("5a:94:ef:e4:0c:ee")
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
	go ch.pump()
	l, err := gonet.ListenTCP(s, tcpip.FullAddress{NIC: 1, Port: 5555}, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			c, e := l.Accept()
			if e != nil {
				return
			}
			go func() { _, _ = io.Copy(c, c) }()
		}
	}()
	time.Sleep(200 * time.Millisecond)
	// 端口被别的程序占着：只返回错误，网络照常（下面同一个 vn 还能转发）
	busy, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	local := busy.Addr().String()
	if err := vn.Expose(types.TCP, local, "192.168.127.2:5555"); err == nil {
		t.Fatal("端口被占应当报错")
	}
	_ = busy.Close()
	if err := vn.Expose(types.TCP, local, "192.168.127.2:5555"); err != nil {
		t.Fatal(err)
	}
	c, err := net.DialTimeout("tcp", local, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	_ = c.SetDeadline(time.Now().Add(5 * time.Second))
	_, _ = c.Write([]byte("CNXN"))
	b := make([]byte, 4)
	if _, err := io.ReadFull(c, b); err != nil || string(b) != "CNXN" {
		t.Fatal(err, string(b))
	}
	// 数据多的时候：每个方向 6 MB，内容一个字节都不能差。假客户机每个段都查校验和，切段切错了这里就不通
	for i := 0; i < 2; i++ {
		c, err := net.DialTimeout("tcp", local, 3*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		_ = c.SetDeadline(time.Now().Add(60 * time.Second))
		big := make([]byte, 6<<20+12345)
		rand.New(rand.NewSource(7)).Read(big)
		go func() {
			for p := big; len(p) > 0; { // 一次写多少都有：奇数的、比一帧小的
				n := min(len(p), 1+rand.Intn(200000))
				_, _ = c.Write(p[:n])
				p = p[n:]
			}
		}()
		got := make([]byte, len(big))
		if n, err := io.ReadFull(c, got); err != nil || !bytes.Equal(got, big) {
			t.Fatal(i, n, err, "内容不对")
		}
		_ = c.Close()
	}
	// 同一条开两次
	if err := vn.Expose(types.TCP, local, "192.168.127.2:5555"); err == nil {
		t.Fatal("want error")
	}
	if err := vn.Unexpose(types.TCP, local); err != nil {
		t.Fatal(err)
	}
	if _, err := net.DialTimeout("tcp", local, time.Second); err == nil {
		t.Fatal("still open")
	}
}

// 换了网卡地址（-mac）：DHCP 仍然给 192.168.127.2，回的帧发到新地址；网关问 ARP 也认得它
func TestVmnetDhcpFollowsMac(t *testing.T) {
	for _, s := range []string{"5a:94:ef:e4:0c:ee", "02:1a:2b:3c:4d:5e"} {
		mac, _ := net.ParseMAC(s)
		vn, err := New(&types.Configuration{MTU: 1500, Subnet: "192.168.127.0/24", GatewayIP: "192.168.127.1",
			GatewayMacAddress: "5a:94:ef:e4:0c:dd", DHCPStaticLeases: map[string]string{"192.168.127.2": s}, Protocol: types.BessProtocol})
		if err != nil {
			t.Fatal(err)
		}
		dir := t.TempDir()
		ln, err := net.ListenUnix("unixpacket", &net.UnixAddr{Name: dir + "/s", Net: "unixpacket"})
		if err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		go func() {
			if c, e := ln.Accept(); e == nil {
				_ = vn.AcceptBess(ctx, c)
			}
		}()
		g, err := net.DialUnix("unixpacket", nil, &net.UnixAddr{Name: dir + "/s", Net: "unixpacket"})
		if err != nil {
			t.Fatal(err)
		}
		ip := &layers.IPv4{Version: 4, TTL: 64, Protocol: layers.IPProtocolUDP, SrcIP: net.IPv4zero.To4(), DstIP: net.IPv4bcast.To4()}
		udp := &layers.UDP{SrcPort: 68, DstPort: 67}
		_ = udp.SetNetworkLayerForChecksum(ip)
		b := gopacket.NewSerializeBuffer()
		if err := gopacket.SerializeLayers(b, gopacket.SerializeOptions{FixLengths: true, ComputeChecksums: true},
			&layers.Ethernet{SrcMAC: mac, DstMAC: layers.EthernetBroadcast, EthernetType: layers.EthernetTypeIPv4}, ip, udp,
			&layers.DHCPv4{Operation: layers.DHCPOpRequest, HardwareType: layers.LinkTypeEthernet, HardwareLen: 6, Xid: 7, ClientHWAddr: mac,
				Options: layers.DHCPOptions{layers.NewDHCPOption(layers.DHCPOptMessageType, []byte{byte(layers.DHCPMsgTypeDiscover)})}}); err != nil {
			t.Fatal(err)
		}
		if _, err := g.Write(b.Bytes()); err != nil {
			t.Fatal(err)
		}
		_ = g.SetReadDeadline(time.Now().Add(5 * time.Second))
		for buf := make([]byte, 2000); ; {
			n, err := g.Read(buf)
			if err != nil {
				t.Fatal("没等到 DHCP 的回复", err)
			}
			p := gopacket.NewPacket(buf[:n], layers.LayerTypeEthernet, gopacket.Default)
			d, ok := p.Layer(layers.LayerTypeDHCPv4).(*layers.DHCPv4)
			if !ok {
				continue
			}
			if !d.YourClientIP.Equal(net.IPv4(192, 168, 127, 2)) || !bytes.Equal(d.ClientHWAddr, mac) {
				t.Fatalf("分到 %v", d.YourClientIP)
			}
			break
		}
		_ = g.Close()
	}
}

type fakeLink struct {
	c   *net.UnixConn
	mac tcpip.LinkAddress
	d   stack.NetworkDispatcher
	mtu uint32

	vnet bool         // 和 vmnet 说好了 vnet=1：每帧前面有 10 字节的 virtio_net_hdr
	big  atomic.Int32 // 收到过的最大一帧
}

func (f *fakeLink) MTU() uint32                      { return 1500 }
func (f *fakeLink) SetMTU(m uint32)                  {}
func (f *fakeLink) MaxHeaderLength() uint16          { return header.EthernetMinimumSize }
func (f *fakeLink) LinkAddress() tcpip.LinkAddress   { return f.mac }
func (f *fakeLink) SetLinkAddress(tcpip.LinkAddress) {}
func (f *fakeLink) Capabilities() stack.LinkEndpointCapabilities {
	if f.vnet { // 一大段的校验和没有算
		return stack.CapabilityResolutionRequired | stack.CapabilityRXChecksumOffload
	}
	return stack.CapabilityResolutionRequired
}
func (f *fakeLink) Attach(d stack.NetworkDispatcher)        { f.d = d }
func (f *fakeLink) IsAttached() bool                        { return f.d != nil }
func (f *fakeLink) Wait()                                   {}
func (f *fakeLink) Close()                                  {}
func (f *fakeLink) SetOnCloseAction(func())                 {}
func (f *fakeLink) ARPHardwareType() header.ARPHardwareType { return header.ARPHardwareEther }
func (f *fakeLink) ParseHeader(*stack.PacketBuffer) bool    { return true }
func (f *fakeLink) AddHeader(p *stack.PacketBuffer) {
	e := header.Ethernet(p.LinkHeader().Push(header.EthernetMinimumSize))
	e.Encode(&header.EthernetFields{SrcAddr: f.mac, DstAddr: p.EgressRoute.RemoteLinkAddress, Type: p.NetworkProtocolNumber})
}
func (f *fakeLink) WritePackets(l stack.PacketBufferList) (int, tcpip.Error) {
	n := 0
	for _, p := range l.AsSlice() {
		b := p.ToView().AsSlice()
		if f.vnet {
			b = append(make([]byte, 10, 10+len(b)), b...)
		}
		if _, err := f.c.Write(b); err == nil {
			n++
		}
	}
	return n, nil
}
func (f *fakeLink) pump() {
	b := make([]byte, 65536+10)
	head := 0
	if f.vnet {
		head = 10
	}
	for {
		n, e := f.c.Read(b)
		if e != nil {
			return
		}
		if n < head {
			continue
		}
		f.big.Store(max(f.big.Load(), int32(n-head)))
		pk := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(append([]byte(nil), b[head:n]...))})
		h, ok := pk.LinkHeader().Consume(header.EthernetMinimumSize)
		if ok {
			f.d.DeliverNetworkPacket(header.Ethernet(h).Type(), pk)
		}
		pk.DecRef()
	}
}
