package virtualnetwork

// vmnet 编译时复制进 gvisor-tap-vsock 的 pkg/virtualnetwork：给诊断用的网络栈统计。

import "gvisor.dev/gvisor/pkg/tcpip"

func (n *VirtualNetwork) GVisorStats() tcpip.Stats { return n.stack.Stats() }
