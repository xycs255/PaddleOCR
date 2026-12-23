package virtualnetwork

// vmnet 编译时复制进 gvisor-tap-vsock 的 pkg/virtualnetwork：网络起来以后再逐条开 / 关端口转发。
// 不用 Configuration.Forwards：那里有一条开不了（端口被占）New() 就整个失败，虚拟机会没网。

import "github.com/containers/gvisor-tap-vsock/pkg/types"

func (n *VirtualNetwork) Expose(p types.TransportProtocol, local, remote string) error {
	return n.portsForwarder.Expose(p, local, remote)
}

func (n *VirtualNetwork) Unexpose(p types.TransportProtocol, local string) error {
	return n.portsForwarder.Unexpose(p, local)
}
