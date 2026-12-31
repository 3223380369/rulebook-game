# 诡夜守则 · 规则怪谈多本地模型游戏（Rulebook）

> 规则由你写下，而「它」混迹其中。

玩家自定义规则的怪谈解谜 + AI 幸存者群像 + 狼人杀式审判投票，融合在一局里。多个本地 AI 模型分别驱动不同角色，支持 **Windows EXE**、**浏览器**、**安卓 APK** 三端；APK 可把 GGUF 模型装进手机本机离线跑（借鉴 PocketPal 的端侧思路）。

**当前工程形态**：电脑端是 Python + FastAPI 服务端与原生 HTML/JS 前端；安卓端是 **Kotlin + Jetpack Compose 原生 APK**，通过 JNI 桥调用 llama.cpp。仓库里还保留一份旧的 Python/Chaquopy 引擎副本（`android/app/src/main/python/`，由 `scripts/sync_android.py` 同步），**当前 APK 不再使用 Chaquopy/WebView 架构**。

---

## 一、三种玩法如何融合在一局里

**规则怪谈解谜探索**
- 开局写下任意规则（一行一条，可导入 .txt，可选「追加到场景基础守则」或「完全替换」）。内置 4 个场景：午夜医院、幸福里小区、末班地铁、24h 便利店。
- 系统把规则分成真规则与被篡改的假规则（「混合污染」模式，约 1/3 为假；关掉即全部真规则）。
- 遭遇事件的选项由你写的规则原句生成：遵守、违背，或稳妥退开。选择结果由**确定性规则引擎**结算（模型不裁定生死，避免小模型幻觉乱判）：验证为真标绿并给线索/道具；误信假规则扣 SAN 并被标记。
- 「仔细搜查」可佐证某条规则真伪，或探测同伴的污染读数（软线索，供你推理）。退开只给**带噪声的预感**，不再是确定答案。

**多模型 AI 幸存者群像**
- 5 名幸存者（林晚 / 陈默 / 老周 / 苏叶 / 阿凯）+ 1 名夜间广播主持人，共 6 个独立模型槽位，可绑定不同模型与后端。
- 开局随机 1~2 名幸存者是「它」伪装的异常：知道身份、吹捧假规则、误导投票、伪装无辜；正常幸存者只掌握部分规则片段，因此会真的互相质疑、反驳玩家。
- 玩家可随时发言提醒规则、质疑某人、拉票或自证清白。公开违背真规则、行事诡异也可能被煽动放逐。

**规则审判投票**
- 「结束探索」后先结算夜间私下行动与异常袭击，再让全体存活 AI 并行辩论，由主持人生成夜报。
- 你与所有存活 AI 同时投票并公布理由；唯一最高票者被放逐。放逐异常 → 黑雾崩解净化，全部净化则提前获胜；误杀无辜 → SAN -12，遗言揭一条未验证规则的真伪。
- 撑过设定夜数（3~5 夜）迎来黎明，按是否揪出全部异常给出「真正的黎明 / 惨胜」等结局，并揭晓规则真假与潜伏者名单。

未接任何大模型也能完整游玩：未连接模型的角色自动降级为内置「离线人格」（各有立场、信息差与投票逻辑），接入模型后自动切回真模型。

---

## 二、快速运行（电脑端）

```bash
pip install -r requirements.txt
python run_dev.py
```

启动窗口会打印：

- 本机游玩：`http://127.0.0.1:8787`
- 默认**只监听 127.0.0.1**。需要局域网 / 手机连接时：

```bash
python run_dev.py --lan          # 或设置 RULEBOOK_HOST=0.0.0.0
```

开启后**强制启用访问令牌**，窗口会打印带 `?token=` 的完整地址与令牌（可用 `RULEBOOK_TOKEN` 固定）。所有 `/api/` 与 `/v1/` 接口都校验令牌，支持请求头 `X-Rulebook-Token` 或 `Authorization: Bearer`。CORS 默认关闭，需要时用 `RULEBOOK_CORS_ORIGINS`（逗号分隔）指定白名单。请只在可信网络内开启局域网模式。

**Windows EXE 端**
- 在本机 Windows 10/11 装 Python 3.10+，双击 `packaging/build_windows_exe.bat`，约 3 分钟后在 `dist/Rulebook.exe` 得到单文件 EXE（发布包内为 `诡夜守则.exe`）。
- 或把仓库推到 GitHub → Actions → 「构建 EXE 与 APK 客户端」→ Run workflow；推送 main 会自动发布 Release，提供 `Rulebook-Windows.zip` 与 `Rulebook-Android.apk`。
- EXE 同样默认只监听本机；需局域网时设置 `RULEBOOK_HOST=0.0.0.0`，令牌规则同上。

