# 同传的播放与配音架构

![播放与配音架构](architecture.svg)

实线框表示 0.22.7 的职责分布，箭头表示数据流。虚线框是下一步准备拆出的模块。每个模块先在现有 Android 工程内形成独立接口。

## 三个容易混淆的状态

- **个人音色库**保存样本、声纹和收藏状态。提取或增强只更新库，不能改默认设置和角色绑定。
- **配置**保存默认音色与角色指定。取消个人默认时优先选择已安装的同类本地音色，无可用包时尝试系统中文语音。保留样本和角色指定，删除需要另行确认。
- **实际播放**由合成结果提供。[PreparedSpeech](android/src/main/java/VoicePlaybackState.kt) 同时记录请求音色和实际音色，便于界面解释回退。手动重选时重新调度后续句，避免打断正在播放的一句。

## 下一步拆分顺序

1. 从 [MainActivity](android/src/main/java/MainActivity.kt) 抽出播放会话，统一管理前后台时钟、跳转和视频切换。切换视频递增会话编号，拒绝旧回调。验收时连续切换视频、回桌面、再返回，只有一路声音。
2. 从 [Narrator](android/src/main/java/Narrator.kt) 抽出合成调度，按会话、句子、读法、音色版本隔离缓存。手动改音色只失效受影响的后续句。验收时模拟旧请求晚到、个人音色超时和删包，检查字幕、音色标识与声音一致。
3. 从 [MultiSpeakerEngine](android/src/main/java/MultiSpeakerEngine.kt) 抽出样本筛选，允许单独取消增强任务。验收时关闭提取，原有角色仍能用已保存音色连续播放。

## 0.22.8 的线程边界

[SpeechWorkers](android/src/main/java/SpeechWorkers.kt) 分开调度本地模型、个人音色、云端请求和系统音频后处理。每条队列按需启动，单个本地模型的加载、推理和关闭保持顺序。[CloudSpeechQueue](android/src/main/java/CloudSpeechQueue.kt) 管理取消和错误，旧请求返回时只清理自己的文件。个人音色试听独立排队，快速切换会跳过过期任务，播放器异步准备。

Narrator 目前仍只保留一个待合成的句子。分开队列可以隔离慢任务，并不意味着同时生成多句。

## 0.22.9 的模块边界

[多人配音模块图与验证方法](speaker-architecture.md) 中的相似度评估仍为设计。此版沿用原有的分段、声纹提取、登记阈值、窗口规划和角色匹配算法。

- SpeakerAnalysisWorker 独占原生模型和音轨解码器。只允许一个在途窗口，提交后再取下一窗。无任务时等待事件，关闭本地识别时释放模型。SpeakerSampleSelector 负责候选采样，自动提取关闭时仍保留声纹判断。
- SpeakerTimeline 每次接收窗口时合并已覆盖区间。只保留最近一次字幕时间轴匹配，时间变化、视频结束状态变化或收到新窗口都会使其失效。RoleResolver 重新合并 Go 提示、人工修正与人物合并。VoiceResolver 只做选音。
- 解码时按原采样率估计缓冲区大小，重采样直接读缓冲区。分析阶段的百分比通知间隔至少 250 毫秒，阶段切换与完成单独通知。仅更新进度时不重建选音和字幕。
- SpeechPrefetch 沿用当前句优先、云端最多预取四句、视频卡顿时缩短本地预取范围的规则。磁盘余量最多每秒查询一次。SpeechOutput 管理音频后处理。PlaybackServiceController 统一管理播放服务和音频监听，前后台时钟仍由 MainActivity 协调。
