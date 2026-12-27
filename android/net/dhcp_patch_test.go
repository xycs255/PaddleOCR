package dhcp

import (
	"net"
	"strings"
	"testing"

	"github.com/containers/gvisor-tap-vsock/pkg/tap"
	"github.com/containers/gvisor-tap-vsock/pkg/types"
	"github.com/insomniacslk/dhcp/dhcpv4"
	log "github.com/sirupsen/logrus"
)

// build.sh test 复制进 pkg/services/dhcp
type capture struct {
	net.PacketConn
	b []byte
}

func (c *capture) WriteTo(b []byte, _ net.Addr) (int, error) { c.b = b; return len(b), nil }

func ask(t *testing.T, mac net.HardwareAddr, kind dhcpv4.MessageType) *dhcpv4.DHCPv4 {
	t.Helper()
	p, err := tap.NewIPPool("192.168.127.0/24")
	if err != nil {
		t.Fatal(err)
	}
	_ = p.Reserve("192.168.127.1", "5a:94:ef:e4:0c:dd")
	_ = p.Reserve("192.168.127.2", "5a:94:ef:e4:0c:ee")
	h := handler(&types.Configuration{MTU: 1500, Subnet: "192.168.127.0/24", GatewayIP: "192.168.127.1"}, p)
	d, err := dhcpv4.NewDiscovery(mac, dhcpv4.WithMessageType(kind))
	if err != nil {
		t.Fatal(err)
	}
	c := &capture{}
	h(c, &net.UDPAddr{}, d)
	if c.b == nil {
		t.Fatal("没有答复")
	}
	r, err := dhcpv4.FromBytes(c.b)
	if err != nil {
		t.Fatal(err)
	}
	return r
}

// Wi-Fi 换多少次网卡地址都给 .2；别的选项（网关、DNS、MTU）还在
func TestVmnetAnyMacGetsTheSameAddress(t *testing.T) {
	for i := 0; i < 300; i++ {
		mac := net.HardwareAddr{2, 0, 0, 0, byte(i >> 8), byte(i)}
		r := ask(t, mac, dhcpv4.MessageTypeDiscover)
		if !r.YourIPAddr.Equal(net.IPv4(192, 168, 127, 2)) || r.ClientHWAddr.String() != mac.String() || r.MessageType() != dhcpv4.MessageTypeOffer {
			t.Fatal(i, r.Summary())
		}
	}
	r := ask(t, net.HardwareAddr{2, 0, 0, 0, 0, 1}, dhcpv4.MessageTypeRequest)
	if r.MessageType() != dhcpv4.MessageTypeAck || len(r.Router()) != 1 || len(r.DNS()) != 1 || r.Options.Get(dhcpv4.OptionInterfaceMTU) == nil {
		t.Fatal(r.Summary())
	}
}

func TestVmnetMeteredMark(t *testing.T) {
	defer VmnetSetMetered(false)
	mac := net.HardwareAddr{2, 0, 0, 0, 0, 1}
	for _, on := range []bool{false, true, false} {
		VmnetSetMetered(on)
		for _, k := range []dhcpv4.MessageType{dhcpv4.MessageTypeDiscover, dhcpv4.MessageTypeRequest} {
			b := ask(t, mac, k).Options.Get(dhcpv4.OptionVendorSpecificInformation)
			if on != (string(b) == androidMetered) || !on && b != nil {
				t.Fatalf("按流量计费=%v，选项 43 是 %q", on, b)
			}
		}
	}
}

// App 靠这一行知道虚拟机拿到过地址；里面不能有网卡地址
func TestVmnetLeaseLine(t *testing.T) {
	var b strings.Builder
	old := log.StandardLogger().Out
	log.SetOutput(&b)
	defer log.SetOutput(old)
	ask(t, net.HardwareAddr{2, 0x1a, 0x2b, 0x3c, 0x4d, 0x5e}, dhcpv4.MessageTypeDiscover)
	if b.Len() != 0 {
		t.Fatal(b.String())
	}
	ask(t, net.HardwareAddr{2, 0x1a, 0x2b, 0x3c, 0x4d, 0x5e}, dhcpv4.MessageTypeRequest)
	if s := b.String(); !strings.Contains(s, "DHCP：给了虚拟机地址 192.168.127.2") || strings.Contains(s, "1a:2b") {
		t.Fatal(s)
	}
}
