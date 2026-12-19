# 同传 0.23.4 的播放与线程架构

![从触控、字幕或音频到中文配音的线程分工](architecture.svg)

[单独打开线程图](architecture.svg)可以点模块查看源码。蓝色是主线程，绿色是后台任务，紫色标出同一时刻只能处理一项工作的资源。框表示职责，多个框可以复用一个执行器。原生模型、媒体解码器和 WebView 还会使用内部线程。

## 从粘贴链接到听到第一句

1. [输入框](android/src/main/java/LinkInput.kt)识别一次粘贴的 BV 号、视频链接或 B 站分享文本，替换已有内容。右侧清空键保留焦点。逐字输入和一般编辑沿用系统行为。
2. 已有中文字幕先按本地规则生成可播放脚本。外语字幕先翻译。没有字幕才按设置启动语音识别。[脚本队列](android/src/main/java/DubbingPipeline.kt)与识别预取可以并行。若当前段的文本和断句已确定，独立语气请求仍在进行，边播模式可以先用完整句。跨批残句继续留到下批，用户选择「等全片」时仍等结果完成。
3. [合成调度](android/src/main/java/SpeechScheduler.kt)先找第一处没有音频的必读句。角色结果还没到时沿用可用的音色。合成成功立即尝试补下一句。手动改角色音色保留正在读的一句，重新检查后续任务。
4. [播放会话](android/src/main/java/PlaybackSession.kt)只接受当前时钟。前台读 WebView，回桌面后由[原生音轨或配音时钟](android/src/main/java/BackgroundAudio.kt)推进。回前台时交还位置。[前台服务](android/src/main/java/PlaybackService.kt)负责媒体通知和命令回传。

[本地音色的启动时机](android/src/main/java/VoiceStartup.kt)由入口决定。普通打开空白首页时只显示已保存的音色，载入视频时才在后台加载模型，和链接解析并行。从 B 站直接分享进来时立即加载。已选的个人音色可在视频载入阶段预热共享引擎。手选音色或切到只听原声会取消待加载的默认音色。

[重试分析](android/src/main/java/ScriptRetry.kt)只重启当前脚本任务，复用播放器、已解析的视频和分析音轨。新脚本覆盖当前位置后才替换旧时间轴。手动「重新解析」、切换视频或更改服务配置仍会重新载入。网页暂停初始化时，临时零秒和自动跳转不会清掉续播记录。主动拖回开头仍可从头播放。

## 哪些工作会互相等待

| 工作 | 线程归属 | 限制与失效条件 |
|---|---|---|
| 触控、时钟和播放命令 | Android 主线程 | WebView 仅保留一个有效查询，超时一秒可重新发起。指令不等查询。无视频停查，主动暂停后约 350 毫秒查一次，播放时约 100 毫秒。字幕定位在 Kotlin 原数组二分，保留左闭右开区间。 |
| [分析音轨](android/src/main/java/AnalysisAudio.kt) | 使用发起读取的后台线程 | 同一次载入共用下载和解码入口，串行读取。跳转取消旧读取，切视频隔离缓存。原声播放器独立取流。 |
| [声纹与样本筛选](android/src/main/java/SpeakerAnalysisWorker.kt) | 一个低优先级线程持有原生模型 | 一个窗口提交后再取下一窗。余量紧张时暂缓远处窗口，视频卡顿时暂缓新分析。分段、阈值、声纹模型和样本评分规则沿用 0.22.9。 |
| [角色合并](android/src/main/java/RoleProjection.kt) | 复用后台线程池，按视频串行处理 | 合并声纹、Go 提示与人工修正。保留已接收的声纹窗口，重复刷新只保留最新请求。界面接收快照，已关闭会话的结果失效。 |
| [语音任务](android/src/main/java/SpeechWorkers.kt) | 本地、个人、云端、系统音频各自按需排队 | [播放协调器](android/src/main/java/Narrator.kt)通过[任务表](android/src/main/java/SpeechJobs.kt)跟踪至多两句，可乱序完成，按时间轴播放。规划、临时文件创建和回收复用系统音频队列。旧任务晚到只清理自己的文件。 |
| [个人音色](android/src/main/java/VoiceAdmission.kt) | 现有后台任务共用一个 ZONOS 引擎 | 播放中先当前句、再临近句。暂停时手动试听优先。不同句可并行准备文件与后处理，共用一个 GPU 推理入口。进入引擎前复查有效性，从实际获得执行权开始计算超时。 |

## 同一视频的翻译请求怎样调度

- 每个视频分 P 复用一个 [Go 会话](android/src/main/java/GoSession.kt)。请求显式传递相邻原文、已有译文和角色提示。翻译、断句和语气使用同一份 Go 服务与模型时可以合并。单独指定模型的任务会保留各自的请求路径。
- [调度策略](android/src/main/java/ResourceScheduler.kt)根据可播余量、倍速和近期耗时选择合批或并发。先处理 30 秒，余量充足时放大批量。需要追赶时，按近期单批耗时除以该段播放时间的 75% 向上取整，逐步放开到最多 4 路。首批很慢时，每经过一次该时间预算，检查是否能多发一个相邻窗口。暂停、等待全片、视频缓冲或内存紧张时不再并发预取。
- [请求队列](android/src/main/java/GoScriptQueue.kt)复用相同的会话 ID，提前处理的窗口只读取已就绪的相邻原文。上句明显残缺、待复核或原文没准备好时，按顺序衔接。完成较早的后文也占用队列位置。只有脚本线程按序取回结果、校验行数并更新缓存与时间轴。跳转和切视频会让旧任务失效。
- 并发上限只约束当前视频的翻译请求。独立的语气、角色、复核等任务仍按各自配置运行。配音另有两句的限制，个人音色只用一个 GPU 引擎。

