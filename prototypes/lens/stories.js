// 审阅用的虚构对话。每个分支都有明确的触发点，不解析真实语音或请求外部服务。
function reply(heading, lines, follow, extra = {}) {
  return { heading, lines, follow, ...extra };
}
function followup(question, heading, ...lines) {
  return { question, pages: [reply(heading, lines)] };
}
const zhStories = [
  {
    title:'语音问答', icon:'voice', subtitle:'唤醒、插话与连续追问',
    question:'昨晚的构建通过了吗？',
    pages:[reply('构建通过了', [
      '昨晚 23:18 完成构建，',
      '42 项测试全部通过。',
      '',
      '总耗时 3 分 12 秒，',
      '比前一次快了 48 秒。'
    ], followup('快在哪个环节？','编译快了 48 秒',
      '两次构建的测试耗时一样。','这次复用了编译缓存，','少编译了 6 个模块。'),
    {label:'构建结果',positive:true})],
    interruption:followup('等一下，只说耗时。','3 分 12 秒','这是昨晚构建的总耗时。')
  },
  {
    title:'长文阅读',icon:'book',subtitle:'同步跟读与手动翻页',
    question:'帮我总结这周的研发进展。',
    pages:[
      reply('本周进展',[
        '本周完成了 3 项改进。',
        '构建更快，镜片翻页更稳，',
        '断线后也能自动重连。',
        '',
        '还有一个问题值得关注，',
        '弱网下首次响应仍然偏慢。'
      ],followup('哪一项最值得先看？','先看弱网表现','构建和翻页已达到预期。','弱网会直接影响等待时间，','建议优先检查首次响应。')),
      reply('构建提速',[
        '构建时间从 4 分钟缩短到',
        '3 分 12 秒，节省了 20%。',
        '',
        '主要收益来自编译缓存。',
        '没有变化的 6 个模块，',
        '现在可以直接复用产物。'
      ],followup('这里的 20% 是怎么算的？','节省了五分之一','之前用时 240 秒，','现在用时 192 秒。','','节省的 48 秒除以 240 秒，','结果正好是 20%。')),
      reply('镜片阅读',[
        '回答较长时，镜片会跟随',
        '朗读进度自动翻页。',
        '',
        '你一旦自己翻页，声音和',
        '自动翻页就会一起停止。',
        '后续内容也不会抢走页面。'
      ],followup('翻页后，任务还在运行吗？','任务继续运行','翻页只会停止当前播报。','电脑仍继续处理这轮任务，','完整结果会留在对话中。')),
      reply('下一步',[
        '建议先复测弱网环境。',
        '分别记录三段等待时间。',
        '',
        '01   语音上传到电脑',
        '02   生成第一句回答',
        '03   眼镜开始播报'
      ],followup('第二段具体指什么？','首句生成时间','从电脑收到完整语音开始，','到第一句可朗读的文本出现。','这段时间不包括语音合成。'))
    ]
  },
  {
    title:'图片对比',icon:'image',subtitle:'切换图片与全屏查看',
    question:'给我看看两版封面。',
    pages:['暮色','月夜'].map((heading,i)=>reply(heading,[],followup('对比一下这两版封面。','两版的差异',
      '「暮色」以暖橙色为主，','更醒目，适合活动预告。','','「月夜」的蓝绿色更安静，','更适合长文封面。'),
      {art:i,narration:'这是第'+(i?'二':'一')+'版封面，'+heading+'。'}))
  },
  {
    title:'数据图表',icon:'chart',subtitle:'趋势分析与明细表格',
    question:'这周的构建时间有什么变化？',
    pages:[
      reply('构建耗时',[],followup('周四为什么变慢了？','周四重建了缓存',
        '周四的构建用时 3 分 47 秒。','当天清理过缓存，','重复编译多花了 14 秒。'),
        {chart:true,narration:'周一到周日，构建耗时从四分钟降到三分十二秒，缩短了百分之二十。周四有一次小幅回升。'}),
      reply('每日明细',[],followup('哪一天最快？','周日最快','周日用时 3 分 12 秒，','比周六再快了 4 秒。'),
        {table:true,narration:'周一四分钟，周二三分四十六秒，周三三分三十三秒，周四三分四十七秒，周五三分二十二秒，周六三分十六秒，周日三分十二秒。'})
    ]
  },
  {
    title:'代码审查',icon:'code',subtitle:'定位问题与查看修改',
    question:'看看这段翻页代码有没有问题。',
    pages:[
      reply('数组越界',[],followup('这一行为什么会越界？','下标从零开始','数组里有 3 页时，','有效下标是 0、1、2。','','这里允许读到第 3 号下标，','它已经超出数组范围。'),
        {code:'before',narration:'循环条件多了一个等号，最后一次读取会超出数组范围。翻到下一页查看修改建议。'}),
      reply('建议修改',[],followup('空数组会怎样？','不会执行循环','如果页数为零，','起始下标 0 就不小于页数，','循环体不会执行。'),
        {code:'after',narration:'将小于等于改为小于，循环到最后一页就会结束。没有写入文件。'})
    ]
  },
  {
    title:'操作确认',icon:'checkBox',subtitle:'选择选项与语音确认',
    question:'把这周的构建报告发到研发群。',
    pages:[reply('发送构建报告？',['收件人 · 研发群'],null,{
      choices:['确认发送','仅存为草稿','取消'],
      narration:'要把这周的构建报告发到研发群吗？第一，确认发送。第二，仅存为草稿。第三，取消。'
    })]
  }
];
const enStories = [
  {
    title:'Voice', subtitle:'Wake, interrupt and follow up',
    question:'Did last night’s build pass?',
    pages:[reply('Build passed',[
      'It finished at 23:18.',
      'All 42 tests passed.',
      '',
      'It took 3 minutes 12 seconds,',
      '48 seconds less than before.'
    ], followup('What ran faster?','Compiling saved 48s',
      'Tests took the same time.','The build cache let us skip','six unchanged modules.'),
    {label:'Build report'})],
    interruption:followup('Just tell me how long.','3 minutes 12 seconds','That was the total build time.')
  },
  {
    title:'Reading', subtitle:'Follow along or turn pages',
    question:'Summarize this week’s progress.',
    pages:[
      reply('This week',[
        'Three things improved.',
        'Builds run faster and pages',
        'turn more reliably. Jarvis',
        'also reconnects on its own.',
        '',
        'Slow networks still delay replies.'
      ],followup('What needs attention first?','Check slow networks','Builds and paging look good.','Time the first response on a','weak connection next.')),
      reply('Faster builds',[
        'Build time fell from 4 minutes',
        'to 3 minutes 12 seconds.',
        'That’s 20% faster.',
        '',
        'The cache let us reuse six',
        'unchanged modules.'
      ],followup('How did you get 20%?','A fifth less time','The first build took 240 seconds.','The next one took 192.','','48 seconds saved divided by','240 seconds gives 20%.')),
      reply('On the glasses',[
        'Long answers turn the page',
        'as Jarvis reads them aloud.',
        '',
        'Swiping stops the voice and',
        'automatic paging. The page',
        'you chose stays in view.'
      ],followup('Does the task keep running?','The task continues','Swiping pauses the narration.','The host keeps working. You’ll','find the full result in Chats.')),
      reply('What’s next',[
        'Test on a weak connection.',
        'Time each of these steps.',
        '',
        '01   Upload the question',
        '02   Generate the first line',
        '03   Start playing the answer'
      ],followup('What does step two measure?','The first line','Start when the audio arrives.','Stop when the first sentence','is ready to read aloud.','Exclude voice synthesis.'))
    ]
  },
  {
    title:'Images', subtitle:'Compare two covers in full',
    question:'Show me both cover designs.',
    pages:['Dusk','Moonlight'].map((heading,i)=>reply(heading,[],followup('Compare these covers.','Two different moods',
      'Dusk uses a warm orange','to draw attention to an event.','','Moonlight’s cool blue-green','works well for a long read.'),
      {narration:'Cover '+(i?'two':'one')+'. '+heading+'.'}))
  },
  {
    title:'Charts', subtitle:'See trends and daily values',
    question:'How did build times change?',
    pages:[
      reply('Build time',[],followup('Why was Thursday slower?','A cold cache',
        'Thursday took 3 minutes 47s.','Clearing the cache added','14 seconds of compilation.'),
        {narration:'Build time fell by 20 percent, from four minutes on Monday to three minutes twelve seconds on Sunday. Thursday was a little slower.'}),
      reply('Daily breakdown',[],followup('Which day was fastest?','Sunday','The build took 3 minutes 12s,','4 seconds less than Saturday.'),
        {narration:'Monday, four minutes. Tuesday, three forty-six. Wednesday, three thirty-three. Thursday, three forty-seven. Friday, three twenty-two. Saturday, three sixteen. Sunday, three twelve.'})
    ]
  },
  {
    title:'Code review', subtitle:'Find a bug and review the fix',
    question:'Can you check this paging loop?',
    pages:[
      reply('Index out of bounds',[],followup('Why is that out of range?','Start at zero','With three pages, the valid','indices are 0, 1 and 2.','','This loop also reads index 3,','which is outside the array.'),
        {narration:'The condition includes the upper limit. The last read will go past the end of the array. See the next page for a suggested fix.'}),
      reply('Suggested fix',[],followup('What if the array is empty?','The loop won’t run','The starting index is zero.','It isn’t less than zero, so','the loop never runs.'),
        {narration:'Use less than to stop at the last page. No file has been changed.'})
    ]
  },
  {
    title:'Confirmation', subtitle:'Choose by gesture or voice',
    question:'Share the weekly build report.',
    pages:[reply('Send the report?',['To · Engineering'],null,{
      choices:['Send','Save draft','Cancel'],
      narration:'Send this week’s build report to Engineering? One, send. Two, save as a draft. Three, cancel.'
    })]
  }
];

