package tap

// vmnet 编译时复制进 gvisor-tap-vsock 的 pkg/tap：让「手机 → 虚拟机」不再一帧一帧地算、一帧一次系统调用。
//
// 原来：gVisor 每个 1460 字节的段走一遍 TCP、IP、网卡，拷成一整帧，一次 write()。虚拟机那头每一帧收一个 SIGIO。
// 现在（VmnetGSO）：告诉 gVisor 网卡会自己切段（GSO），它一次交下来最多 64 KB 的一大段，只算一遍；切成一帧一帧、补校验和
// 在这里做，头和数据分开放、不再拷贝，一次 sendmmsg 全发出去。线上的帧和原来一样大，虚拟机的内核不用改。
//
// 虚拟机的内核带补丁 0186、vec0 里有 vnet=1 时更进一步：每帧前面有 10 字节的 virtio_net_hdr，一大段不切，整个交过去，
// 校验和也不算（同一台手机的内存里拷来拷去，没有会出错的线）。反方向也一样：虚拟机一次交上来最多 64 KB。
// 用不用由虚拟机先问（vnetHello），我们答应了才算；老内核不问，就和原来一样。网卡的 MTU 一直是 1500。

import (
	"bytes"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"sync/atomic"
	"syscall"
	"time"
	"unsafe"

	log "github.com/sirupsen/logrus"
	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/tcpip/checksum"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

// 两个开关，main 在建网络之前定好，之后不改
var (
	VmnetGSO  = true // 一次交一大段，这里切
	VmnetVnet = true // 虚拟机来问时答应 vnet=1
)

const (
	// 虚拟机内核（补丁 0186）连上以后发的第一个包，我们原样回一个。比以太网帧头还短：不认识它的老 vmnet 当坏帧扔掉
	vnetHello = "UMVNET1\n"
	vnetNo    = "UMVNET0\n" // 不肯：那边马上照旧一帧一帧来，不用等
	vnetLen   = 10          // struct virtio_net_hdr，本机字节序；这里只有小端的机器

	vnetNeedsCsum = 1 // VIRTIO_NET_HDR_F_NEEDS_CSUM
	vnetTCPv4     = 1 // VIRTIO_NET_HDR_GSO_TCPV4

	vnetWait = time.Second // 内核等答复也是这么久

	// 一大段最多多大：连以太网头不超过 64 KB，也不超过虚拟机给一帧备的 65536 字节
	gsoMax = 65000
	// 一次 sendmmsg 最多几帧。平时一大段是 gsoMax / 1448 = 45 帧；虚拟机里的程序能把 MSS 设得很小，那就分几次
	batchMax = 64
	hdrMax   = 14 + 20 + 60 // 以太网、IP（gVisor 不带选项）、TCP（带满选项）
	// 数据碎成这么多块以上就先拼起来：一次 sendmsg 最多 1024 块（UIO_MAXIOV），多了整个网卡会断
	pieceMax = 512
)

// GSOMaxSize、SupportedGSO：stack.GSOEndpoint
func (e *LinkEndpoint) GSOMaxSize() uint32 { return gsoMax }

func (e *LinkEndpoint) SupportedGSO() stack.SupportedGSO {
	if VmnetGSO {
		return stack.HostGSOSupported
	}
	return stack.GSONotSupported
}

// VmnetConn 包住虚拟机网卡的连接：说好 vnet=1 以后，Read 去掉每帧前面的头，写的时候加上。
type VmnetConn struct {
	net.Conn
	raw syscall.RawConn

	vnet  atomic.Bool
	ready atomic.Bool   // 收到过第一个包、怎么收发已经定了。见 Write
	born  time.Time     // 什么时候连上的
	rxh   [vnetLen]byte // 只有 Read 用

	// 下面的只在 Switch.writeLock 里用
	hdrs [batchMax * hdrMax]byte
	iov  []unix.Iovec
	msgs [batchMax]mmsghdr
	big  [vnetLen + hdrMax]byte
}

type mmsghdr struct {
	hdr unix.Msghdr
	n   uint32
	_   [4]byte
}

func NewVmnetConn(c *net.UnixConn) (*VmnetConn, error) {
	r, err := c.SyscallConn()
	if err != nil {
		return nil, err
	}
	return &VmnetConn{Conn: c, raw: r, born: time.Now()}, nil
}

// roomy：一大段放得进这种 socket 的发送缓冲（Linux 默认 208 KB）。放不进时 sendmsg 说 EMSGSIZE，整个网卡就断了。
// 虚拟机那头是同一个手机、同一种 socket，用的是同一个默认值
func (c *VmnetConn) roomy() bool {
	n := 0
	_ = c.raw.Control(func(fd uintptr) { n, _ = unix.GetsockoptInt(int(fd), unix.SOL_SOCKET, unix.SO_SNDBUF) })
	return n >= 2*65536
}

// RxPartial：刚 Read 到的这一帧校验和还没算（虚拟机知道不用算）。和 Read 在同一个线程里问
func (c *VmnetConn) RxPartial() bool { return c.vnet.Load() && c.rxh[0]&vnetNeedsCsum != 0 }

// Read 收一帧
func (c *VmnetConn) Read(b []byte) (int, error) {
	for {
		if c.vnet.Load() {
			if n, err := c.readv(b); n > 0 || err != nil {
				return n, err
			}
			continue // 空的
		}
		n, err := c.Conn.Read(b)
		if err != nil || c.ready.Load() {
			return n, err
		}
		if string(b[:n]) != vnetHello {
			c.ready.Store(true)
			return n, nil
		}
		// 先答，再放别人写：答复一定是第一个包。那边得了答复就按新的发，下一个 Read 已经是新的读法
		if VmnetVnet && c.roomy() {
			_, err = c.Conn.Write([]byte(vnetHello))
			c.vnet.Store(true)
			log.Infof("网卡：和虚拟机说好一次收发一大段（vnet=1）")
		} else if VmnetVnet {
			_, err = c.Conn.Write([]byte(vnetNo))
			log.Infof("网卡：虚拟机问能不能一次收发一大段，手机的 socket 缓冲太小，不用")
		} else {
			_, err = c.Conn.Write([]byte(vnetNo))
			log.Infof("网卡：虚拟机问能不能一次收发一大段，这次关着")
		}
		c.ready.Store(true)
		if err != nil {
			return 0, err
		}
	}
}

// readv 收一帧带头的，头收到别处，不用再把 64 KB 往前挪。头里说的「校验和没算」「这是一大段」都不用管：
// 我们的网卡本来就不查校验和（CapabilityRXChecksumOffload），gVisor 收多大的段都行
func (c *VmnetConn) readv(b []byte) (n int, err error) {
	bufs := [][]byte{c.rxh[:], b}
	rerr := c.raw.Read(func(fd uintptr) bool {
		for {
			if n, err = unix.Readv(int(fd), bufs); err != unix.EINTR {
				return err != unix.EAGAIN
			}
		}
	})
	if rerr != nil {
		return 0, rerr
	}
	if err != nil {
		return 0, err
	}
	if n == 0 {
		return 0, io.EOF
	}
	return max(n-vnetLen, 0), nil
}

// Write 发一帧没有 GSO 的（ARP、DHCP、UDP、SYN……，校验和都已经算好）。
// 网关的广播发给所有连着的网卡，也包括刚连上、还没说好的：那边在等答复，收到别的就当我们不认识 vnet=1。
// 它连地址都还没有，扔掉就好，ARP 会再问。一连上就问，所以过了 vnetWait 还不出声的就是不会问的
func (c *VmnetConn) Write(b []byte) (int, error) {
	if !c.ready.Load() && time.Since(c.born) < vnetWait {
		return len(b), nil
	}
	if !c.vnet.Load() {
		return c.Conn.Write(b)
	}
	n, err := c.Conn.Write(append(make([]byte, vnetLen, vnetLen+len(b)), b...))
	return max(n-vnetLen, 0), err
}

func addIov(iov []unix.Iovec, b []byte) []unix.Iovec {
	if len(b) == 0 {
		return iov
	}
	v := unix.Iovec{Base: &b[0]}
	v.SetLen(len(b))
	return append(iov, v)
}

// writeGSO 发一个带 GSOOptions 的 TCP/IPv4 段：hdr 是以太网 + IP + TCP 头（校验和里只有伪头），data 是数据。
func (c *VmnetConn) writeGSO(hdr []byte, data [][]byte, size int, gso stack.GSO) error {
	ipOff := header.EthernetMinimumSize
	tcpOff := ipOff + int(gso.L3HdrLen)
	mss := int(gso.MSS)
	if mss <= 0 {
		mss = max(size, 1)
	}
	if len(hdr) > hdrMax {
		return errors.New("TCP 段的头太长")
	}
	if len(data) > pieceMax {
		data = [][]byte{bytes.Join(data, nil)}
	}
	c.iov = c.iov[:0]
	if c.vnet.Load() {
		b := c.big[:vnetLen+len(hdr)]
		clear(b[:vnetLen])
		b[0] = vnetNeedsCsum
		if size > mss {
			b[1] = vnetTCPv4
			binary.LittleEndian.PutUint16(b[2:], uint16(len(hdr)))
			binary.LittleEndian.PutUint16(b[4:], uint16(mss))
		}
		binary.LittleEndian.PutUint16(b[6:], uint16(tcpOff))
		binary.LittleEndian.PutUint16(b[8:], gso.CsumOffset)
		copy(b[vnetLen:], hdr)
		c.iov = addIov(c.iov, b)
		for _, d := range data {
			c.iov = addIov(c.iov, d)
		}
		c.msgs[0] = mmsghdr{}
		c.msgs[0].hdr.Iov = &c.iov[0]
		c.msgs[0].hdr.SetIovlen(len(c.iov))
		return c.send(1)
	}

	n := max((size+mss-1)/mss, 1)
	ip0 := header.IPv4(hdr[ipOff:])
	tcp0 := header.TCP(hdr[tcpOff:])
	id, seq, flags := ip0.ID(), tcp0.SequenceNumber(), tcp0.Flags()
	// 头里除了序号、标志、长度、校验和，每帧都一样：先算好这一部分
	base := len(hdr) - ipOff
	pseudo := header.PseudoHeaderChecksum(header.TCPProtocolNumber, ip0.SourceAddress(), ip0.DestinationAddress(), 0)
	// iov 先留够地方：下面记着它里面的地址，不能搬家
	if need := 2*batchMax + len(data); cap(c.iov) < need {
		c.iov = make([]unix.Iovec, 0, need)
	}
	di, do := 0, 0
	for i := 0; i < n; i++ {
		k := i % batchMax
		seg := min(mss, size-i*mss)
		h := c.hdrs[k*hdrMax : k*hdrMax+len(hdr)]
		copy(h, hdr)
		first := len(c.iov)
		c.iov = addIov(c.iov, h)
		var sum uint16
		odd := false
		for left := seg; left > 0; {
			d := data[di][do:]
			if len(d) > left {
				d = d[:left]
			}
			if len(d) > 0 {
				s := checksum.Checksum(d, 0)
				if odd {
					s = s<<8 | s>>8
				}
				sum = checksum.Combine(sum, s)
				odd = odd != (len(d)&1 == 1)
				c.iov = addIov(c.iov, d)
			}
			do += len(d)
			left -= len(d)
			if do == len(data[di]) {
				di, do = di+1, 0
			}
		}
		ip := header.IPv4(h[ipOff:])
		ip.SetTotalLength(uint16(base + seg))
		ip.SetID(id + uint16(i))
		ip.SetChecksum(0)
		ip.SetChecksum(^ip.CalculateChecksum())
		tcp := header.TCP(h[tcpOff:])
		tcp.SetSequenceNumber(seq + uint32(i*mss))
		if i != n-1 {
			tcp.SetFlags(uint8(flags &^ (header.TCPFlagPsh | header.TCPFlagFin)))
		}
		tcp.SetChecksum(0)
		sum = checksum.Combine(sum, checksum.Combine(pseudo, uint16(len(tcp)+seg)))
		tcp.SetChecksum(^tcp.CalculateChecksum(sum))
		c.msgs[k] = mmsghdr{}
		c.msgs[k].hdr.Iov = &c.iov[first]
		c.msgs[k].hdr.SetIovlen(len(c.iov) - first)
		if k == batchMax-1 || i == n-1 {
			if err := c.send(k + 1); err != nil {
				return err
			}
			c.iov = c.iov[:0]
		}
	}
	return nil
}

// send 把 msgs 的前 n 个发完。那边收不过来（EAGAIN）就等到能写，和原来的 write() 一样：不丢，也不空转
func (c *VmnetConn) send(n int) error {
	defer clear(c.iov) // 别拖着已经还回去的缓冲
	done := 0
	var serr error
	err := c.raw.Write(func(fd uintptr) bool {
		for done < n {
			r, _, e := unix.Syscall6(unix.SYS_SENDMMSG, fd, uintptr(unsafe.Pointer(&c.msgs[done])), uintptr(n-done), unix.MSG_NOSIGNAL, 0, 0)
			switch e {
			case 0:
				done += int(r)
			case unix.EAGAIN:
				return false
			case unix.EINTR, unix.ENOBUFS:
				// ENOBUFS：上游遇到它也是接着试（gvisor-tap-vsock #367）
			default:
				serr = e
				return true
			}
		}
		return true
	})
	if err != nil {
		return err
	}
	return serr
}

// vmnetTx 顶替 Switch.tx：带 GSO 的走 writeGSO，别的照旧
func (e *Switch) vmnetTx(pkt *stack.PacketBuffer) error {
	g := pkt.GSOOptions
	if g.Type == stack.GSONone {
		return e.txPkt(pkt)
	}
	eth := header.Ethernet(pkt.LinkHeader().Slice())
	e.camLock.RLock()
	id, ok := e.cam[eth.DestinationAddress()]
	e.camLock.RUnlock()
	if !ok {
		return nil
	}
	e.connLock.Lock()
	conn, ok := e.conns[id]
	e.connLock.Unlock()
	if !ok {
		return nil
	}
	w, ok := conn.Conn.(gsoWriter)
	if !ok {
		return errors.New("这个连接不会切大段")
	}
	size := pkt.Size()
	e.writeLock.Lock()
	err := w.WriteGSO(pkt)
	e.writeLock.Unlock()
	if err != nil {
		e.disconnect(id, conn)
		return err
	}
	atomic.AddUint64(&e.Sent, uint64(size))
	return nil
}

type gsoWriter interface {
	WriteGSO(pkt *stack.PacketBuffer) error
}

// WriteGSO 在 Switch.writeLock 里调
func (c *VmnetConn) WriteGSO(pkt *stack.PacketBuffer) error {
	var h [128]byte
	hdr := append(append(append(h[:0], pkt.LinkHeader().Slice()...), pkt.NetworkHeader().Slice()...), pkt.TransportHeader().Slice()...)
	size := pkt.Data().Size()
	// 头和数据在同一串缓冲里：跳过头
	skip := len(hdr)
	all := pkt.AsSlices()
	for len(all) > 0 && skip >= len(all[0]) {
		skip -= len(all[0])
		all = all[1:]
	}
	if len(all) > 0 {
		all[0] = all[0][skip:]
	}
	return c.writeGSO(hdr, all, size, pkt.GSOOptions)
}
