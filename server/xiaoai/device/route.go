package main

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"regexp"
	"strings"
	"time"
)

// The log can contain the wake word or just the utterance. A Speak or Toast
// event alone does not distinguish a home action from an ordinary answer.
type instruction struct {
	Header struct {
		Namespace, Name, ID string
		Dialog              string `json:"dialog_id"`
	}
	Payload struct {
		Final   bool `json:"is_final"`
		Results []struct{ Text string }
	}
}

const edges = " \t\r\n，,。.!！?？、：:"

func (e instruction) recognize(prefix string) (utterance, bool) {
	if e.Header.Namespace != "SpeechRecognizer" || e.Header.Name != "RecognizeResult" ||
		!e.Payload.Final || len(e.Payload.Results) == 0 {
		return utterance{}, false
	}
	text := strings.TrimSpace(e.Payload.Results[0].Text)
	text = strings.TrimLeft(strings.TrimPrefix(text, "小爱同学"), edges)
	if !strings.HasPrefix(text, prefix) || len(text) > 8192 ||
		strings.Trim(strings.TrimPrefix(text, prefix), edges) == "" || strings.ContainsRune(text, 0) {
		return utterance{}, false
	}
	var id [16]byte
	key := e.Header.ID
	if key == "" && e.Header.Dialog != "" {
		key = e.Header.Dialog + "\x00" + text
	}
	if key != "" {
		sum := sha256.Sum256([]byte(key))
		copy(id[:], sum[:16])
	} else if _, err := rand.Read(id[:]); err != nil {
		return utterance{}, false
	}
	return utterance{hex.EncodeToString(id[:]), text}, true
}

// Reserve native operations even if a device only reports ASR. Keep this
// boundary local: never execute a home command here or retry it on the Mac.
var (
	spacing = regexp.MustCompile(`[\s，。！、,:：]+`)
	home    = regexp.MustCompile(`灯|照明|空调|窗帘|晾衣架|插座|风扇|电扇|新风|净化器|加湿器|扫地|拖地|扫拖|电视|投影仪|` +
		`音箱|门锁|门铃|摄像头|冰箱|洗衣机|热水器|地暖|电暖|电饭|水壶|米家|家居|客厅|卧室|厨房|阳台|房间|书房|室内|家里|温度|湿度|亮度|色温|风速`)
	native = regexp.MustCompile(`(模式|场景)[？?]?$|我回来了|我出门了|我要睡了|调[高低大小亮暗快慢到成]|[亮暗冷热暖凉]一点|` +
		`闹钟|音量|静音|放首|播放音乐|下一首|上一首|[开关]机$`)
	operation = regexp.MustCompile(`打开|关上|关掉|关闭|开启|关了|开了$|关一下|开一下|关一关|开一开|关起来|拉上|拉下|启动|切换|设为|设成|熄灭|[开关].{0,6}(灯|空调|窗帘|电视|风扇|插座)`)
	computer  = regexp.MustCompile(`(?i)电脑|mac\b|codex|代码|构建|编译|仓库|分支|提交|项目|脚本|程序|接口|文件|文档|日志|` +
		`测试|部署|报错|终端|进度|任务|报告|邮件|数据|表格|网页|服务器|流水线|bug|github`)
	explanation  = regexp.MustCompile(`原理|为什么|为何|区别|发明|科普|怎么工作|如何工作|怎么选|如何选|怎么修|如何修|介绍一下|解释一下`)
	mathQuestion = regexp.MustCompile(`[零一二两三四五六七八九十百千万0-9][加减乘除+*/][以去上]?[零一二两三四五六七八九十百千万0-9]`)
	question     = regexp.MustCompile(`[?？]|什么|怎么|为什么|怎样|哪|几|多少|如何|谁|能否|是否|有没有|可不可以|能不能|是不是|为何|[吗呢么]$`)
	request      = regexp.MustCompile(`请问|告诉我|解释|介绍|讲讲|讲个|讲一个|分析|总结|整理|对比|写|翻译|算|查一下|查查|看一下|看看|` +
		`搜索|研究|设计|生成|推荐|帮我|帮忙|^(你好|你好啊|继续说|继续讲|再说一遍)$`)
	control = regexp.MustCompile(`^(麻烦|请|帮忙|帮我|给我|你|把|将|再|先)*(关|开|拉|设置|执行|让|调|停止|暂停|播放|取消|恢复)`)
)

