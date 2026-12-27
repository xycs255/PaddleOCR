package forwarder

import (
	"bytes"
	"errors"
	"io"
	"testing"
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
	if w := r.want; w[0] != 32<<10 || w[1] != 128<<10 || w[2] != 256<<10 || w[3] != 256<<10 || w[4+63] != 256<<10 || w[4+64] != 32<<10 {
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
