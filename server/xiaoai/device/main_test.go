package main

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const result = `{"header":{"namespace":"SpeechRecognizer","name":"RecognizeResult","id":"mock-turn"},"payload":{"is_final":true,"results":[{"text":"小爱同学，贾维斯，八加三等于几"}]}}`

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
	input, _ := recognize([]byte(result), c.Prefix)
	for i := 0; i < 2; i++ {
		if err := sp.ask(context.Background(), input); err != nil {
			t.Fatal(err)
		}
	}
	if strings.Join(played, "/") != "十一。/下一句" {
		t.Fatal("lost, repeated or unordered speech")
	}
}
