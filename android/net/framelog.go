package main

// 诊断用：记录虚拟机网卡收发的以太网帧（前若干个逐个记，之后只计数），
// 并定期报告 gVisor 网络栈的丢包类计数。用来查「虚拟机发了包、vmnet 一个都没回」这类问题。

import (
	"bytes"
	"encoding/hex"
	"fmt"
	"net"
	"reflect"
	"sort"
	"strings"
	"sync"
	"sync/atomic"

	"github.com/containers/gvisor-tap-vsock/pkg/tap"
	"github.com/containers/gvisor-tap-vsock/pkg/virtualnetwork"
	"github.com/google/gopacket"
	"github.com/google/gopacket/layers"
	log "github.com/sirupsen/logrus"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/checksum"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

const (
	frameLogEach = 12 // 每个方向逐个记录的帧数
	frameHexMax  = 1  // 虚拟机发出的 IPv4 帧，前几个附带十六进制原文（方便在云端重放）
)

// loggedConn 包住虚拟机网卡的连接，Read 是虚拟机发出的帧，Write 是发给虚拟机的帧。
type loggedConn struct {
	*tap.VmnetConn
	in, out, hexDone atomic.Int32
}

func (c *loggedConn) Read(b []byte) (int, error) {
	n, err := c.VmnetConn.Read(b)
	if n > 0 {
		if k := c.in.Add(1); k <= frameLogEach {
			frame := b[:n]
			log.Infof("帧 虚拟机→ #%d %s", k, describe(frame, c.RxPartial()))
			if len(frame) >= 14 && layers.EthernetType(uint16(frame[12])<<8|uint16(frame[13])) == layers.EthernetTypeIPv4 && c.hexDone.Add(1) <= frameHexMax {
				h := frameHex(frame)
				for i := 0; i < len(h); i += 240 {
					log.Infof("帧 #%d 原文 %s", k, h[i:min(i+240, len(h))])
				}
			}
		}
	}
	return n, err
}

func (c *loggedConn) Write(b []byte) (int, error) {
	if k := c.out.Add(1); k <= frameLogEach {
		log.Infof("帧 →虚拟机 #%d %s", k, describeFrame(b))
	}
	return c.VmnetConn.Write(b)
}

// WriteGSO 是一大段（offload_patch.go）：只记头几个，算一个
func (c *loggedConn) WriteGSO(pkt *stack.PacketBuffer) error {
	if k := c.out.Add(1); k <= frameLogEach {
		b := pkt.ToView().AsSlice()
		log.Infof("帧 →虚拟机 #%d %s", k, describe(b[:min(len(b), 1514)], true))
	}
	return c.VmnetConn.WriteGSO(pkt)
}

// 日志里不写虚拟机网卡的地址，只写是谁
func macName(m net.HardwareAddr) string {
	switch {
	case m.String() == gatewayMAC:
		return "网关"
	case m.String() == "ff:ff:ff:ff:ff:ff":
		return "广播"
	case len(m) == 6 && m[0]&1 != 0:
		return "组播"
	}
	return "虚拟机"
}

// 十六进制原文，发送方的网卡地址（帧头、DHCP 里各有几处）换成 0。长度不变；DHCP 的 UDP 校验和因此和原文对不上，
// 对不对看上一行 describeFrame 写的，它按没换过的算
func frameHex(b []byte) string {
	if len(b) < 14 {
		return hex.EncodeToString(b)
	}
	return hex.EncodeToString(bytes.ReplaceAll(b, b[6:12], make([]byte, 6)))
}

// 按网卡地址拼的（中间是 ff:fe）本地地址和对应的组播地址，后半段就是网卡的地址
func ip6Name(ip net.IP) string {
	if len(ip) == net.IPv6len && (ip[11] == 0xff && ip[12] == 0xfe || ip[0] == 0xff && ip[11] == 1 && ip[12] == 0xff) {
		return ip.Mask(net.CIDRMask(64, 128)).String() + "…"
	}
	return ip.String()
}

func describeFrame(b []byte) string { return describe(b, false) }

// partial：校验和还没算、或者只截了一大段的开头，这两样对不上是正常的，不说它们错
func describe(b []byte, partial bool) string {
	var sb strings.Builder
	fmt.Fprintf(&sb, "%d字节", len(b))
	p := gopacket.NewPacket(b, layers.LayerTypeEthernet, gopacket.Default)
	if eth, ok := p.Layer(layers.LayerTypeEthernet).(*layers.Ethernet); ok {
		fmt.Fprintf(&sb, " %s→%s", macName(eth.SrcMAC), macName(eth.DstMAC))
	}
	if ip, ok := p.Layer(layers.LayerTypeIPv4).(*layers.IPv4); ok {
		fmt.Fprintf(&sb, " IPv4 %s→%s 协议%d tos=%#x 标志=%s ttl=%d", ip.SrcIP, ip.DstIP, ip.Protocol, ip.TOS, ip.Flags, ip.TTL)
		ipb := header.IPv4(b[14:])
		if len(ipb) >= header.IPv4MinimumSize {
			if !ipb.IsChecksumValid() {
				sb.WriteString(" IP校验和错")
			}
			if int(ipb.TotalLength()) > len(ipb) && !partial {
				fmt.Fprintf(&sb, " IP长度%d>实际%d", ipb.TotalLength(), len(ipb))
			}
			if ipb.Protocol() == uint8(header.UDPProtocolNumber) && int(ipb.HeaderLength())+header.UDPMinimumSize <= len(ipb) && int(ipb.TotalLength()) <= len(ipb) {
				u := header.UDP(ipb[ipb.HeaderLength():ipb.TotalLength()])
				if partial {
					sb.WriteString(" 校验和没算")
				} else if u.Checksum() != 0 && int(u.Length()) == len(u) {
					pc := checksum.Checksum(u.Payload(), 0)
					if !u.IsChecksumValid(ipb.SourceAddress(), ipb.DestinationAddress(), pc) {
						sb.WriteString(" UDP校验和错")
					}
				} else if int(u.Length()) != len(u) {
					fmt.Fprintf(&sb, " UDP长度%d≠%d", u.Length(), len(u))
				}
			}
		}
	}
	if ip, ok := p.Layer(layers.LayerTypeIPv6).(*layers.IPv6); ok {
		fmt.Fprintf(&sb, " IPv6 %s→%s 下一层%d", ip6Name(ip.SrcIP), ip6Name(ip.DstIP), ip.NextHeader)
	}
	if a, ok := p.Layer(layers.LayerTypeARP).(*layers.ARP); ok {
		fmt.Fprintf(&sb, " ARP op=%d %s 问 %s", a.Operation, net.IP(a.SourceProtAddress), net.IP(a.DstProtAddress))
	}
	if u, ok := p.Layer(layers.LayerTypeUDP).(*layers.UDP); ok {
		fmt.Fprintf(&sb, " UDP %d→%d", u.SrcPort, u.DstPort)
	}
	if t, ok := p.Layer(layers.LayerTypeTCP).(*layers.TCP); ok {
		fmt.Fprintf(&sb, " TCP %d→%d", t.SrcPort, t.DstPort)
	}
	if d, ok := p.Layer(layers.LayerTypeDHCPv4).(*layers.DHCPv4); ok {
		mt := "?"
		for _, o := range d.Options {
			if o.Type == layers.DHCPOptMessageType && len(o.Data) == 1 {
				mt = layers.DHCPMsgType(o.Data[0]).String()
			}
		}
		fmt.Fprintf(&sb, " DHCP %s xid=%#x 广播位=%v", mt, d.Xid, d.Flags&0x8000 != 0)
	}
	if ic, ok := p.Layer(layers.LayerTypeICMPv6).(*layers.ICMPv6); ok {
		fmt.Fprintf(&sb, " ICMPv6 %s", ic.TypeCode)
	}
	if el := p.ErrorLayer(); el != nil {
		fmt.Fprintf(&sb, " 解析错：%v", el.Error())
	}
	return sb.String()
}

// 丢包类计数：名字里带这些词、且不为 0 的 gVisor 统计项
var dropWords = []string{"Malformed", "Invalid", "Drop", "Error", "Checksum", "Unknown", "Fail", "Unreachable", "Rejected", "Disabled"}

type statWatcher struct {
	mu   sync.Mutex
	last string
}

func (w *statWatcher) report(vn *virtualnetwork.VirtualNetwork) {
	stats := vn.GVisorStats()
	var items []string
	walkStats("", reflect.ValueOf(stats), func(name string, v uint64) {
		if v == 0 {
			return
		}
		for _, word := range dropWords {
			if strings.Contains(name, word) {
				items = append(items, fmt.Sprintf("%s=%d", name, v))
				return
			}
		}
	})
	sort.Strings(items)
	s := strings.Join(items, " ")
	w.mu.Lock()
	defer w.mu.Unlock()
	if s != w.last {
		w.last = s
		if s == "" {
			s = "无"
		}
		log.Infof("网络栈丢包计数：%s", s)
	}
}

func walkStats(prefix string, v reflect.Value, f func(string, uint64)) {
	if v.Kind() == reflect.Pointer {
		if v.IsNil() {
			return
		}
		if c, ok := v.Interface().(*tcpip.StatCounter); ok {
			f(prefix, c.Value())
			return
		}
		v = v.Elem()
	}
	if v.Kind() != reflect.Struct {
		return
	}
	for i := 0; i < v.NumField(); i++ {
		if !v.Type().Field(i).IsExported() {
			continue
		}
		name := v.Type().Field(i).Name
		if prefix != "" {
			name = prefix + "." + name
		}
		walkStats(name, v.Field(i), f)
	}
}
