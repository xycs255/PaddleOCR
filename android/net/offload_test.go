package tap

import (
	"bytes"
	"encoding/binary"
	"math/rand"
	"net"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/checksum"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

// build.sh test 复制进 pkg/tap。一头是 VmnetConn，另一头当虚拟机
func pair(t *testing.T) (*VmnetConn, *net.UnixConn) {
	t.Helper()
	a := &net.UnixAddr{Name: t.TempDir() + "/s", Net: "unixpacket"}
	ln, err := net.ListenUnix("unixpacket", a)
	if err != nil {
		t.Fatal(err)
	}
	g, err := net.DialUnix("unixpacket", nil, a)
	if err != nil {
		t.Fatal(err)
	}
	c, err := ln.AcceptUnix()
	if err != nil {
		t.Fatal(err)
	}
	v, err := NewVmnetConn(c)
	if err != nil {
		t.Fatal(err)
	}
	_ = ln.Close()
	t.Cleanup(func() { _ = v.Close(); _ = g.Close() })
	_ = g.SetDeadline(time.Now().Add(20 * time.Second))
	return v, g
}

const optLen = 12 // 时间戳

// gvisor 交下来的一大段：TCP 校验和里只有伪头
func gsoPacket(data []byte, mss int, flags header.TCPFlags, cuts func(left int) int) *stack.PacketBuffer {
	src, dst := tcpip.AddrFrom4([4]byte{192, 168, 127, 254}), tcpip.AddrFrom4([4]byte{192, 168, 127, 2})
	var b buffer.Buffer
	for p := data; len(p) > 0; {
		n := min(cuts(len(p)), len(p))
		_ = b.Append(buffer.NewViewWithData(p[:n]))
		p = p[n:]
	}
	pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{ReserveHeaderBytes: 100, Payload: b})
	th := header.TCP(pkt.TransportHeader().Push(header.TCPMinimumSize + optLen))
	th.Encode(&header.TCPFields{SrcPort: 80, DstPort: 5000, SeqNum: 0xfffff000, AckNum: 77, DataOffset: header.TCPMinimumSize + optLen, Flags: flags, WindowSize: 1000})
	copy(th[header.TCPMinimumSize:], []byte{1, 1, 8, 10, 1, 2, 3, 4, 5, 6, 7, 8})
	th.SetChecksum(header.PseudoHeaderChecksum(header.TCPProtocolNumber, src, dst, uint16(len(th)+len(data))))
	ih := header.IPv4(pkt.NetworkHeader().Push(header.IPv4MinimumSize))
	ih.Encode(&header.IPv4Fields{TotalLength: uint16(len(ih) + len(th) + len(data)), ID: 0xfffe, TTL: 64, Protocol: 6, SrcAddr: src, DstAddr: dst})
	ih.SetChecksum(^ih.CalculateChecksum())
	header.Ethernet(pkt.LinkHeader().Push(header.EthernetMinimumSize)).Encode(&header.EthernetFields{SrcAddr: "\x5a\x94\xef\xe4\x0c\xdd", DstAddr: "\x02\x00\x00\x00\x00\x01", Type: header.IPv4ProtocolNumber})
	pkt.GSOOptions = stack.GSO{Type: stack.GSOTCPv4, NeedsCsum: true, CsumOffset: header.TCPChecksumOffset, MSS: uint16(mss), L3HdrLen: header.IPv4MinimumSize, MaxSize: gsoMax}
	return pkt
}

// 查一帧，返回里面的数据
func checkFrame(t *testing.T, f []byte, id uint16, seq uint32) ([]byte, header.TCPFlags) {
	t.Helper()
	ih := header.IPv4(f[header.EthernetMinimumSize:])
	if !ih.IsValid(len(ih)) || int(ih.TotalLength()) != len(ih) || !ih.IsChecksumValid() || ih.ID() != id {
		t.Fatalf("IP 头不对：长度 %d/%d id %#x≠%#x", ih.TotalLength(), len(ih), ih.ID(), id)
	}
	th := header.TCP(ih.Payload())
	d := th.Payload()
	if !th.IsChecksumValid(ih.SourceAddress(), ih.DestinationAddress(), checksum.Checksum(d, 0), uint16(len(d))) {
		t.Fatal("TCP 校验和不对")
	}
	if th.SequenceNumber() != seq || th.AckNumber() != 77 || th.DataOffset() != header.TCPMinimumSize+optLen {
		t.Fatalf("TCP 头不对：序号 %#x≠%#x", th.SequenceNumber(), seq)
	}
	return d, th.Flags()
}