> 当前沙箱是 Linux 且无 GPU，Windows PE 格式的 .exe 必须在 Windows 或 Windows CI 下编译；本项目已用同一份 `rulebook.spec` 在 Linux 完成二进制打包与独立运行验收。

---

## 三、安卓 APK 端

当前 APK 是 **Kotlin + Jetpack Compose 原生应用**，不依赖电脑网页，支持两种模式：

| 模式 | 模型在哪里跑 | 是否需要电脑/网络 |
|---|---|---|
| 手机本机离线玩 | 手机 CPU 上的 llama.cpp 原生引擎（JNI） | 不需要；模型下载完可完全断网 |
| 连接电脑游玩 | 电脑上的 Ollama / llama.cpp / 任意本地模型 | 需要电脑开机、同一 WiFi |

### 手机本机离线模式

- 引擎：`android/app/src/main/cpp/llama_bridge.cpp` 基于 llama.cpp b4659 源码用 NDK 交叉编译，由 `LocalModelRuntime` 单线程队列串行化推理。
- 使用模型自带 Jinja 聊天模板（失败回退 ChatML）、512 token 分块预填、KV 前缀缓存复用（面板显示 tok/s 与前缀命中）、上下文超长时保留 system 规则头与最新尾部、随机种子 + repeat_penalty 防复读、90 秒生成 deadline 与取消保护。
- LRU 内存保护：同驻模型上限 2 个，超出卸载最久未用；退出时先取消在途生成再释放会话，避免野指针崩溃。
- 下载模型：点「本地模型部署 / 状态」→ 一键部署，从 HF 镜像（失败切官方源、支持断点续传）下载 GGUF 到应用私有目录；也可「从手机存储导入 GGUF 模型文件」，导入后自动绑定到离线槽位。开局若本地有模型但槽位全离线，也会自动接入。
- 未下载模型前用内置离线人格，下完模型后角色切换为手机真模型。
- 顶部「语音朗读」开关用安卓系统离线 TTS 朗读夜报与幸存者发言（零额外下载、离线可用）。
- 另有全自动观战模式（AutoPilot 接管玩家直到终局）与执笔人动态剧本生成。

### 连接电脑游玩

1. 电脑端运行 `python run_dev.py --lan`（或 EXE + `RULEBOOK_HOST=0.0.0.0`），Windows 防火墙弹窗勾选「专用网络」允许。
2. 手机与电脑同一 WiFi，在 APK 启动页填入**启动窗口打印的带 `?token=` 的完整地址**，点「连接电脑游玩（手机控制电脑的大模型）」。
3. APK 会把 6 个角色槽位映射到电脑端同名的 6 个模型槽位，令牌通过 `Authorization: Bearer` 透传；电脑端由 `/v1/models` 与 `/v1/chat/completions` 提供 OpenAI 兼容代理，复用已部署的本地模型。

> 手机按返回键可随时退回模式/地址选择页，本机离线进度保留在后台。

### 编译好的安装包与自行构建

