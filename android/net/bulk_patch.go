package forwarder

// vmnet 编译时复制进 gvisor-tap-vsock 的 pkg/services/forwarder：两边对拷时，数据多就用大块，少就用小块。
// 原来的 io.Copy 固定 32 KB。一块就是交给 gVisor 的一段：段越大，越省算头、切段、叫醒的次数。
// 每条连接两个方向各一块，不能一上来就给大的：几百条连接光缓冲就几十 MB。

import (
	"errors"
	"io"
	"net"
	"sync"
	"syscall"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
)

// VmnetBulk：0 就用原来的 32 KB 固定块。main 在建网络之前定好
var VmnetBulk = 256 << 10

const bulkMin = 32 << 10

// 拿着大块等了这么久还没有数据，就换回小块接着等：浏览器会留着几十上百条用过的连接不关
var bulkIdle = time.Second

// 大块大家轮着用：要的时候借，用完就还
var bulkPool = sync.Pool{New: func() any { b := make([]byte, VmnetBulk); return &b }}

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
	d, _ := r.(interface{ SetReadDeadline(time.Time) error }) // 两头的连接都没有别人设时限
	own := make([]byte, bulkMin)
	buf := own
	var big *[]byte // 借来的大块
	giveBack := func() {
		if big != nil {
			bulkPool.Put(big)
			big, buf = nil, own
			if d != nil {
				_ = d.SetReadDeadline(time.Time{})
			}
		}
	}
	defer giveBack()
	var sum int64
	small := 0
	for {
		if big != nil && d != nil {
			_ = d.SetReadDeadline(time.Now().Add(bulkIdle))
		}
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
		switch {
		case err == io.EOF:
			return sum, nil
		case big != nil && bulkTimeout(err):
			giveBack()
		case err != nil:
			return sum, err
		case big == nil:
			if n == len(buf) {
				big, small = bulkPool.Get().(*[]byte), 0
				buf = *big
			}
		case n > bulkMin/2:
			small = 0
		default:
			if small++; small >= 64 { // 数据早就不多了
				giveBack()
			}
		}
	}
}

// bulkTimeout：到了我们设的时限。连接自己超时（ETIMEDOUT）也说 Timeout，不能算；gonet 的超时不认 os.ErrDeadlineExceeded，只能看是不是 syscall 的错
func bulkTimeout(err error) bool {
	var ne net.Error
	var no syscall.Errno
	return errors.As(err, &ne) && ne.Timeout() && !errors.As(err, &no)
}
