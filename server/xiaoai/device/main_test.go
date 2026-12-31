package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const result = `{"header":{"namespace":"SpeechRecognizer","name":"RecognizeResult","id":"mock-turn"},"payload":{"is_final":true,"results":[{"text":"小爱同学，贾维斯，八加三等于几"}]}}`

func recognize(line []byte, prefix string) (utterance, bool) {
	var e instruction
	if json.Unmarshal(line, &e) != nil {
		return utterance{}, false
	}
	return e.recognize(prefix)
}

func TestRecognition(t *testing.T) {
	for _, line := range []string{
		"bad", strings.Replace(result, "true", "false", 1), strings.Replace(result, "RecognizeResult", "Partial", 1),
		strings.Replace(result, "SpeechRecognizer", "Other", 1), strings.Replace(result, "贾维斯，", "", 1),
		strings.Replace(result, "贾维斯", "我要找贾维斯", 1), strings.Replace(result, "八加三等于几", "", 1),
	} {
		if _, ok := recognize([]byte(line), "贾维斯"); ok {
			t.Fatal("should have ignored event")
		}
	}
	first, ok := recognize([]byte(result), "贾维斯")
	again, _ := recognize([]byte(result), "贾维斯")
	if !ok || first.Text != "贾维斯，八加三等于几" || first.ID != again.ID || len(first.ID) != 32 {
		t.Fatal("unexpected recognition")
	}
}

func TestTail(t *testing.T) {
	file := filepath.Join(t.TempDir(), "fixture.log")
	write := func(text string, mode int) {
		f, e := os.OpenFile(file, os.O_CREATE|os.O_WRONLY|mode, 0600)
		if e != nil {
			t.Fatal(e)
		}
		defer f.Close()
		if _, e = f.WriteString(text); e != nil {
			t.Fatal(e)
		}
	}
	var events []string
	var cursor tail
	poll := func() { cursor.poll(file, func(line []byte) { events = append(events, string(line)) }) }
	write("old\n", os.O_TRUNC)
	poll()
	write("pa", os.O_APPEND)
	poll()
	if len(events) != 0 {
		t.Fatal("old or partial event delivered")
	}
	write("rt\n"+strings.Repeat("x", 80000)+"\nnext\n", os.O_APPEND)
	poll()
	poll()
	write("new\n", os.O_TRUNC)
	poll()
	now := time.Now().Add(time.Minute)
	if err := os.Chtimes(file, now, now); err != nil {
		t.Fatal(err)
	}
	poll()
	write("replacement\n", os.O_TRUNC)
	poll()
	if err := os.Rename(file, file+".1"); err != nil {
		t.Fatal(err)
	}
	write("rotation\n", os.O_TRUNC)
	poll()
	if strings.Join(events, ",") != "part,next,new,replacement,rotation" {
		t.Fatal("missed or replayed events")
	}
}

func TestNativeCommandCancelsOurPlayer(t *testing.T) {
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		_, _ = io.WriteString(w, "{\"say\":\"第一句\"}\n{\"say\":\"下一句\"}\n{\"done\":true}\n")
	}))
	defer server.Close()
	started, stopped := make(chan struct{}), make(chan struct{})
	sp := speaker{
		config: pairing{Mode: "direct", URL: server.URL}, client: server.Client(),
		say: func(ctx context.Context, text string) error {
			if text != "第一句" {
				t.Error("unexpected speech")
				return context.Canceled
			}
			close(started)
			<-ctx.Done()
			close(stopped)
			return ctx.Err()
		},
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	r := sp.newRouter(ctx)
	now := time.Now()
	r.receive(finalEvent("a", "任务进度怎么样"), now)
	r.flush(now.Add(time.Second))
	select {
	case <-started:
	case <-ctx.Done():
		t.Fatal("playback did not start")
	}
	r.receive(finalEvent("b", "把客厅的灯关掉"), now.Add(2*time.Second))
	r.flush(now.Add(3 * time.Second))
	select {
	case <-stopped:
		if ctx.Err() != nil {
			t.Fatal("player only stopped at parent timeout")
		}
	case <-ctx.Done():
		t.Fatal("home command did not interrupt playback")
	}
}

func TestLoopback(t *testing.T) {
	if os.Getenv("JARVIS_SPEAKER_FIXTURE") == "" {
		t.Skip("started by test_xiaoai.py")
	}
	raw, err := os.ReadFile(os.Getenv("JARVIS_SPEAKER_FIXTURE"))
	var c pairing
	if err != nil || json.Unmarshal(raw, &c) != nil || !strings.HasPrefix(c.URL, "https://127.0.0.1:") {
		t.Fatal("invalid loopback pairing")
	}
	sp, err := newSpeaker(c)
	if err != nil {
		t.Fatal(err)
	}
	var played []string
	sp.say = func(_ context.Context, text string) error { played = append(played, text); return nil }
	if c.Mode != "direct" || c.Prefix != "" {
		t.Fatal("default pairing requires an extra name")
	}
	calls := 0
	route := router{prefix: c.Prefix, stop: func() {}, send: func(input utterance) {
		calls++
		for i := 0; i < 2; i++ {
			if err := sp.ask(context.Background(), input); err != nil {
				t.Fatal(err)
			}
		}
	}}
	now := time.Now()
	for i, text := range []string{"小爱同学，关客厅的灯", "小爱同学，八加三等于几", "打开空调"} {
		route.receive(finalEvent(string(rune('a'+i)), text), now)
		now = now.Add(time.Second)
		route.flush(now)
	}
	if calls != 1 {
		t.Fatal("incorrect number of Mac requests")
	}
	if strings.Join(played, "/") != "十一。/下一句" {
		t.Fatal("lost, repeated or unordered speech")
	}
}