func TestVmnetGSOCuts(t *testing.T) {
	v, g := pair(t)
	r := rand.New(rand.NewSource(1))
	for _, c := range []struct{ size, mss int }{{0, 1448}, {1, 1448}, {1447, 1448}, {1448, 1448}, {1449, 1448}, {2896, 1448}, {30001, 1447}, {gsoMax - 66, 1448}, {5000, 1000}, {gsoMax - 66, 88}, {128 * 100, 100}} {
		for name, cuts := range map[string]func(int) int{
			"一整块": func(n int) int { return n }, "碎的": func(int) int { return 1 + r.Intn(3000) }, "很碎": func(int) int { return 1 + r.Intn(40) }} {
			data := make([]byte, c.size)
			r.Read(data)
			pkt := gsoPacket(data, c.mss, header.TCPFlagAck|header.TCPFlagPsh|header.TCPFlagFin, cuts)
			res := make(chan error, 1)
			go func() { res <- v.WriteGSO(pkt); pkt.DecRef() }() // 帧多过对面的缓冲时会等
			var got []byte
			b := make([]byte, 65536)
			n := max((c.size+c.mss-1)/c.mss, 1)
			for i := 0; i < n; i++ {
				l, err := g.Read(b)
				if err != nil {
					t.Fatal(c, name, i, err)
				}
				if l > 14+20+32+c.mss {
					t.Fatalf("第 %d 帧太大：%d", i, l)
				}
				d, fl := checkFrame(t, b[:l], 0xfffe+uint16(i), 0xfffff000+uint32(i*c.mss))
				want := header.TCPFlags(header.TCPFlagAck)
				if i == n-1 { // PSH、FIN 只在最后一帧
					want |= header.TCPFlagPsh | header.TCPFlagFin
				}
				if fl != want {
					t.Fatalf("第 %d 帧的标志 %v", i, fl)
				}
				got = append(got, d...)
			}
			if err := <-res; err != nil || !bytes.Equal(got, data) {
				t.Fatal(c, name, err, "内容不对")
			}
		}
	}
}

// 虚拟机先问；答应了以后，每帧前面 10 字节的头，一大段不切
func TestVmnetVnet(t *testing.T) {
	v, g := pair(t)
	in := make(chan []byte, 4)
	go func() {
		b := make([]byte, 128<<10)
		for {
			n, err := v.Read(b)
			if err != nil {
				close(in)
				return
			}
			in <- append(append([]byte(nil), b[:n]...), map[bool]byte{true: 1}[v.RxPartial()])
		}
	}()
	b := make([]byte, 70000)
	_, _ = g.Write([]byte(vnetHello))
	if n, err := g.Read(b); err != nil || string(b[:n]) != vnetHello {
		t.Fatal(err, b[:n])
	}
	// 虚拟机 → vmnet：头去掉，60 KB 的也收得下；空的跳过
	big := bytes.Repeat([]byte("abcdefg"), 8600)
	_, _ = g.Write(make([]byte, vnetLen))
	_, _ = g.Write(append([]byte{1, 1, 66, 0, 0xa8, 5, 34, 0, 16, 0}, big...))
	if d := <-in; !bytes.Equal(d[:len(d)-1], big) || d[len(d)-1] != 1 {
		t.Fatal("收到的不对", len(d))
	}
	_, _ = g.Write(append(make([]byte, vnetLen), "plain"...))
	if d := <-in; string(d) != "plain\x00" {
		t.Fatalf("%q", d)
	}
	// 和问话长得一样的帧，说好以后就是普通的帧
	_, _ = g.Write(append(make([]byte, vnetLen), vnetHello...))
	if d := <-in; string(d) != vnetHello+"\x00" {
		t.Fatalf("%q", d)
	}
	// vmnet → 虚拟机
	if n, err := v.Write([]byte("small")); n != 5 || err != nil {
		t.Fatal(n, err)
	}
	if n, err := g.Read(b); err != nil || !bytes.Equal(b[:n], append(make([]byte, vnetLen), "small"...)) {
		t.Fatal(err, b[:n])
	}
	for _, c := range [][2]int{{100, 7777}, {50000, 7777}, {50000, 5}} { // 最后一个碎成一万块：要先拼起来
		size := c[0]
		data := bytes.Repeat([]byte{'x'}, size)
		pkt := gsoPacket(data, 1448, header.TCPFlagAck, func(n int) int { return c[1] })
		if err := v.WriteGSO(pkt); err != nil {
			t.Fatal(err)
		}
		n, err := g.Read(b)
		h := b[:vnetLen]
		le := binary.LittleEndian.Uint16
		if err != nil || n != vnetLen+66+size || h[0] != vnetNeedsCsum || le(h[6:]) != 34 || le(h[8:]) != 16 || !bytes.Equal(b[vnetLen+66:n], data) {
			t.Fatal(size, n, err, h)
		}
		if big := size > 1448; big != (h[1] == vnetTCPv4) || big && (le(h[2:]) != 66 || le(h[4:]) != 1448) {
			t.Fatal(size, h)
		}
		if want := pkt.ToView().AsSlice(); !bytes.Equal(b[vnetLen:n], want) {
			t.Fatal("帧被改过了")
		}
		pkt.DecRef()
	}
	_ = g.Close()
	if _, ok := <-in; ok {
		t.Fatal("对面关了还在收")
	}
}

