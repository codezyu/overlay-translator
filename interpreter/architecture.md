# 同传 0.23.2 的播放与线程架构

![从触控、字幕或音频到中文配音的线程分工](architecture.svg)

[单独打开线程图](architecture.svg)可以点模块查看源码。蓝色是主线程，绿色是后台任务，紫色标出同一时刻只能处理一项工作的资源。框表示职责，多个框可以复用一个执行器。原生模型、媒体解码器和 WebView 还会使用内部线程。

## 从粘贴链接到听到第一句

1. [输入框](android/src/main/java/LinkInput.kt)识别一次粘贴的 BV 号、视频链接或 B 站分享文本，替换已有内容。右侧清空键保留焦点。逐字输入和一般编辑沿用系统行为。
2. 已有中文字幕先按本地规则生成可播放脚本。外语字幕先翻译。没有字幕才按设置启动语音识别。[脚本队列](android/src/main/java/DubbingPipeline.kt)与识别预取可以并行。若当前段的文本和断句已确定，独立语气请求仍在进行，边播模式可以先用完整句。跨批残句继续留到下批，用户选择「等全片」时仍等结果完成。
3. [合成调度](android/src/main/java/SpeechScheduler.kt)先找第一处没有音频的必读句。角色结果还没到时沿用可用的音色。合成成功立即尝试补下一句。手动改角色音色保留正在读的一句，重新检查后续任务。
4. [播放会话](android/src/main/java/PlaybackSession.kt)只接受当前时钟。前台读 WebView，回桌面后由[原生音轨或配音时钟](android/src/main/java/BackgroundAudio.kt)推进。回前台时交还位置。[前台服务](android/src/main/java/PlaybackService.kt)负责媒体通知和命令回传。

[本地音色的启动时机](android/src/main/java/VoiceStartup.kt)由入口决定。普通打开空白首页时只显示已保存的音色，载入视频时才在后台加载模型，和链接解析并行。从 B 站直接分享进来时立即加载。手选音色或切到只听原声会取消待加载的默认音色。

[重试分析](android/src/main/java/ScriptRetry.kt)只重启当前脚本任务，复用播放器、已解析的视频和分析音轨。新脚本覆盖当前位置后才替换旧时间轴。手动「重新解析」、切换视频或更改服务配置仍会重新载入。网页暂停初始化时，临时零秒和自动跳转不会清掉续播记录。主动拖回开头仍可从头播放。

## 哪些工作会互相等待

| 工作 | 线程归属 | 限制与失效条件 |
|---|---|---|
| 触控、时钟和播放命令 | Android 主线程 | WebView 仅保留一个有效查询，超时一秒可重新发起。指令不等查询。无视频停查，主动暂停后约 350 毫秒查一次，播放时约 100 毫秒。字幕定位在 Kotlin 原数组二分，保留左闭右开区间。 |
| [分析音轨](android/src/main/java/AnalysisAudio.kt) | 使用发起读取的后台线程 | 同一次载入共用下载和解码入口，串行读取。跳转取消旧读取，切视频隔离缓存。原声播放器独立取流。 |
| [声纹与样本筛选](android/src/main/java/SpeakerAnalysisWorker.kt) | 一个低优先级线程持有原生模型 | 一个窗口提交后再取下一窗。余量紧张时暂缓远处窗口，视频卡顿时暂缓新分析。分段、阈值、声纹模型和样本评分规则沿用 0.22.9。 |
| [角色合并](android/src/main/java/RoleProjection.kt) | 复用后台线程池，按视频串行处理 | 合并声纹、Go 提示与人工修正。保留已接收的声纹窗口，重复刷新只保留最新请求。界面接收快照，已关闭会话的结果失效。 |
| [语音任务](android/src/main/java/SpeechWorkers.kt) | 本地、个人、云端、系统音频各自按需排队 | [Narrator](android/src/main/java/Narrator.kt)只跟踪一项有效合成。规划、临时文件创建和回收复用系统音频队列。旧任务晚到只清理自己的文件。 |
| [个人音色](android/src/main/java/VoiceAdmission.kt) | 现有后台任务共用一个 ZONOS 引擎 | 播放中先当前句、再临近句。暂停时手动试听优先。进入引擎前复查有效性，已启动的推理不强行打断。 |

## 怎样控制开销

**可播余量**只算到第一处缺口，再按播放倍速折算。比如第二句没准备好，后面的十句即使都已生成也不能用来推迟第二句。[播放预算](android/src/main/java/PlaybackBudget.kt)根据近期合成与提取耗时确定预取范围。优先保证最近四句，远处本地预取以 30 至 90 秒为目标，视频卡顿时收紧。云端最多预取四句。自动提取与增强要等到余量稳定 1.5 秒，缓冲不足立即停止派发新任务。

**音频缓存**按需保留 16 kHz 单声道 Float32。只做声纹时最多保留 5 秒，约 0.32 MB。包含语音识别时最多保留 60 秒，约 3.84 MB。数值只计保留的采样，不含正在使用的窗口和模型。缓存须完整覆盖请求，且请求起点或实际解码起点一致。AAC 从不同位置开始解码时，重叠时间内的采样可能不同。遇到这种情况会重解，避免改变原来的转写与分人结果。[流式重采样](android/src/main/java/PcmResampler.kt)直接处理解码器输出，减少临时数组。

**音色库、配置和实际播放**分别保存。提取和增强只更新库，默认音色与角色指定独立。合成结果同时记录请求音色与[实际音色](android/src/main/java/VoicePlaybackState.kt)，便于识别失败回退。跨视频的人物相似度建议仍在[多人配音设计](speaker-architecture.md)中。

## 回归检查

- [重试](android/src/test/java/ScriptRetryTest.kt)与[续播](android/src/test/java/ResumePointTest.kt)覆盖重复点击、切换视频、手动回到起点和初始化回零。
- [播放与链接](android/src/test/java/PlaybackSessionTest.kt)检查过期查询、前后台交接、字幕边界和粘贴替换。
- [角色合并](android/src/test/java/RoleProjectionTest.kt)检查窗口按序提交、过期结果和手动反馈。
- [音色启动](android/src/test/java/VoiceStartupTest.kt)检查空白首页、分享入口、切换选择和重复载入。
- [合成调度](android/src/test/java/SpeechSchedulingTest.kt)检查缺口、暂停试听、跳转清理和任务优先级。
- [解码与缓存](android/src/test/java/PcmResamplerTest.kt)逐采样对照旧实现，覆盖分包、截断、起点冲突和容量限制。
- 真机交替对照同一音轨的解码耗时、进程 CPU、内存、转写与角色归属。另测触控到可见反馈、后台连续播放和回前台是否重音。离线一致性只能说明输出有没有改变，识别准确率需要人工标注。