- Release 资产为 `Rulebook-Android.apk`（CI 默认使用 AGP 自动生成的 debug 签名）。
- **签名密钥不再入库**：复制 `android/keystore.properties.example` 为 `android/keystore.properties` 填入自己的签名；或在 CI 配置 `RELEASE_KEYSTORE_BASE64`、`RELEASE_KEYSTORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 四个 Secrets。未配置时 debug 构建回退默认 debug 签名。
- 自行构建：`bash scripts/build_android.sh`（需 JDK17+、Android SDK/NDK 26.3、CMake 3.22，并把 llama.cpp b4659 源码放在 `android/third_party/llama.cpp`）。
- 从旧版固定签名包升级需先卸载——**卸载会清除私有目录内已下载的 GGUF 模型**，建议卸载前记录配置或重装后重新下载。

---

## 四、把不同 AI 模型本地部署进项目（电脑端）

默认角色-模型分配（可在网页或 APK「本地模型部署 / 状态」面板任意修改）：

| 角色 | 定位 | 默认 Ollama 模型 |
|---|---|---|
| 主持人·旁白 | 夜间冷峻播报、审判总结 | `qwen2.5:3b` |
| 林晚·急诊护士 | 幸存者 1 | `qwen2.5:1.5b` |
| 陈默·程序员 | 幸存者 2 | `llama3.2:3b` |
| 老周·保安 | 幸存者 3 | `gemma2:2b` |
| 苏叶·研究生 | 幸存者 4 | `deepseek-r1:1.5b` |
| 阿凯·骑手 | 幸存者 5 | `qwen2.5:3b` |

**方案 A：Ollama（推荐，最适合多模型）**

安装 Ollama 后，在面板点「一键部署·省内存双模型」（只拉 `qwen2.5:3b` 和 `qwen2.5:1.5b`，多角色交叉扮演）或「部署·全部 5 个模型」；也可用 `scripts/pull_models_ollama.sh`（Windows 为 `.bat`）。

多模型并发建议（Windows 在系统环境变量设置后重启 Ollama）：
- `OLLAMA_NUM_PARALLEL=2`（每模型同时处理 2 路请求，减少排队）
- `OLLAMA_MAX_LOADED_MODELS=2`（16GB 内存建议 2；32GB+ 可设 4~5 让 5 个模型同驻）

程序自动清理 `<think>` 标签、超时（默认 60s）自动降级离线人格兜底。

**方案 B：llama.cpp 内置引擎（无需装 Ollama）**

面板点「内置引擎·快速双模型」：自动从 GitHub 拉取对应平台的 `llama-server`，从 HuggingFace（优先 `hf-mirror.com`，失败回退官方源）下载 GGUF 到 `user_data/runtime/gguf/`，并为每个不同 GGUF 启动独立本地进程与端口（11501、11502……），槽位自动改写为 `provider=llamacpp` 指向各自端口。N 卡可在 `app/models_config.json` 的 `llamacpp.gpu_layers` 设 99 启用 GPU 卸载。

该接口同样兼容 LM Studio / vLLM / 任意 OpenAI 兼容本地服务：把槽位 `provider` 改成 `openai` 或 `llamacpp`，填 `base_url`（如 `http://127.0.0.1:1234/v1`）和模型名即可。

**硬件配置参考**

| 你的电脑配置 | 建议模式 | 体验 |
|---|---|---|
| 8GB 内存 / 无独显 | Ollama 省内存双模型（1.5B + 3B Q4），或纯离线人格 | CPU 可跑，每次发言约 3~15 秒 |
| 16GB 内存 / 4~8GB 显存 | 3~4 个模型，`OLLAMA_MAX_LOADED_MODELS=2~3` | 流畅 |
| 32GB 内存 / 12GB+ 显存 | 全部 5 个不同模型同驻 | 真·全角色异构模型辩论 |

---

## 五、目录结构

```
rulebook/
├── run_dev.py                 # 本地一键启动（默认 127.0.0.1:8787；--lan 开局域网并打印带令牌地址）
├── requirements.txt
├── CHANGELOG.md               # 可验证变更记录（从原生版重新开始）
├── CONTRIBUTING.md            # 开发环境、提交前必跑、双份同步规矩、签名与令牌配置
├── rulebook.spec              # PyInstaller 单文件打包配置
├── packaging/                 # EXE 入口、图标、Windows 一键构建脚本
├── android/                   # Kotlin+Compose 原生 APK 工程（Gradle / JNI / llama.cpp 桥）
│   ├── app/src/main/java/     # 引擎、AI 调度、数据层、UI、JNI 运行时
│   ├── app/src/main/cpp/      # llama_bridge.cpp（KV 前缀缓存、chat template、deadline）
│   ├── app/src/main/python/   # 旧 Python 引擎副本（当前 APK 不使用，由 sync_android.py 同步）
│   └── keystore.properties.example
├── app/                       # 电脑端 Python 服务端
│   ├── main.py                # FastAPI：游戏/模型管理 API、OpenAI 兼容代理、令牌守卫
│   ├── models_config.json     # 6 个模型槽位默认配置与省内存预设
│   ├── config.py              # 路径、绑定地址、令牌与 CORS 配置
│   ├── engine/                # 状态机、规则解析与结算、4 个内置场景
│   ├── ai/                    # 统一模型层、并行调度、投票解析、离线人格
│   ├── models/manager.py      # Ollama 拉取 / llama.cpp 二进制与 GGUF 下载及多进程管理
│   └── static/                # 暗黑风网页前端（原生 HTML/CSS/JS，零构建）
├── scripts/                   # Ollama 拉模型、Android 构建、Python 引擎同步脚本
├── tests/                     # 5 个回归测试脚本（见下）
├── docs/                      # 叙事引擎、记忆上下文、PhaseHandler 设计文档
└── .github/workflows/build-clients.yml   # 云端构建 Windows EXE + Android APK 并发布
```

---

## 六、运行测试

