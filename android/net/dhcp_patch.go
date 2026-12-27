// build.sh 复制成 gvisor-tap-vsock 的 pkg/services/dhcp/vmnet_dhcp.go，再让 dhcp.go 改用 vmLease。
//
// 虚拟机里的 Wi-Fi 每连一个网络都可能换一个网卡地址（安卓默认就这样，隔天还会再换）。上游按网卡地址分配 IP：
// 换了地址就分到 .3、.4……，端口转发（-L 都写着 192.168.127.2）就到不了虚拟机了，地址也迟早用完。
// 这个网段里只有一台虚拟机，所以不管网卡地址是什么，一律给 192.168.127.2。
package dhcp

import (
	"net/netip"
	"sync/atomic"

	"github.com/insomniacslk/dhcp/dhcpv4"
	log "github.com/sirupsen/logrus"
)

// 手机热点用这个标记告诉连上来的安卓「我走的是流量」（安卓的 NetworkStack 看选项 43 里有没有这几个字）
const androidMetered = "ANDROID_METERED"

var (
	vmGuestIP = netip.AddrFrom4([4]byte{192, 168, 127, 2})
	vmMetered atomic.Bool
)

// VmnetSetMetered：手机现在的网络按不按流量计费。下一次分配地址起生效
func VmnetSetMetered(on bool) { vmMetered.Store(on) }

func vmLease(m, reply *dhcpv4.DHCPv4) (netip.Addr, error) {
	if vmMetered.Load() {
		reply.UpdateOption(dhcpv4.OptGeneric(dhcpv4.OptionVendorSpecificInformation, []byte(androidMetered)))
	}
	if m.MessageType() == dhcpv4.MessageTypeRequest {
		log.Infof("DHCP：给了虚拟机地址 %s", vmGuestIP) // 网卡地址不写：日志里不留编号
	}
	return vmGuestIP, nil
}
