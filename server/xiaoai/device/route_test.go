package main

import (
	"encoding/json"
	"fmt"
	"strings"
	"testing"
	"time"
)

func finalEvent(id, text string) []byte {
	body, _ := json.Marshal(text)
	return []byte(fmt.Sprintf(`{"header":{"namespace":"SpeechRecognizer","name":"RecognizeResult","id":"event-%s","dialog_id":"%s"},"payload":{"is_final":true,"results":[{"text":%s}]}}`, id, id, body))
}

func TestDirectQuestions(t *testing.T) {
	for _, q := range []string{
		"帮我看一下昨天的构建", "失败的是哪一步", "可以解释一下空调项目的测试报告吗",
		"八加三等于几", "再加六呢", "最近进度怎么样", "打开电脑上的文件",
		"介绍一下杭州", "为什么天空是蓝色的", "给我写一份计划", "分析这份数据",
		"把刚才的结果整理成表格", "今天有什么新闻", "继续讲", "关掉刚才的电脑任务",
	} {
		t.Run(q, func(t *testing.T) {
			now := time.Now()
			var sent []string
			r := router{stop: func() {}, send: func(in utterance) { sent = append(sent, in.Text) }}
			r.receive(finalEvent("a", "小爱同学，"+q), now)
			r.flush(now.Add(decisionDelay - time.Millisecond))
			if len(sent) > 0 {
				t.Fatal("submitted before native events")
			}
			r.flush(now.Add(decisionDelay))
			r.receive(finalEvent("a", q), now.Add(time.Second))
			r.flush(now.Add(2 * time.Second))
			if len(sent) != 1 || sent[0] != q {
				t.Fatal("question missing, altered or repeated")
			}
		})
	}
}

func TestNoNetworkForNativeOrUnclearInput(t *testing.T) {
	for _, text := range []string{
		"小爱同学", "小爱同学，", "，。", "开灯", "小爱同学，把客厅的灯关掉",
		"查一下卧室空调开着吗", "小爱同学请帮我把空调设到二十六度",
		"把它调高一点", "现在室内多少度", "查看窗帘状态", "打开电视",
		"帮我启动扫地机器人", "让风扇转起来", "把厨房的插座关了",
		"晚安模式", "启动回家场景", "我回来了", "帮我打开小白", "能不能帮我把小白打开", "帮我把电脑开机",
		"小爱同学，打开卧室的灯，然后检查一下构建", "停止播报！",
		"第二个", "确认", "打开", "放首歌", "帮我设个闹钟",
	} {
		t.Run(text, func(t *testing.T) {
			r := router{stop: func() {}, send: func(utterance) { t.Fatal("unexpected submission") }}
			now := time.Now()
			r.receive(finalEvent("a", text), now)
			r.flush(now.Add(time.Minute))
		})
	}
}

func TestSameDialogNativeEvents(t *testing.T) {
	final := finalEvent("a", "帮我看看现在的状态")
	action := []byte(`{"header":{"namespace":"MiotController","name":"Operate","dialog_id":"a"}}`)
	other := []byte(`{"header":{"namespace":"Template","name":"DeviceList","dialog_id":"b"}}`)
	noID := []byte(`{"header":{"namespace":"Speaker","name":"AdjustVolume"}}`)
	speak := []byte(`{"header":{"namespace":"SpeechSynthesizer","name":"Speak","dialog_id":"a"}}`)
	for _, test := range []struct {
		name   string
		events [][]byte
		want   int
	}{
		{"native-first", [][]byte{action, final}, 0},
		{"native-last", [][]byte{final, action}, 0},
		{"different-dialog", [][]byte{final, other}, 1},
		{"speech-alone", [][]byte{final, speak}, 1},
		{"missing-dialog", [][]byte{final, noID}, 0},
		{"missing-dialog-before", [][]byte{noID, final}, 0},
		{"final-without-dialog", [][]byte{action, []byte(strings.Replace(string(final), "dialog_id", "unused", 1))}, 0},
		{"new-command", [][]byte{final, finalEvent("b", "开灯"), final}, 0},
	} {
		t.Run(test.name, func(t *testing.T) {
			now := time.Now()
			sent := 0
			r := router{stop: func() {}, send: func(utterance) { sent++ }}
			for _, line := range test.events {
				r.receive(line, now)
				now = now.Add(100 * time.Millisecond)
			}
			r.flush(now.Add(time.Second))
			if sent != test.want {
				t.Fatalf("got %d, want %d", sent, test.want)
			}
		})
	}
}

func TestNativeInterruptsPlaybackWithoutAnotherRequest(t *testing.T) {
	for _, event := range [][]byte{
		finalEvent("b", "关掉卧室灯"), finalEvent("c", "小爱同学，停止播报"),
		[]byte(`{"header":{"namespace":"Template","name":"DeviceList","dialog_id":"a"}}`),
	} {
		now := time.Now()
		playing := false
		sent := 0
		var log strings.Builder
		r := router{send: func(utterance) { playing = true; sent++ }, stop: func() { playing = false },
			report: func(label string) { log.WriteString(label) }}
		r.receive(finalEvent("a", "帮我检查构建"), now)
		r.flush(now.Add(time.Second))
		if !playing {
			t.Fatal("not playing")
		}
		r.receive(event, now.Add(2*time.Second))
		r.flush(now.Add(3 * time.Second))
		if playing || sent != 1 {
			t.Fatal("stale speech or new request")
		}
		if strings.Contains(log.String(), "构建") || strings.Contains(log.String(), "event-") {
			t.Fatal("content in diagnostics")
		}
	}
}