```bash
python tests/smoke_test.py               # 全流程冒烟：自定义规则 + 多夜结局 + 降级兜底
python tests/audit_regression_test.py    # URL 规范化、PocketPal 并发/503 退避、安卓服务端净环境
python tests/bugfix_regression_test.py   # 投票编号、局清理、空规则、离线 seed、线索噪声等
python tests/security_regression_test.py # 本机绑定、令牌守卫、CORS、签名密钥外置
python tests/pc_bridge_regression_test.py # OpenAI 兼容代理、槽位映射、安卓连电脑令牌透传
python tests/gameplay_eng_regression_test.py # 污染语义/事件模板/投票口径、Zip Slip、GGUF 魔数、子进程回收
```

建议在干净环境先 `pip install -r requirements.txt pyyaml`。CI 的 `run-tests` job 跑的是同一组命令，三个构建/发包 job 全部依赖它；改动 Kotlin/C++ 后还需在 Android 环境跑 `gradle :app:assembleDebug`。详见 `CONTRIBUTING.md`。

---

## 七、历史版本能力与当前状态

README 早期章节描述过 Chaquopy/WebView 旧版的一些能力。**当前 Kotlin 原生 APK 与旧版实现不同**，下表说明实际状态，避免按旧文档配置却看不到效果：

| 旧版宣称 | 当前状态 |
|---|---|
| KV 前缀缓存复用、tok/s 与前缀命中显示 | ✅ 原生 JNI 版已实现并保留 |
| 内置引擎 C++ 升级（Jinja 模板、512 分块预填、随机种子、90 秒 deadline） | ✅ 已实现 |
| 夜间广播与角色语音朗读（系统离线 TTS） | ✅ 已实现 |
| 专属图标、Noto Sans SC 中文字体、GGUF 导入自动绑定、观战模式 | ✅ 已实现 |
| 安卓内存压力自动卸载 `onTrimMemory`、`/proc/meminfo` 的 `MemAvailable` 预检、`<7.2GB` 最多 1 个模型 | ✅ 已补齐：`maxResident()` 按 `MemTotal` 给 1/2 上限，加载前查 `MemAvailable`（不足先卸载其它会话，仍不足则放弃加载由离线人格兜底），`MainActivity` 覆写系统 `onTrimMemory` 回调 |
| 一键接入 MobiInfer / PocketPal 本机 API 吃 NPU（503 `server_busy` 退避、429 重试、`chat_template_kwargs.enable_thinking=false`、400 去字段重试） | ✅ 已补齐：`Providers.chatOpenAi` 客户端退避重试（最多 5 次）、400 去掉 `chat_template_kwargs` 再试，非 2xx 才降级离线人格 |
| ModelScope 优先的三线路下载源、GGUF 文件头校验 | ✅ 原生版本就有：`ModelDownloader.kt` 依次走 ModelScope → hf-mirror → HuggingFace，并用 `hasGgufMagic()` 校验魔数（上一版 README 误标为未实现，已更正） |
| 「连接电脑游玩」 | ✅ PC 端 `/v1/models` 与 `/v1/chat/completions` 代理，安卓侧解析 `?token=` 并按槽位名映射 |
| 规则污染语义、遭遇事件模板、双端投票口径 | ✅ 假规则按诱导性措辞加权抽样；补 `door` 事件模板消除错配；模型投票候选不再含玩家（双端一致） |
| 槽位并发、子进程回收、压缩包安全 | ✅ `AppConfig.slots` 同步包装 + `withSlots/snapshot`；`atexit` 回收 llama-server；Zip Slip 防护与 GGUF 魔数校验 |

> PocketPal 原版注意：其「本地 API 服务」需要 Plus 付费解锁（`isPlusUnlocked()`），免费用户建议直接使用《诡夜守则》内置 llama.cpp 引擎或开源的 MobiInfer。

---

## 八、版本说明与已知限制

- **版本号现状**：`android/app/build.gradle.kts` 的 `versionName` 为 `2.0.0-native`（`versionCode 5`），代码注释迭代标记到 v2.3.x，CI 的 Release 名为中性的「构建包 #运行号」。历史 README 曾标 v1.3.0、历史 Release tag 也固定为 `v1.3.0-<run_number>`，属早期遗留，不代表当前架构。
- **Kotlin/C++ 改动需在 Android 环境实机编译**：CI 会跑 `gradle :app:assembleDebug`；本地构建需 JDK17+、Android SDK/NDK 26.3、CMake 3.22 与 llama.cpp b4659 源码。
- **已知待改进**：`prebuilt/` 目录未随仓库分发（已被 .gitignore 忽略），请从 Release 下载产物；安卓 `llama-server` 子进程仅在进程退出时统一回收，运行中途崩溃的进程暂不自动重启；Kotlin 侧仍缺单元测试（当前以静态守卫 + Python 侧回归测试覆盖）。
