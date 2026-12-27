package forwarder

import (
	"bytes"
	"errors"
	"io"
	"net"
	"sync/atomic"
	"testing"
	"time"
)

type fakeReader struct {
	give []int // 每次给多少；要不了那么多就给满
	want []int // 每次来要多少，也就是当时的块多大
	all  []byte
	err  error
}

func (r *fakeReader) Read(b []byte) (int, error) {
	r.want = append(r.want, len(b))
	if len(r.give) == 0 {
		return 0, r.err
	}
	n := min(r.give[0], len(b))
	r.give = r.give[1:]
	for i := range b[:n] {
		b[i] = byte(len(r.all) + i*7)
	}
	r.all = append(r.all, b[:n]...)
	return n, nil
}

// 数据多就换大块，闲下来就还掉；内容、错误都照原样传
func TestVmnetBulkCopy(t *testing.T) {
	r := &fakeReader{err: io.EOF}
	for i := 0; i < 4; i++ {
		r.give = append(r.give, 1<<20)
	}
	for i := 0; i < 70; i++ {
		r.give = append(r.give, 100)
	}
	var w bytes.Buffer
	n, err := bulkCopy(&w, r)
	if err != nil || n != int64(len(r.all)) || !bytes.Equal(w.Bytes(), r.all) {
		t.Fatal(n, len(r.all), err)
	}
	if w := r.want; w[0] != 32<<10 || w[1] != 256<<10 || w[4] != 256<<10 || w[4+63] != 256<<10 || w[4+64] != 32<<10 {
		t.Fatal(w)
	}
	bad := errors.New("x")
	if n, err := bulkCopy(&w, &fakeReader{give: []int{5}, err: bad}); n != 5 || err != bad {
		t.Fatal(n, err)
	}
	if _, err := bulkCopy(failWriter{}, &fakeReader{give: []int{5}, err: io.EOF}); err != io.ErrClosedPipe {
		t.Fatal(err)
	}
	if c, err := vmnetBulkErr(nil, bad); c != nil || err != bad {
		t.Fatal(c, err)
	}
}

type failWriter struct{}

func (failWriter) Write([]byte) (int, error) { return 0, io.ErrClosedPipe }

// 传过一阵就不说话的连接（浏览器留着备用的那种）不能一直占着大块：真的 socket，看它歇下来以后拿多大的块在等
func TestVmnetBulkIdle(t *testing.T) {
	bulkIdle = 50 * time.Millisecond
	defer func() { bulkIdle = time.Second }()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	a, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	b, err := ln.Accept()
	if err != nil {
		t.Fatal(err)
	}
	r := &sizeReader{Conn: b}
	pr, pw := net.Pipe()
	res := make(chan error, 1)
	go func() { _, err := bulkCopy(pw, r); _ = pw.Close(); res <- err }()
	big := bytes.Repeat([]byte("0123456"), 1<<18)
	for i := 0; i < 3; i++ {
		go func() { _, _ = a.Write(big) }()
		got := make([]byte, len(big))
		if _, err := io.ReadFull(pr, got); err != nil || !bytes.Equal(got, big) {
			t.Fatal(i, err, "内容不对")
		}
		if r.top.Load() <= bulkMin {
			t.Error("没用上大块")
		}
		time.Sleep(200 * time.Millisecond)
		if n := r.now.Load(); n != bulkMin {
			t.Error(i, "歇着还占", n)
		}
		n := r.reads.Load()
		time.Sleep(200 * time.Millisecond)
		if m := r.reads.Load(); m != n {
			t.Error("歇着还在醒", m-n)
		}
	}
	_ = a.Close() // 设过的时限不能留下来，对面关了就是正常结束
	if err := <-res; err != nil {
		t.Error(err)
	}
}

type sizeReader struct {
	net.Conn
	now, top, reads atomic.Int64
}

func (r *sizeReader) Read(b []byte) (int, error) {
	n := int64(len(b))
	r.now.Store(n)
	r.reads.Add(1)
	if n > r.top.Load() {
		r.top.Store(n)
	}
	return r.Conn.Read(b)
}
