package main

import (
	"context"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestMixerRestoresAndProtectsUserChanges(t *testing.T) {
	dir := t.TempDir()
	mixer, log := filepath.Join(dir, "amixer"), filepath.Join(dir, "events")
	file := filepath.Join(dir, "volume")
	t.Setenv("VOLUME", file)
	write := func(name, text string) {
		t.Helper()
		if err := os.WriteFile(name, []byte(text), 0700); err != nil {
			t.Fatal(err)
		}
	}
	check := func(want string) {
		t.Helper()
		got, err := os.ReadFile(file)
		if err != nil || string(got) != want {
			t.Fatalf("volume %q, want %q", got, want)
		}
	}
	write(mixer, `#!/bin/sh
case "$1" in
cget) echo "  : values=$(cat "$VOLUME")";;
-q) printf '%s' "$4" > "$VOLUME";;
*) exit 1;;
esac
`)
	write(log, "mipns-xiaomi: mipns_speech_local_tts_finish\n")
	start := func() *volumeGate {
		g := muteUntilFinish(mixer, log, func(string) {})
		if g == nil {
			t.Fatal("failed to acquire")
		}
		t.Cleanup(g.stop)
		check("0,0")
		return g
	}
	write(file, "81,129")
	g := start()
	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()
	if g.wait(ctx) == nil {
		t.Fatal("old finish released playback")
	}
	write(log, "mico_aivs_lab: tts_start\nmipns-xiaomi: mipns_speech_local_tts_finish\n")
	ctx2, stop := context.WithTimeout(context.Background(), 2*time.Second)
	defer stop()
	if g.wait(ctx2) != nil {
		t.Fatal("no release after native speech")
	}
	check("81,129")
	g = start()
	g.stop()
	check("81,129")
	g = start()
	write(file, "112,112")
	g.stop()
	check("112,112")
	write(file, "0,0")
	if muteUntilFinish(mixer, log, func(string) {}) != nil {
		t.Fatal("changed muted volume")
	}
}
