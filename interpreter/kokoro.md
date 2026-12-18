# Android 接入 Kokoro v1.1 中文男女声

建议把 Kokoro v1.1 加入可选本地音色包，保留 Matcha Baker 和 VITS AISHELL-3。用户可以先试听中文男声，也可以把其他女声与 Baker 比较。音色数量和音质分开评估，目前没有同机试听结果支持替换默认音色。

## 选对中文音色

[sherpa-onnx 官方音色表和试听](https://k2-fsa.github.io/sherpa/onnx/tts/all/Chinese-English/kokoro-multi-lang-v1_1.html)列出 103 个音色。按表中的前缀统计，中文男声 45 个，中文女声 55 个。下表使用合成接口接收的零起始编号 sid。

| 分组 | sid 范围 | 可用于核对的样例 |
| --- | --- | --- |
| 中文男声 | 58 至 102 | 58 对应 zm_009，59 对应 zm_010，102 对应 zm_100 |
| 中文女声 | 3 至 57 | 3 对应 zf_001，49 对应 zf_085，57 对应 zf_099 |
| 英文女声 | 0 至 2 | af_maple、af_sol、bf_vale |

版本间编号不同。v1.0 的 49 是男声云健，v1.1 的 49 已换成女声。音色名中的数字也不等于 sid。把官方表逐项保存为包内音色目录，每项记录 sid、原名、语言和性别。列表可按中文男声、中文女声分组，点击时始终传原始 sid，不能传筛选后的列表下标。

## 音色包和推理配置

[官方模型清单](https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/kokoro.html)提供未量化包 `kokoro-multi-lang-v1_1.tar.bz2` 和量化包 `kokoro-int8-multi-lang-v1_1.tar.bz2`。用未量化包建立试听基准，另测 INT8 在目标手机上的内存、速度和听感。两者使用不同的包 ID 和安装目录，避免混用权重和音色文件。

- [VoicePacks.kt](android/src/main/java/VoicePacks.kt) 增加 `KOKORO` 类型。沿用按需下载和断点续传。按实际归档登记模型文件、`voices.bin`、`tokens.txt`、中英文词典和 `espeak-ng-data`。解压时保留数据目录层级，安装完成前检查配置引用的文件是否齐全。具体文件名、大小和校验值从发布包核验后录入。
- [SherpaTts.kt](android/src/main/java/SherpaTts.kt) 为 Kokoro 单独构建模型配置。将权重、音色、词表、数据目录和词典的绝对路径分别传给 `model`、`voices`、`tokens`、`dataDir` 和 `lexicon`。按项目锁定的 sherpa-onnx Android AAR 核对 Kotlin 参数和词典顺序。初始化后检查 `numSpeakers()` 与目录是否一致。数量不符时提示包版本不匹配，保留原来的音色选择。
- [VoicePicker.kt](android/src/main/java/VoicePicker.kt) 让试听和正式播放共用同一个包 ID 与 sid。首次打开中文男声列表时，可从 58 号开始试听。用户确认后再保存，取消试听时恢复之前的选择。
- [Narrator.kt](android/src/main/java/Narrator.kt) 复用本地合成线程。同包换人只改变传给 `generate(text, sid, 1.0f)` 的 sid。清理尚未播放的旧音色文件，忽略旧选择对应的迟到结果。继续由 [LinePlayback.kt](android/src/main/java/LinePlayback.kt) 控制逐句语速，避免在合成和播放两处重复加速。

## 如何判断能否达到 Baker 的听感

在同一台手机上用同一组字幕合成 WAV，统一播放音量，先用原速盲听，再在应用里按实际字幕时长播放。男声和女声分别记录自然度、清晰度和长时间听感。用 Baker 作参照，保留原始 WAV，方便区分模型发音问题和播放变速引起的颤音。

| 试听文本 | 检查重点 |
| --- | --- |
| 好吧，那我们明天再聊。 | 尾字重复、短句停顿、句尾截断 |
| 重庆这家银行，下周一开始营业。 | 多音字和断句 |
| 12 月 18 日，增长了 3.5%。 | 日期、小数、百分号 |
| 今天我们用 Android 手机测试 AI 配音。 | 中英文切换和缩写 |

记录设备型号、包版本、sid、冷启动耗时、首句等待、峰值内存和连续合成耗时。用合成耗时除以生成音频时长衡量能否持续跟上原速播放。另用连续短字幕检查预合成队列是否断音。切换男声和女声后重开页面，确认试听、实际朗读和恢复的音色一致。
