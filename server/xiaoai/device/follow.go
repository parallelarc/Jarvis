package main

import (
	"bytes"
	"context"
	"io"
	"os"
	"time"
)

// Follow complete new lines only. Never replay the contents found on first start.
type tail struct {
	previous os.FileInfo
	offset   int64
	anchor   []byte
	partial  []byte
	skip     bool
	started  bool
}

func suffix(file *os.File, end int64) []byte {
	buf := make([]byte, min(int64(64), end))
	n, _ := file.ReadAt(buf, end-int64(len(buf)))
	return buf[:n]
}

func (t *tail) poll(name string, receive func([]byte)) {
	info, err := os.Stat(name)
	if err != nil || !info.Mode().IsRegular() {
		if os.IsNotExist(err) {
			t.started = true
			t.previous = nil
		}
		return
	}
	if t.previous != nil && os.SameFile(t.previous, info) && t.offset == info.Size() &&
		t.previous.ModTime() == info.ModTime() {
		return
	}
	f, err := os.Open(name)
	if err != nil {
		return
	}
	defer f.Close()
	info, err = f.Stat()
	if err != nil || !info.Mode().IsRegular() {
		return
	}
	if !t.started {
		t.previous, t.offset, t.started = info, info.Size(), true
		t.anchor = suffix(f, t.offset)
		t.skip = len(t.anchor) != 0 && t.anchor[len(t.anchor)-1] != '\n'
		return
	}
	// A log can be truncated and already longer than before between polls.
	// A timestamp change alone must never re-submit old instructions.
	if t.previous == nil || !os.SameFile(t.previous, info) || info.Size() < t.offset ||
		!bytes.Equal(t.anchor, suffix(f, t.offset)) {
		t.offset, t.partial, t.skip = 0, nil, false
	}
	t.previous = info
	defer func() { t.anchor = suffix(f, t.offset) }()
	buf := make([]byte, 16*1024)
	for t.offset < info.Size() {
		n, err := f.ReadAt(buf[:min(int64(len(buf)), info.Size()-t.offset)], t.offset)
		if (err != nil && err != io.EOF) || n == 0 {
			return
		}
		t.offset += int64(n)
		data := buf[:n]
		for len(data) > 0 {
			i := bytes.IndexByte(data, '\n')
			if i < 0 {
				i = len(data)
			}
			if len(t.partial)+i > 64*1024 {
				t.skip = true
			}
			if !t.skip {
				t.partial = append(t.partial, data[:i]...)
			}
			if i == len(data) {
				break
			}
			if !t.skip {
				receive(t.partial)
			}
			t.partial, t.skip = nil, false
			data = data[i+1:]
		}
	}
}

func follow(ctx context.Context, name string, r *router) {
	var current tail
	tick := time.NewTicker(200 * time.Millisecond)
	defer tick.Stop()
	for {
		current.poll(name, func(line []byte) { r.receive(line, time.Now()) })
		// Drain each batch before releasing a question. Later lines can identify a native action.
		r.flush(time.Now())
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
	}
}
