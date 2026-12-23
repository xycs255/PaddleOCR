package virtualnetwork

import (
	"context"
	"io"
	"net"
	"testing"
	"time"

	"github.com/containers/gvisor-tap-vsock/pkg/types"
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
		c, e := ln.Accept()
		if e == nil {
			_ = vn.AcceptBess(ctx, c)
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

type fakeLink struct {
	c   *net.UnixConn
	mac tcpip.LinkAddress
	d   stack.NetworkDispatcher
	mtu uint32
}

func (f *fakeLink) MTU() uint32                      { return 1500 }
func (f *fakeLink) SetMTU(m uint32)                  {}
func (f *fakeLink) MaxHeaderLength() uint16          { return header.EthernetMinimumSize }
func (f *fakeLink) LinkAddress() tcpip.LinkAddress   { return f.mac }
func (f *fakeLink) SetLinkAddress(tcpip.LinkAddress) {}
func (f *fakeLink) Capabilities() stack.LinkEndpointCapabilities {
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
		if _, err := f.c.Write(p.ToView().AsSlice()); err == nil {
			n++
		}
	}
	return n, nil
}
func (f *fakeLink) pump() {
	b := make([]byte, 65536)
	for {
		n, e := f.c.Read(b)
		if e != nil {
			return
		}
		pk := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(append([]byte(nil), b[:n]...))})
		h, ok := pk.LinkHeader().Consume(header.EthernetMinimumSize)
		if ok {
			f.d.DeliverNetworkPacket(header.Ethernet(h).Type(), pk)
		}
		pk.DecRef()
	}
}
