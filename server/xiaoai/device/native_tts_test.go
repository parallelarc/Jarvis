package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
	"testing"
)

func TestNoShebangPlayer(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("PATH", dir+":"+os.Getenv("PATH"))
	t.Setenv("SAMPLE", dir+"/fakefile")
	t.Setenv("DATA", dir+"/json")
	t.Setenv("PLAYER_EXIT", "0")
	write := func(name, body string) string {
		p := filepath.Join(dir, name)
		if err := os.WriteFile(p, []byte(body), 0700); err != nil {
			t.Fatal(err)
		}
		return p
	}
	write("fakefile", "inert")
	write("miplayer", `#!/bin/sh
[ "$1" = -f ] && [ "$2" = "$SAMPLE" ] || exit 2
exit "$PLAYER_EXIT"
`)
	file := write("tts_play.sh", `
# ubus call mibrain text_to_speech
play_text(){
    printf '%s' "{\"text\":\"$1\",\"save\":1}" > "$DATA"
    _path="$SAMPLE"
    miplayer -f $_path
    return 0
}
play_text "$1"
[ "x0" = x1 ] && true
`)
	if err := exec.Command(file, "inert").Run(); !errors.Is(err, syscall.ENOEXEC) {
		t.Fatalf("expected ENOEXEC, got %v", err)
	}
	text := "中文、引号\"、斜杠\\、换行\n、$HOME、$(printf literal)"
	if err := playNative(context.Background(), file, text); err != nil {
		t.Fatal(err)
	}
	var msg struct{ Text string }
	data, err := os.ReadFile(dir + "/json")
	if err != nil || json.Unmarshal(data, &msg) != nil || msg.Text != text {
		t.Fatal("argument changed")
	}
	t.Setenv("PLAYER_EXIT", "2")
	if playNative(context.Background(), file, text) == nil {
		t.Fatal("lost miplayer error")
	}
	t.Setenv("SAMPLE", dir+"/missing")
	if playNative(context.Background(), file, text) == nil {
		t.Fatal("missing audio accepted")
	}
	valid := write("executable", "#!/bin/sh\ntest \"$1\" = '原始输入'\n")
	if err := playNative(context.Background(), valid, "原始输入"); err != nil {
		t.Fatal(err)
	}
}
