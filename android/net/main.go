// vmnet：虚拟机的网络。在 App 里作为子进程运行，用 gVisor 的用户态网络栈（gvisor-tap-vsock）
// 当一台带 NAT 的路由器：虚拟机网卡（UML 内核 vector 驱动的 bess 传输）的以太网帧从 unix
// SOCK_SEQPACKET socket 进来，TCP/UDP 连接换成 App 自己的普通 socket 发出去，所以不需要 root。
//
// 虚拟网段（和 gvproxy 的默认一样）：
//
//	192.168.127.1    网关，也是 DHCP 和 DNS 服务器（DNS 先问手机的系统解析器，不行再问手机网络的 DNS 服务器，见 dns_patch.go）
//	192.168.127.2    虚拟机（DHCP 不看网卡地址，一律给它，见 dhcp_patch.go）
//	192.168.127.254  转到手机本机的 127.0.0.1
//
// 用法：libvmnet.so <socket 路径> [-mac 虚拟机网卡的地址] [-L [udp:]127.0.0.1:15555=192.168.127.2:5555]…
// -mac 和内核参数 vec0 里的 mac= 一样；不写就是 5a:94:ef:e4:0c:ee。日志里不写它。
// （-L 可以写多条：
// 手机本机的端口转进虚拟机，只能监听本机地址；开不了的只记日志，不影响上网）。标准输入每行一条命令：
// 「dns 地址,地址…」：手机当前网络的 DNS 服务器（「-」= 没有网络，「private」= 指定了私人 DNS）；
// 「metered 0」「metered 1」：手机当前的网络按不按流量计费（1 时 DHCP 的回复里带上安卓认得的标记）。标准输入关闭（App 退出或停止虚拟机）时自己退出。
package main

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net"
	"os"
	"strings"
	"time"

	"github.com/containers/gvisor-tap-vsock/pkg/services/dhcp"
	"github.com/containers/gvisor-tap-vsock/pkg/services/dns"
	"github.com/containers/gvisor-tap-vsock/pkg/services/forwarder"
	"github.com/containers/gvisor-tap-vsock/pkg/tap"
	"github.com/containers/gvisor-tap-vsock/pkg/types"
	"github.com/containers/gvisor-tap-vsock/pkg/virtualnetwork"
	log "github.com/sirupsen/logrus"
)

func main() {
	log.SetOutput(os.Stdout)
	log.SetFormatter(&log.TextFormatter{DisableTimestamp: true, DisableQuote: true})
	path, mac, forwards, tun, err := parseArgs(os.Args[1:])
	if err != nil {
		fmt.Fprintf(os.Stderr, "%v\n用法：vmnet <socket 路径> [-mac 地址] [-gso 0|1] [-vnet 0|1] [-bulk KB] [-L [udp:]127.0.0.1:端口=地址:端口]…\n", err)
		os.Exit(2)
	}
	tap.VmnetGSO, tap.VmnetVnet, forwarder.VmnetBulk = tun.gso, tun.vnet, tun.bulk
	if tun != defaultTuning {
		log.Infof("收发大段：切段 %v，vnet %v，拷贝块最大 %d KB", tun.gso, tun.vnet, tun.bulk>>10)
	}
	if err := run(path, mac, forwards); err != nil {
		log.Errorf("vmnet 退出：%v", err)
		os.Exit(1)
	}
}

// readCommands 读到标准输入关闭为止；不认识的行跳过
func readCommands(in io.Reader) {
	sc := bufio.NewScanner(in)
	for sc.Scan() {
		if l, ok := strings.CutPrefix(sc.Text(), "dns "); ok {
			log.Infof("DNS：手机网络的 DNS 服务器：%s", dns.VmnetSetNetwork(l))
		} else if l, ok := strings.CutPrefix(sc.Text(), "metered "); ok {
			dhcp.VmnetSetMetered(l == "1")
		}
	}
	_, _ = io.Copy(io.Discard, in) // 一行太长时 Scanner 会提前停
}

func run(path, mac string, forwards []forward) error {
	config := &types.Configuration{
		MTU:               1500,
		Subnet:            "192.168.127.0/24",
		GatewayIP:         "192.168.127.1",
		GatewayMacAddress: gatewayMAC,
		DHCPStaticLeases:  map[string]string{"192.168.127.2": mac},
		NAT:               map[string]string{"192.168.127.254": "127.0.0.1"},
		GatewayVirtualIPs: []string{"192.168.127.254"},
		Forwards:          map[string]string{},
		Protocol:          types.BessProtocol,
	}
	vn, err := virtualnetwork.New(config)
	if err != nil {
		return err
	}
	for _, f := range forwards {
		if err := vn.Expose(f.proto, f.local, f.remote); err != nil {
			log.Errorf("端口转发失败：%s → %s：%v", f.local, f.remote, err)
		} else {
			log.Infof("端口转发：%s → %s（%s）", f.local, f.remote, f.proto)
		}
	}

	_ = os.Remove(path)
	ln, err := net.ListenUnix("unixpacket", &net.UnixAddr{Name: path, Net: "unixpacket"})
	if err != nil {
		return err
	}
	ctx, cancel := context.WithCancel(context.Background())
	go func() {
		readCommands(os.Stdin)
		cancel()
		_ = ln.Close()
	}()
	var stats statWatcher
	go func() {
		// 报流量和网络栈丢包计数（有变化才报）：前 3 分钟每 10 秒一次，方便看开机时网卡有没有在收发，之后每分钟一次
		var lastIn, lastOut uint64
		start := time.Now()
		for {
			if time.Since(start) < 3*time.Minute {
				time.Sleep(10 * time.Second)
			} else {
				time.Sleep(time.Minute)
			}
			in, out := vn.BytesReceived(), vn.BytesSent()
			if in != lastIn || out != lastOut {
				log.Infof("流量：虚拟机发出 %d 字节，收到 %d 字节", in, out)
				lastIn, lastOut = in, out
			}
			stats.report(vn)
		}
	}()
	log.Infof("在 %s 等虚拟机网卡连接", path)
	// 虚拟机里网卡每 up 一次连一次（down 时断开），所以一直 accept
	for {
		conn, err := ln.AcceptUnix()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return err
		}
		nic, err := tap.NewVmnetConn(conn)
		if err != nil {
			log.Errorf("虚拟机网卡连上了，但用不了：%v", err)
			_ = conn.Close()
			continue
		}
		log.Infof("虚拟机网卡已连接")
		go func() {
			if err := vn.AcceptBess(ctx, &loggedConn{VmnetConn: nic}); err != nil && ctx.Err() == nil {
				log.Infof("虚拟机网卡断开：%v", err)
			}
		}()
	}
}