// 关着时说不；老内核不问，第一帧照收
func TestVmnetVnetOffAndOld(t *testing.T) {
	b := make([]byte, 100)
	VmnetVnet = false
	v, g := pair(t)
	_, _ = g.Write([]byte(vnetHello))
	_, _ = g.Write([]byte("frame"))
	n, err := v.Read(b)
	VmnetVnet = true
	if err != nil || string(b[:n]) != "frame" {
		t.Fatal(err, b[:n])
	}
	if n, err := g.Read(b); err != nil || string(b[:n]) != vnetNo {
		t.Fatal(err, b[:n])
	}
	v, g = pair(t)
	for _, s := range []string{"frame", vnetHello} { // 只有第一个包算问话
		_, _ = g.Write([]byte(s))
		if n, err := v.Read(b); err != nil || string(b[:n]) != s {
			t.Fatal(err, b[:n])
		}
	}
	_, _ = v.Write([]byte("out"))
	if n, err := g.Read(b); err != nil || string(b[:n]) != "out" {
		t.Fatal(err, b[:n])
	}
}

// 网关的广播（ARP）发给所有连着的网卡，不管那边说好了没有。它抢在答复前面，内核就当成答非所问、退回一帧一帧；
// 抢在答复之后、换写法之前，那一帧就少了头。所以刚连上、虚拟机还没出声时一帧也不发，答复一定最先到
func TestVmnetAnswerComesFirst(t *testing.T) {
	defer func() { VmnetVnet = true }()
	for i := 0; i < 200; i++ {
		VmnetVnet = i%2 == 0
		v, g := pair(t)
		stop, done := make(chan struct{}), make(chan struct{})
		go func() {
			defer close(done)
			for {
				select {
				case <-stop:
					return
				default:
				}
				if n, err := v.Write([]byte("broadcast")); err == nil && n != 9 {
					t.Error("写了多少说错了", n)
				}
			}
		}()
		go func() { _, _ = v.Read(make([]byte, 100)) }()
		if i%3 == 0 {
			time.Sleep(100 * time.Microsecond)
		}
		_, _ = g.Write([]byte(vnetHello))
		b := make([]byte, 100)
		want, frame := vnetHello, string(make([]byte, vnetLen))+"broadcast"
		if !VmnetVnet {
			want, frame = vnetNo, "broadcast"
		}
		for k := 0; k < 20; k++ {
			n, err := g.Read(b)
			if err != nil || string(b[:n]) != want {
				t.Fatalf("第 %d 次第 %d 个：%q %v", i, k, b[:n], err)
			}
			want = frame
		}
		close(stop)
		_ = g.Close()
		<-done
	}
}

// Wi-Fi 关掉时网卡正堵着：发到一半的一大段要马上出错返回。它拿着 Switch.writeLock，不返回的话，再打开的网卡一帧也收不到
func TestVmnetCloseWhileFull(t *testing.T) {
	for _, vnet := range []bool{false, true} {
		v, g := pair(t)
		if vnet {
			go func() { _, _ = v.Read(make([]byte, 100)) }()
			_, _ = g.Write([]byte(vnetHello))
			_, _ = g.Read(make([]byte, 100))
		}
		res := make(chan error, 1)
		go func() {
			for { // 没人收：发满了就停在里面
				pkt := gsoPacket(make([]byte, 60000), 1448, header.TCPFlagAck, func(n int) int { return n })
				err := v.WriteGSO(pkt)
				pkt.DecRef()
				if err != nil {
					res <- err
					return
				}
			}
		}()
		select {
		case err := <-res:
			t.Fatal("还没关就出错", err)
		case <-time.After(200 * time.Millisecond):
		}
		_ = g.Close()
		select {
		case <-res:
		case <-time.After(5 * time.Second):
			t.Fatal("网卡关了还堵着，vnet=", vnet)
		}
	}
}
