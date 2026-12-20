# 视频问答与同传共用什么

打开「视频问答」，可以粘贴链接、从历史选择视频，或点「使用同传中的视频」。有字幕时直接使用字幕，没有字幕时才按问答自己的设置识别原声。这个入口只用字幕和语音，不分析画面。视频未提取完也能提问，回答下方会标明使用的范围。

点回答下的时间可查看对应原文并定位到视频。预览使用独立的 B 站页面，不会把同传跳到这里。没有合法出处编号时，不生成时间按钮。

## 模块和线程

```mermaid
flowchart TB
    tabs["ToolTabs · Android 主线程"]
    tabs --> live["同声传译 · 播放会话"]
    tabs --> qa["视频问答 · QuestionPage"]
    subgraph common["共享输入与请求接口"]
        clip["链接解析、分 P、B 站登录和字幕缓存"]
        raw["TranscriptSource · 原声识别缓存"]
        http["ModelClient · 服务配置和请求传输"]
    end
    live --> clip
    live --> raw
    live --> script["脚本线程和 Go 请求池"]
    script --> http
    script --> voice["角色分析、合成和同步播放"]
    qa --> flow["QuestionFlow · 主线程切换状态"]
    flow --> read["video-transcript · 低优先级提取"]
    read --> clip
    read --> raw
    read --> snap["按时间排列的原文快照"]
    snap --> ask["video-question · 组装上下文与提问"]
    flow --> ask
    ask --> http
    flow --> store["conversation-store · SQLite 串行读写"]
    ask --> store
    store --> qa
    qa --> preview["点出处才打开预览"]
```

[标签切换](android/src/main/java/ToolTabs.kt)保留另一页的状态。问答按需初始化，不创建翻译、断句、角色分析或配音任务。已有同传任务仍按原来的状态运行。[问答流程](android/src/main/java/QuestionFlow.kt)分别记录提取和回答的任务版本。停止回答保留输入草稿，停止提取仍可询问已有原文。换视频使两类旧回调失效，换对话只取消原对话的回答。

[原声识别](android/src/main/java/TranscriptSource.kt)按视频、分 P、时长和识别方式复用已有的 30 秒或 60 秒原文。缺失时，同一来源的同一分钟只允许一个写入者，另一个任务拿到执行权后会再次查缓存。音轨下载按分 P 协调，不同视频的耗时操作可以并行。问答在同传缓冲或内存紧张时延后开始下一个识别窗口。

[原文提取](android/src/main/java/VideoTranscript.kt)先发布已有片段，再填补缺失区间。进度只累加实际覆盖的时间。发送时采用当时的一份快照，提取到的新内容供下一轮使用。还没有任何文字时，已提交的问题等首段有效文字到达后再发送。

## 上下文与对话管理

- 问答服务、模型、推理强度、语音识别单独保存。首次初始化复用已有服务选择，普通 DeepSeek V4.1 Flash 的问答强度初始为高。同传的「快速配音」开关不改变问答强度。服务被删除后需要重新选择。
- 同一对话沿用一个会话标识。每次发送都调用模型，请求带上原文、已有问答和新问题。原文放在前部，服务端可以复用相同前文。回答下的「用量」显示接口实际返回的输入、输出、推理和缓存统计，缺失数据不算作零。
- [上下文预算](android/src/main/java/QuestionContext.kt)按模型声明的窗口和输入限额规划，为回答留出空间。一般会带上全部原文和全部轮次，没有固定轮数上限。超出估算预算时，保留最近的完整轮次，再优先选择提问中的时间点、上轮出处、相关片段及全片分散样本。回答下会标明是否节选。换用长上下文模型后仍能读到本地保存的全部对话。
- [对话记录](android/src/main/java/QuestionHistory.kt)按视频和分 P 分开，存放在应用内的 SQLite 数据库。每轮只追加一次问题、回答、出处和用量。对话列表只读名称、时间和计数。新对话沿用原文，重命名保留上下文。清空会换用新会话标识。可以删除单个对话，也可从问答首页删除某个视频的全部问答。删除不改同传播放历史、进度和原文缓存。

## 复测入口

[问答和上下文测试](android/src/test/java/QuestionPromptTest.kt)覆盖长对话、缓存统计、时间出处校验和取消。[原文测试](android/src/test/java/VideoTranscriptTest.kt)覆盖分段提取、缺失区间、旧缓存兼容和并发。播放、角色与合成部分见[同传架构](architecture.md)。
