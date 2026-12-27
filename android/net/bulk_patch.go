package forwarder

// vmnet 编译时复制进 gvisor-tap-vsock 的 pkg/services/forwarder：两边对拷时，数据多就用大块，少就用小块。
// 原来的 io.Copy 固定 32 KB。一块就是交给 gVisor 的一段：段越大，越省算头、切段、叫醒的次数。
// 每条连接两个方向各一块，不能一上来就给大的：几百条连接光缓冲就几十 MB。

import (
	"io"
	"net"

	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
)

// VmnetBulk：0 就用原来的 32 KB 固定块。main 在建网络之前定好
var VmnetBulk = 256 << 10

const bulkMin = 32 << 10

type bulkConn struct{ *gonet.TCPConn }

func vmnetBulk(c *gonet.TCPConn) net.Conn {
	if VmnetBulk <= bulkMin {
		return c
	}
	return &bulkConn{c}
}

// 给 return gonet.DialTCPWithBind(…) 那样的地方：出错时不能把空指针包起来
func vmnetBulkErr(c *gonet.TCPConn, err error) (net.Conn, error) {
	if err != nil {
		return nil, err
	}
	return vmnetBulk(c), nil
}

// ReadFrom、WriteTo：io.Copy 看到就用它们
func (c *bulkConn) ReadFrom(r io.Reader) (int64, error) { return bulkCopy(c.TCPConn, r) }
func (c *bulkConn) WriteTo(w io.Writer) (int64, error)  { return bulkCopy(w, c.TCPConn) }

func bulkCopy(w io.Writer, r io.Reader) (int64, error) {
	buf := make([]byte, bulkMin)
	var sum int64
	small := 0
	for {
		n, err := r.Read(buf)
		if n > 0 {
			m, werr := w.Write(buf[:n])
			sum += int64(m)
			if werr != nil {
				return sum, werr
			}
			if m != n {
				return sum, io.ErrShortWrite
			}
		}
		if err == io.EOF {
			return sum, nil
		}
		if err != nil {
			return sum, err
		}
		switch {
		case n == len(buf) && len(buf) < VmnetBulk:
			buf, small = make([]byte, min(4*len(buf), VmnetBulk)), 0
		case n > bulkMin/2:
			small = 0
		case len(buf) > bulkMin:
			if small++; small >= 64 { // 数据早就不多了：把大块还掉
				buf, small = make([]byte, bulkMin), 0
			}
		}
	}
}