func toCodex(text string) bool {
	t := spacing.ReplaceAllString(text, "")
	if native.MatchString(t) {
		return false
	}
	pc, action := computer.MatchString(t), operation.MatchString(t)
	if home.MatchString(t) && (action || (!pc && !explanation.MatchString(t))) {
		return false
	}
	if pc || (!action && (explanation.MatchString(t) || mathQuestion.MatchString(t))) {
		return true
	}
	// Keep unknown commands, scene names and short device selections with XiaoAI.
	return !action && !control.MatchString(t) && (question.MatchString(t) || request.MatchString(t))
}

func (e *instruction) nativeAction() bool {
	switch e.Header.Namespace {
	case "MiotController", "TVController", "Speaker", "AudioPlayer", "Alerts", "PlaybackController":
		return true
	case "Template":
		return e.Header.Name == "DeviceList"
	}
	return false
}

const decisionDelay = 600 * time.Millisecond

// All callbacks run on the log reader goroutine. Only the transport is asynchronous.
type router struct {
	prefix   string
	stop     func()
	send     func(utterance)
	report   func(string)
	quiet    func(func(string)) *volumeGate
	gate     *volumeGate
	canQuiet bool
	seen     map[string]time.Time
	actions  map[string]time.Time
	pending  utterance
	due      time.Time
	dialog   string
}

func (r *router) cancelTurn() {
	r.stop()
	r.gate.stop()
	r.gate = nil
}

func (r *router) note(label string) {
	if r.report != nil {
		r.report(label)
	}
}

func (r *router) receive(line []byte, now time.Time) {
	var e instruction
	if json.Unmarshal(line, &e) != nil {
		return
	}
	dialog := e.Header.Dialog
	if e.Header.Namespace == "SpeechRecognizer" && e.Header.Name == "RecognizeResult" && dialog != r.dialog {
		r.canQuiet = false
	}
	if e.Header.Namespace == "Dialog" && e.Header.Name == "Finish" && dialog == r.dialog {
		r.canQuiet = false
		r.note("finish")
		return
	}
	if r.prefix == "" && e.nativeAction() {
		r.note("native-action")
		if r.actions == nil {
			r.actions = make(map[string]time.Time)
		}
		prune(r.actions, now)
		r.actions[dialog] = now
		linked := dialog != "" && dialog == r.dialog
		uncertain := (dialog == "" || r.dialog == "") && r.pending.ID != ""
		if linked || uncertain {
			r.pending = utterance{}
			r.cancelTurn()
			r.note("native")
		}
		return
	}
	if e.Header.Namespace == "SpeechSynthesizer" && e.Header.Name == "Speak" {
		r.note("system-speech")
		return
	}
	in, ok := e.recognize(r.prefix)
	if !ok {
		return
	}
	if r.seen == nil {
		r.seen = make(map[string]time.Time)
	}
	prune(r.seen, now)
	if _, ok := r.seen[in.ID]; ok {
		return
	}
	r.seen[in.ID] = now
	r.cancelTurn()
	r.pending = utterance{}
	r.dialog = dialog
	if strings.Trim(strings.TrimPrefix(in.Text, r.prefix), edges) == "停止播报" {
		r.note("stop")
		return
	}
	if r.prefix != "" {
		r.send(in)
		return
	}
	// Without a dialog ID only associate events close to the final transcript.
	if !toCodex(in.Text) || r.hasAction(dialog, now) {
		r.note("native")
		return
	}
	r.pending = in
	r.canQuiet = dialog != ""
	r.due = now.Add(decisionDelay)
	r.note("pending")
}

func (r *router) hasAction(dialog string, now time.Time) bool {
	for id, at := range r.actions {
		if dialog == "" || id == "" {
			if now.Sub(at) <= decisionDelay {
				return true
			}
		} else if id == dialog && now.Sub(at) < time.Minute {
			return true
		}
	}
	return false
}

func prune(events map[string]time.Time, now time.Time) {
	for id, at := range events {
		if now.Sub(at) >= time.Minute {
			delete(events, id)
		}
	}
}

func (r *router) flush(now time.Time) {
	if r.pending.ID == "" {
		return
	}
	// Drain the whole batch before acting. Keep the original grace period
	// for later home actions, but suppress native replies before they start.
	if r.canQuiet && r.quiet != nil && now.Before(r.due) {
		r.canQuiet = false
		r.gate = r.quiet(r.note)
		if r.gate != nil {
			r.note("gated")
		} else {
			r.note("gate-failed")
		}
		return
	}
	if now.Before(r.due) {
		return
	}
	in := r.pending
	r.pending = utterance{}
	r.note("codex")
	r.send(in)
}
