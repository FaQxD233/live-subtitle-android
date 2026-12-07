# AGENTS.md

本文件记录在本仓库内工作时必须遵守的项目约定。

## Git 工作流

- 所有提交直接提交到 `main` 分支。
- 不新建分支，不发起 Pull Request。

## 按设计如此（2026-12-07 用户确认，审查时不要再当问题报）

- CI 工作流只手动触发、只做构建，不跑单元测试（`ccde9cc` 回退时去掉的测试步骤
  不用补回来）。
- 从悬浮窗打开设置页或导出对话框时，悬浮窗照样盖在上面，不自动收起。
- 主界面的开始/停止按钮跟的是管线是否在跑：暂停时显示「开始」，主界面不提供结束
  这次运行（关掉悬浮窗）的入口，结束用悬浮窗的关闭按钮或通知栏的「停止」。

## API 事实备忘（实测，勿再踩坑）

- 默认模型是 `gemini-4-live-translate`（2026-12-02 发布，Stable；2026-12-03 用户在
  旧版软件里改模型名验证可用）。下面写明 3.5 的几条，除注明外 4 没有逐条复测。
- `gemini-4-live-translate` 文档写的输入 token 上限是 16,384（3.5 是 131,072），音频
  每秒约 25 token。`triggerTokens` 和 `slidingWindow.targetTokens` 在 proto 里是
  `optional int64`，显式写 `"0"` 就是 0，不是「用默认值」；Cloud 文档给的 trigger
  下限是 5,000。现值 8192 / 2048 按 16k 窗口取（`GeminiClient` 的 `COMPRESSION_*`
  常量），**不要改回 0/0**。
- 4 的长会话（2026-12-03 用 `live-api-demo/probe_compression.py` 实测：循环 10 秒录音、
  按实时速度连续推流 13 分钟约 740 秒音频，断线后带句柄续接 10 到 14 次）：
  8192/2048 和 0/0 都被接受；**开压缩和完全不开压缩都没出错**，没测到 16k 上限的
  影响。文档说不开压缩的纯音频会话限 15 分钟，这次没覆盖到。连续输入时从不发
  `turnComplete`；`usageMetadata` 约每秒一条、输入输出各 25 token，是增量不是累计，
  看不出上下文大小。译文转写在 4 上仍是增量片段。本机到 Google 的 WebSocket 每
  10 到 230 秒会无关闭帧断开一次，测试脚本必须像 App 一样续接。
- 4 的两路并行（2026-12-07 用 `live-api-demo/probe_two_way.py` 实测，两次结果一致：同一个
  Key 同时开目标 `zh-CN` 和 `en` 两路，都设 `echoTargetLanguage=false`，推同一段系统 TTS
  合成的中英交替对话）：两路都被接受；两路都转写全部输入（含自己不翻的那几句），时间
  只差零点几秒；和说话人同语言的那一路之后保持安静，**但每次开始后的第一句会被它复述
  一遍**；两路都**不间断地下发音频**（约每秒 1 秒，译文之间是静音，RMS 低于 0.01），
  所以播放器只能混音，不能「一路播完再播另一路」，判断「正在说话」要看响度不能看有没有
  数据。`usageMetadata` 形如 `{promptTokenCount: 25, responseTokenCount: 25, ...}`，
  约每秒一条，是增量。
- Live Translate 模型（`gemini-3.5-live-translate-preview`）的
  `generationConfig.responseModalities` **是摆设**（2026-10-19 用真实 API 实测）：
  `["TEXT"]` 会被正常接受（返回 `setupComplete`、无报错），但模型照样生成并持续
  推送 24kHz 音频（`modelTurn.parts[].inlineData`），且从不输出文本 part。
- 字幕文本来自 `outputAudioTranscription`（对模型**自己生成的语音**的转写），
  因此音频的云端生成与下行传输是拿到字幕的必要代价，客户端无法通过 modality
  规避。`playTranslation=false` 时 App 收到音频直接丢弃即可，**不要再尝试用
  TEXT-only 模态做省带宽/省算力优化**。
- `echoTargetLanguage` 的含义是「输入本来就是目标语言时是否复述」，与是否本地
  播放翻译无关（本地播放由 `playTranslation` 控制，B3 已拆分）。
- `inputTranscription` / `outputTranscription` 是**增量片段**（2026-10-20 用
  `live-api-demo/test_text_modality.py` 实测）：每条只带新增的文字并自带前导空格，
  例如 `'Hello. This is a'`、`' test of the live'`、`' translation'`，直接拼接即可。
  **不要再按「新片段以上一片段开头就替换」的累积式规则合并**，那样会吞掉恰好重复的
  片段（例如「谢」+「谢」）。