// Both languages share one scene tree. Keeping the same objects also keeps history and return targets.
let english = !navigator.language.toLowerCase().startsWith('zh');
const pick = (zh,en) => english ? en : zh;
function sample(zh,en) {
  if (!zh) return null;
  return {
    icon:zh.icon,
    get title() {return pick(zh.title,en.title);},
    get subtitle() {return pick(zh.subtitle,en.subtitle);},
    get question() {return pick(zh.question,en.question);},
    interruption:sample(zh.interruption,en.interruption),
    pages:zh.pages.map((page,i) => {
      const other=en.pages[i];
      return {
        ...page,
        get heading() {return pick(page.heading,other.heading);},
        get lines() {return pick(page.lines,other.lines);},
        get label() {return pick(page.label,other.label);},
        get choices() {return pick(page.choices,other.choices);},
        get narration() {return pick(page.narration,other.narration);},
        follow:sample(page.follow,other.follow)
      };
    })
  };
}
const stories = zhStories.map((zh,i)=>sample(zh,enStories[i]));
const times = [240,226,213,227,202,196,192];
const day = i => pick('周'+'一二三四五六日'[i],['Mon','Tue','Wed','Thu','Fri','Sat','Sun'][i]);
function decision(index, byVoice) {
  const text = [
    ['已确认发送','模拟发送流程已结束。','没有向研发群发送消息。'],
    ['已选择存为草稿','报告未发送。','本次模拟不会写入文件。'],
    ['已取消','没有发送报告，','也没有保存草稿。']
  ][index];
  const translation = [
    ['Send confirmed','The demo is complete.','No message was sent.'],
    ['Save draft selected','Nothing was sent.','The demo saves no files.'],
    ['Canceled','No report was sent.','No draft was saved.']
  ][index];
  return sample(
    followup(byVoice?'选第'+'一二三'[index]+'个。':zhStories[5].pages[0].choices[index],...text),
    followup(byVoice?'Option '+(index+1)+'.':enStories[5].pages[0].choices[index],...translation)
  );
}