func TestInvalidRouteNotDirect(t *testing.T) {
	for _, c := range []pairing{{}, {Mode: "unknown"}, {Prefix: " "}, {Mode: "direct", Prefix: "贾维斯"}} {
		if c.validRoute() {
			t.Fatal("invalid route accepted")
		}
	}
	if !(pairing{Prefix: "贾维斯"}).validRoute() {
		t.Fatal("legacy route lost")
	}
}

func TestQuestionOwnsOnlyCurrentWake(t *testing.T) {
	question := finalEvent("a", "天空为什么是蓝色的")
	action := []byte(`{"header":{"namespace":"MiotController","name":"Operate","dialog_id":"a"}}`)
	finish := []byte(`{"header":{"namespace":"Dialog","name":"Finish","dialog_id":"a"}}`)
	partial := []byte(`{"header":{"namespace":"SpeechRecognizer","name":"RecognizeResult","dialog_id":"b"},"payload":{"is_final":false}}`)
	speak := []byte(`{"header":{"namespace":"SpeechSynthesizer","name":"Speak","dialog_id":"a"}}`)
	for _, tc := range []struct {
		name                 string
		lines                [][]byte
		wantCancel, wantSent int
	}{
		{"question", [][]byte{question, question}, 1, 1},
		{"question about appliance", [][]byte{finalEvent("a", "解释一下空调的制冷原理")}, 1, 1},
		{"math", [][]byte{finalEvent("a", "十七加二十五")}, 1, 1},
		{"native speech", [][]byte{question, speak}, 1, 1},
		{"switch", [][]byte{finalEvent("a", "帮我把小白关了"), speak}, 0, 0},
		{"status", [][]byte{finalEvent("a", "客厅空调开了吗"), speak}, 0, 0},
		{"selection", [][]byte{finalEvent("a", "第二个")}, 0, 0},
		{"scene", [][]byte{finalEvent("a", "开启晚安模式")}, 0, 0},
		{"native earlier", [][]byte{action, question}, 0, 0},
		{"native same batch", [][]byte{question, action}, 0, 0},
		{"next wake", [][]byte{question, partial}, 0, 1},
		{"replaced by control", [][]byte{question, finalEvent("b", "关灯")}, 0, 0},
		{"finished", [][]byte{question, finish}, 0, 1},
		{"unknown dialog", [][]byte{finalEvent("", "天空为什么是蓝色的")}, 0, 1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			n, sent := 0, 0
			now := time.Now()
			r := router{stop: func() {}, quiet: func(func(string)) *volumeGate { n++; return nil }, send: func(utterance) { sent++ }}
			for _, line := range tc.lines {
				r.receive(line, now)
			}
			r.flush(now)
			r.flush(now.Add(100 * time.Millisecond))
			if sent != 0 {
				t.Fatal("grace period lost")
			}
			r.flush(now.Add(decisionDelay))
			r.receive(speak, now.Add(time.Second))
			r.flush(now.Add(time.Second))
			if n != tc.wantCancel || sent != tc.wantSent {
				t.Fatalf("cancel=%d sent=%d", n, sent)
			}
		})
	}
}

func TestHomeActionReleasesGateBeforeSending(t *testing.T) {
	now := time.Now()
	released := make(chan struct{})
	gate := &volumeGate{done: released, release: make(chan struct{})}
	go func() { <-gate.release; close(released) }()
	defer gate.stop()
	r := router{stop: func() {}, quiet: func(func(string)) *volumeGate { return gate },
		send: func(utterance) { t.Fatal("home action sent to Mac") }}
	r.receive(finalEvent("a", "帮我看看现在的状态"), now)
	r.flush(now)
	r.receive([]byte(`{"header":{"namespace":"MiotController","name":"Operate","dialog_id":"a"}}`), now.Add(200*time.Millisecond))
	r.flush(now.Add(time.Second))
	select {
	case <-released:
	default:
		t.Fatal("home response left silent")
	}
}

func TestPassiveAndLegacyRoutesDoNotGate(t *testing.T) {
	now := time.Now()
	for _, prefix := range []string{"", "贾维斯"} {
		r := router{prefix: prefix, stop: func() {}, send: func(utterance) {}}
		if prefix != "" {
			r.quiet = func(func(string)) *volumeGate { t.Fatal("legacy changed mixer"); return nil }
		}
		r.receive(finalEvent("a", prefix+"检查构建"), now)
		r.flush(now)
		r.flush(now.Add(decisionDelay))
		if r.gate != nil {
			t.Fatal("unexpected gate")
		}
	}
}
