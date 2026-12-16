# Nova 星语输入法（Android 端）

基于 **Kotlin + Jetpack Compose + Material Design 3（Material You）** 与桌面端同源本地神经网络（`ggml` + Nova `TreeLM`）打造的现代中文整句输入法。

## 核心特性

- **本地整句神经推理（离线即用）**
  - 内置基础模型 **Nova-1（GPT-2，111 MB）** + `charmap.tsv` 字符级前缀树增量 KV-Cache Beam Search，离线即可获得高精度中文整句输出；
  - 支持在设置中按需下载官方 **Nova-1 Lite（63 MB）**、**Nova-1 Large（Qwen3，290 MB）**、**Nova-1 Ultra（Qwen3，880 MB）** `.novaplugin` 模型包（支持存储/内存准入检查、单遍真流式解压与 SHA-256 校验）；Large / Ultra 在原生层直接运行与电脑端同源的通用 BPE（`bpe_v3`）音节同步多 token 束搜索与词库跳转；
  - 搭配 191k 万象+Nova 词库、35k Bigram 与本地持久化词库自学习；
  - **与电脑端一致的 2 音节记忆窗口 + 抗抖动滞回**：连续打字时只固定距句尾至少 2 个音节的已精排前文，最后 2 个音节仍允许 Stage-1/Stage-2 重新切分；退格或选词后完整重解，避免早期切分错误被永久冻结。
- **44dp 单行「待输出区」与原地变形纠错**
  - 顶部动态展开 22dp 原始拼音/双拼编码条 + 44dp 固定高度单行待输出/选词/原位改拼音原地变形切换；
  - 四态语义词块（高把握 / 模型改写 / 低把握存疑 / 手动锁定）+ 长句左侧溢出存疑跳转；
  - 支持正文内联预编辑（`setComposingText` + Span）、点击正文反推词块选词、以及受限宿主 App 的无感降级。
- **全拼 + 4 套官方双拼方案**
  - 原生支持星语全拼、自然码双拼、小鹤双拼、微软双拼、搜狗双拼（含可选键帽双拼提示）。
- **词库导入与自定义短语管理**
  - 支持在设置中直接导入 Rime `.dict.yaml`、`.txt` / `.tsv` 文本词库与桌面端 `.novaplugin` 词库包，实时开关或移除，全拼与 4 套双拼即时通用；
  - 支持手动添加 2–6 字整句词条（兼容空格全拼与自然码编码）以及自定义短语（支持 `{{date}}`、`{{time}}` 等动态模板），并在 Stage-2 神经推理中保护自定义词条不被改写。
- **Gboard 级布局、动效与真悬浮窗口模式**
  - 完整 Material Design 3 色阶分层（支持 Android 12+ Material You 动态取色），零 Ripple 瞬时反馈、零 AI 炫光装饰；
  - 零 `PopupWindow` IPC 平面按键气泡叠层（支持 30–300 ms 停留时长自定义 + 长按强调色高亮与拖离取消）；
  - **真悬浮窗口模式（Floating Mode）**：横竖屏皆可自由拖动与右下角缩放，并精准设置 `TOUCHABLE_INSETS_REGION` 实现外部点击穿透，彻底解决横屏挖孔屏两侧不对称问题；
  - 内置自由拖拽调高/抬升、独立 3×4 九宫格数字键盘、文本选择编辑面板、剪贴板历史（含置顶）以及可自由定制的顶部快捷功能栏。

## 直接安装使用

前往本仓库的 [Releases](../../releases) 页面下载最新的 `nova-ime-v0.7.4-arm64.apk`（适用于所有 64 位 ARM Android 8.0+ 手机，已内置基础 GPT-2 模型，原生库全面支持 Android 15/16 **16 KB 内存页对齐**，并在运行时自动区分 ARMv8.2+ dotprod/fp16 与 ARMv8.0 基线库）。

## 从源码构建

由于 `gpt2.gguf`（111 MB）超过 GitHub 单文件上限且 `ggml` 为外部 C/C++ 子模块，首次构建前请先运行依赖拉取脚本：

```bash
chmod +x scripts/prepare_deps.sh
./scripts/prepare_deps.sh

# 运行全量单元测试并构建 Release APK（arm64-v8a）
# 可选通过 NOVA_KEYSTORE_PATH / NOVA_KEYSTORE_PASSWORD / NOVA_KEY_ALIAS / NOVA_KEY_PASSWORD
# 或 ~/.nova-ime/signing.properties 注入正式发布签名密钥
./gradlew testDebugUnitTest assembleRelease
```

构建环境要求：
- JDK 17 或 21
- Android SDK 35（Build-Tools `35.0.0`）
- Android NDK `27.x` + CMake `3.22.1`

可选：在主机上直接回放 Android 的 Kotlin 解码栈 + 原生 `TreeLM`（不依赖真机，用于和电脑端对比准确率与耗时）：

```bash
./scripts/build_host_benchmark.sh
# 可选：指定 Qwen3 Large / Ultra 模型路径启用 bpe_v3 对比回放
NOVA_HOST_LIB=/path/to/libnova_host_jni.so \
NOVA_BPE_LARGE_MODEL=/path/to/large/model.gguf \
NOVA_BPE_ULTRA_MODEL=/path/to/ultra/model.gguf \
./gradlew testDebugUnitTest --tests 'com.novaime.android.HostNeuralBenchmarkTest'
```
该测试默认会被跳过，只有设置 `NOVA_HOST_LIB` 时才启用（内置 `gpt2.gguf` 自动参与回放，Large/Ultra 路径存在时自动执行 `bpe_v3` 对比回放）。

## 致谢与许可

- 核心神经语言模型推理框架与模型权重源自上游 [Nova Input Method](https://github.com/nova-ime) 项目与 [ggml](https://github.com/ggml-org/ggml)。
- 词库与双拼映射参考 [rime-wanxiang](https://github.com/amzxyz/rime-wanxiang) 与 [rime-ice](https://github.com/iDvel/rime-ice)。
- 本项目采用 **GPL-3.0** 协议开源，详见 [LICENSE](LICENSE)。