## 运行状态

[任务记录](android/src/main/java/RunMetrics.kt)只在工作开始、结束或取消时更新。翻译速度按最近最多四批通过校验的请求计算，用覆盖的媒体时长除以最早开始至最晚结束的时间，再按当前倍速折算。重叠时间只计算一次。1× 表示这一阶段能跟上播放，后续语气、配音与视频缓冲仍可能造成等待。

[状态页](android/src/main/java/RuntimePage.kt)打开后，[采样器](android/src/main/java/ProcessSampler.kt)复用后台线程，每 2 秒读取一次主进程 CPU 累计时间和驻留页数。关闭或切后台后取消刷新。CPU 指平均占用核心数，RSS 包含共享内存。个人音色展示引擎当前任务和排队数量。采样数据只在内存中使用。

## 怎样控制开销

**可播余量**只算到第一处缺口，再按播放倍速折算。比如第二句没准备好，后面的十句即使都已生成也不能用来推迟第二句。[资源调度模块](android/src/main/java/ResourceScheduler.kt)读取播放进度、连续可播边界、近期合成与提取耗时、视频缓冲及内存压力。它只计算策略，不启动线程或持有模型。

**派工规则**由现有工作队列执行。播放时余量低于近期合成耗时的三倍加 1.5 秒（限在 10 至 30 秒之间），可以同时准备两句。余量足够、暂停、视频卡顿或内存紧张时只派一句，不强行中断已开始的推理。云端合成同时最多一项。优先保证最近四句，远处本地预取以 30 至 90 秒为目标，视频卡顿时收紧。云端最多预取四句。自动提取与增强要等到余量稳定 1.5 秒，缓冲不足立即停止派发新任务。

**翻译批量**结合连续脚本和可播音频的较短余量，并由[批量控制器](android/src/main/java/AdaptiveBatch.kt)参考识别、翻译和合成的实测耗时。边播模式的 Go 翻译从 30 秒起步。有余量才扩大请求。优先恢复播放位置附近的缓存。大批量超时或响应格式异常时，[重试逻辑](android/src/main/java/TranslationBatch.kt)先补最近一段，保留上批残句及相邻语境，降低后续批量上限。鉴权或限额错误不会触发拆批重试。

**音频缓存**按需保留 16 kHz 单声道 Float32。只做声纹时最多保留 5 秒，约 0.32 MB。包含语音识别时最多保留 60 秒，约 3.84 MB。数值只计保留的采样，不含正在使用的窗口和模型。缓存须完整覆盖请求，且请求起点或实际解码起点一致。AAC 从不同位置开始解码时，重叠时间内的采样可能不同。遇到这种情况会重解，避免改变原来的转写与分人结果。[流式重采样](android/src/main/java/PcmResampler.kt)直接处理解码器输出，减少临时数组。

**音色库、配置和实际播放**分别保存。个人音色收藏后才进入跨视频可选列表。提取和增强只更新库，默认音色与角色指定独立。合成结果同时记录请求音色与[实际音色](android/src/main/java/VoicePlaybackState.kt)，便于识别失败回退。跨视频的人物相似度建议仍在[多人配音设计](speaker-architecture.md)中。

## 回归检查

- [请求队列](android/src/test/java/GoScriptQueueTest.kt)与[运行状态](android/src/test/java/RunMetricsTest.kt)覆盖乱序完成、跨句边界、跳转撤销、限流、并发时间折算及关闭页面后的采样停止。
- [资源调度](android/src/test/java/ResourceSchedulerTest.kt)、[任务表](android/src/test/java/SpeechJobsTest.kt)与[分批重试](android/src/test/java/TranslationBatchTest.kt)检查并发上限、过期回调、限流、上下文和大批恢复。
- [重试](android/src/test/java/ScriptRetryTest.kt)与[续播](android/src/test/java/ResumePointTest.kt)覆盖重复点击、切换视频、手动回到起点和初始化回零。
- [播放与链接](android/src/test/java/PlaybackSessionTest.kt)检查过期查询、前后台交接、字幕边界和粘贴替换。
- [角色合并](android/src/test/java/RoleProjectionTest.kt)检查窗口按序提交、过期结果和手动反馈。
- [音色启动](android/src/test/java/VoiceStartupTest.kt)检查空白首页、分享入口、切换选择和重复载入。
- [合成调度](android/src/test/java/SpeechSchedulingTest.kt)检查缺口、暂停试听、跳转清理和任务优先级。
- [解码与缓存](android/src/test/java/PcmResamplerTest.kt)逐采样对照旧实现，覆盖分包、截断、起点冲突和容量限制。
- 真机交替对照同一音轨的解码耗时、进程 CPU、内存、转写与角色归属。另测触控到可见反馈、后台连续播放和回前台是否重音。离线一致性只能说明输出有没有改变，识别准确率需要人工标注。
