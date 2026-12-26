# 诡夜守则 · 规则怪谈多本地模型游戏（Rulebook）

> **v1.3.0 正式版**：全新专属图标与中文名「诡夜守则」、内置无拼音注音中文字体、修复手机端本地引擎启动崩溃（`/tmp/models` 权限错误）、固定签名可直接覆盖安装、深度适配 PocketPal / MobiInfer 本机 API。

> 规则由你写下，而「它」混迹其中。

这是一个可运行的**规则怪谈**游戏完整工程：**规则由玩家自由填写**，游戏内把**多个不同本地 AI 大模型**分别部署给不同游戏角色驱动，并同时融合了三种玩法：**怪谈解谜探索 + AI 幸存者群像 + 狼人杀式规则审判投票**。支持 **Windows EXE 端、安卓 APK 端、浏览器端**。

---

## 一、三种玩法如何融合在一局里

1. **规则怪谈解谜探索（探索阶段）**
   - 开局你写下任意规则（一行一条，可导入 `.txt`，可选"追加到场景基础守则"或"完全用我写的规则替换"）。内置 4 个场景：午夜医院、幸福里小区、末班地铁、24h 便利店。
   - 系统会把规则分成**真规则**与被人篡改的**假规则**（可切换"全部真规则"模式）。
   - 在房间「探索」触发遭遇事件时，**选项直接由你写的规则原句生成**：遵守还是违背，或是稳妥退开观察（退开给真假倾向预感，不直接揭晓）。
   - 选择结果由**规则引擎确定性结算**（模型不裁定生死，避免小模型幻觉乱判）：验证为真会标绿、获得线索/道具；误信假规则会扣 SAN 并标记。
   - 「仔细搜查」可直接找到佐证某条规则真伪的交接记录，或探测某位同伴的**污染读数**（软线索，供你推理）。
2. **多模型 AI 幸存者群像（贯穿全程）**
   - 5 名性格迥异的幸存者（林晚/陈默/老周/苏叶/阿凯）+ 1 个夜间广播主持人，共 **6 个独立模型槽位**，每个角色可绑定**不同的本地模型、不同的推理后端**。
   - **信息差与秘密身份**：开局随机 1~2 名幸存者被设定为「它」伪装的**异常**，异常知道自己身份并会**故意吹捧假规则、误导大家去送死、投票给清醒的好人**，同时努力装无辜。正常幸存者各自只掌握部分（可能不完整的）规则片段，因此会真的吵架、互相质疑、反驳玩家。
   - 玩家可随时在输入框**发言**提醒规则、质疑某人、拉票或自证清白（公开违背真规则、行事诡异的玩家也可能被异常煽动大家投票放逐）。
3. **规则审判投票（夜间审判阶段）**
   - 点「结束探索，进入夜间审判」：系统先结算夜间各幸存者的私下行动与异常袭击，再让全体存活 AI 并行发言辩论，最后由**主持人模型**生成冷峻夜报。
   - 进入投票：你与所有存活 AI 同时投票并公布**每个人的投票对象与理由**。最高票者被放逐：
     - 放逐的是异常 → 当场黑雾崩解净化；**全部异常被净化则提前获胜（真结局：黎明之前，雾散了）**。
     - 误杀无辜 → SAN -12，无辜者遗言会喊出**一条未验证规则的真实真伪**，帮你纠错。
     - 若你被最高票投出（且非平票）→ 触发坏结局「多数人的善意」。
   - 撑过设定夜数（3~5 夜）迎来黎明则根据是否揪出全部异常给出「真正的黎明 / 惨胜」结局，并揭晓所有规则真假与潜伏者名单。

---

## 二、快速运行（电脑端，3 秒开玩）

### 方式 1：直接用 Python 跑（推荐开发调试）
```bash
pip install -r requirements.txt
python run_dev.py
```
启动后终端会打印：
- 电脑浏览器游玩：`http://127.0.0.1:8787`
- **手机 APK / 局域网设备连接地址**：`http://192.168.x.x:8787`（电脑与手机需同一 WiFi）

> **没有装任何大模型也能直接玩**：未连接模型的角色会自动降级为内置「离线人格」（各有立场与投票逻辑），接入模型后自动切回真模型，游戏绝不卡死。

### 方式 2：Windows EXE 端（双击即玩服务端）
- **获取方式 A（在本机 Windows 一键生成，约 3 分钟）**：
  在任意 Windows 10/11 电脑安装 Python 3.10+（安装时勾选 `Add to PATH`），把项目文件夹拷过去，双击：
  ```
  packaging/build_windows_exe.bat
  ```
  完成后在 `dist/Rulebook.exe` 得到**单文件 EXE**（CI 发布包内命名为 `诡夜守则.exe`），拷到任何没有 Python 的 Windows 电脑都能双击运行（会自动打开浏览器，并打印手机 APK 用的局域网地址）。
- **获取方式 B（云端自动构建，无需本机装任何环境）**：
  把整个项目上传到 GitHub 仓库 → 打开仓库 **Actions** → 选择 **「构建 EXE 与 APK 客户端」** → 点 **Run workflow**。几分钟后在运行结果的 **Artifacts** 下载 `Rulebook-Windows-EXE`（解压即 `诡夜守则.exe`（Release 中压缩包名为 `Rulebook-Windows.zip`，APK 为 `Rulebook-Android.apk`））；如果推送到 `main` 分支，还会自动发布 **Release** 提供 zip 下载。

> 当前沙箱是 Linux（且为无 GPU 环境），Windows PE 格式的 `.exe` 必须在 Windows 或 Windows CI 下编译；本项目已用同一份 `rulebook.spec` 在 Linux 完成二进制打包与独立运行验收。

---

## 三、安卓 APK 端（借鉴 PocketPal 双模式：手机本机离线 + 连接电脑）

本项目参考了 [PocketPal AI](https://github.com/yzfly/pocketpal-ai-zh) 的端侧思路，APK 不只是电脑网页的远程壳，而是支持**把 GGUF 模型直接装进手机本地运行**：

| 模式 | 模型在哪里跑 | 是否需要电脑/网络 | 适用场景 |
|---|---|---|---|
| **① 手机本机离线模式（PocketPal 模式）** | **手机 CPU 上的 llama.cpp 原生引擎** | 不需要电脑；模型下载完可完全断网玩 | 躺床上、通勤随时玩，数据不出手机 |
| **② 连接电脑服务端模式** | 电脑上的 Ollama / llama.cpp / 任意本地模型 | 需要电脑开机、同一 WiFi | 追求更强的 3B/7B/14B 大模型演技 |

### 手机本机离线模式怎么工作（架构）
- APK 内通过 **Chaquopy** 在后台启动内置 Python 游戏服务端（`app/android_server.py`，仅用标准库，复用 PC 版同一套 `Game` 引擎与网页前端），WebView 加载 `http://127.0.0.1:18787`。
- 模型推理由原生 JNI 桥（`android/app/src/main/cpp/llama_bridge.cpp`，基于 llama.cpp `b4659` 源码用 NDK 交叉编译）执行。
- **LRU 内存保护 + `/proc/meminfo` 可用内存预检**：运行内存 <7.2GB 的设备最多同时驻留 1 个模型，≥7.2GB 最多驻留 2 个，超出的自动卸载最久未用模型；加载前检查 `MemAvailable` 与磁盘剩余空间，内存不足时先卸载其它模型，仍不足则明确报错并由离线人格兜底，绝不把进程拖崩。
- **模型下载（借鉴 PocketPal HF 镜像集成）**：进入「手机本机离线玩」后，点右上角「本地模型部署 / 状态」→「一键部署·省内存双模型」即会自动从 HF 镜像（失败自动切官方源、支持断点续传与多线路重试）下载 **Qwen2.5 0.5B（约0.4GB）+ 1.5B（约1.1GB）** 两个 GGUF 到手机私有目录，并把不同角色交错绑定到这两个本机模型上，模型面板会实时显示推理速度（tok/s）。
- 手机本机模式启动即可离线游玩（未下载模型前自动使用内置离线人格），下完模型后所有角色切换为手机真模型。

### 编译好的安装包
- 交付文件 `Rulebook-Android-APK.apk`（固定自签名证书 `rulebook.keystore`，**同名版本可直接覆盖安装**；若从 v1.2 等随机 debug 签名旧包升级，需先卸载旧版——注意卸载会清除私有目录内已下载的 GGUF 模型，建议卸载前记录配置或重装后重新一键下载）。
- 自行重新构建：`bash scripts/build_android.sh`（需 JDK17+、Android SDK/NDK 26.3、CMake 3.22，并将 `llama.cpp` b4659 源码放在 `android/third_party/llama.cpp`），或直接用 GitHub Actions 自动出包。

### 连接电脑模式怎么玩
1. 电脑上运行 `Rulebook.exe`（或 `python run_dev.py`），Windows 防火墙弹窗勾选「专用网络」允许。
2. 手机与电脑同一 WiFi，打开 APK 选择「连接电脑游玩」，填电脑局域网地址（如 `http://192.168.1.8:8787`）。
3. 游戏内按手机**返回键**可随时退回模式/地址选择页（本机离线进度保留在后台）。

---

## 四、把不同 AI 模型本地部署进项目（电脑端）

仓库已包含一个**已编译并签名好的 APK**（纯 Java 原生 WebView 客户端壳，无任何第三方库依赖，体积小、权限只需联网）：
- 源码工程位置：`android/`
- 编译好的安装包：交付根目录 `Rulebook-Android.apk`（源码包内 `prebuilt/Rulebook-Android.apk` 也有一份）
- 自行重新构建：`bash scripts/build_android.sh`（需 JDK17+、Android SDK），或用上面 GitHub Actions 自动出包。

### APK 怎么玩？（手机当客户端，电脑跑模型——最合理的架构）
大模型吃显存和算力，**手机 APK 本身不负责跑大模型**，而是连接电脑上运行的游戏/模型服务端：

1. 电脑上运行 `Rulebook.exe`（或 `python run_dev.py`）。Windows 首次启动若弹出防火墙提示，**请勾选「专用网络」允许访问**。
2. 手机安装 `Rulebook-Android.apk`（如提示"未知来源应用"，允许本次安装即可；该包为 Debug 测试签名，适合直接测试，正式发布可在 `android/app/build.gradle` 配自己的 release 签名）。
3. 手机与电脑连接**同一个 WiFi**，打开 APK，在输入框填入电脑启动窗口打印的地址（例如 `http://192.168.1.8:8787`）→ 点「进入怪谈」。
4. 游戏内操作与电脑网页完全一致（已适配手机竖屏三栏折叠布局）。按手机**返回键**可随时退回修改服务器地址。

---

## 四、把不同 AI 模型本地部署进项目

### 默认角色-模型分配（可在网页「本地模型部署 / 状态」面板里任意改）

| 角色 | 定位 | 默认 Ollama 模型 | 说明 |
|---|---|---|---|
| 主持人·旁白 | 夜间冷峻播报、审判总结 | `qwen2.5:3b` | 文笔与总结能力较好 |
| 林晚·急诊护士 | 幸存者 1 | `qwen2.5:1.5b` | 小巧敏捷，中文好 |
| 陈默·程序员 | 幸存者 2 | `llama3.2:3b` | Meta 小模型，逻辑推演 |
| 老周·保安 | 幸存者 3 | `gemma2:2b` | Google 小模型，语气粗粝 |
| 苏叶·研究生 | 幸存者 4 | `deepseek-r1:1.5b` | 蒸馏推理模型（引擎已自动剥离 `<think>` 思考标签，只展示最终发言） |
| 阿凯·骑手 | 幸存者 5 | `qwen2.5:3b` | 情绪活跃 |

### 两种本地模型后端（都内置一键部署按钮）

**方案 A：Ollama（推荐，最适合多模型）**
1. 安装 Ollama：https://ollama.com/download
2. 可以直接在游戏网页右上角「本地模型部署」里点 **一键部署·省内存双模型**（只拉 `qwen2.5:3b` 和 `qwen2.5:1.5b` 两个模型，由多个角色交叉扮演），或者点 **部署·全部 5 个模型**。
   也可以用命令行脚本：`bash scripts/pull_models_ollama.sh`（Windows 双击 `scripts/pull_models_ollama.bat`）。
3. 多模型并发建议（Windows 在系统环境变量设置后重启 Ollama）：
   - `OLLAMA_NUM_PARALLEL=2`（每个模型同时处理 2 路请求，减少排队）
   - `OLLAMA_MAX_LOADED_MODELS=2`（内存 16GB 以内建议保持 2；内存 32GB+ 可设为 4~5 实现 5 个模型同时常驻内存）
   - 程序默认自动清理 `<think>` 标签、超时（默认 60s）自动降级离线人格兜底。

**方案 B：llama.cpp 内置引擎（无需安装 Ollama）**
- 在游戏「本地模型部署」面板点 **内置引擎·快速双模型**（或命令行参考 `app/models/manager.py`）：
  程序会自动从 GitHub 拉取对应平台的 `llama.cpp` `llama-server` 二进制，从 HuggingFace（默认优先国内镜像 `hf-mirror.com`，失败回退官方源）下载 GGUF 量化模型到 `user_data/runtime/gguf/`，并为**每个不同 GGUF 启动独立的 `llama-server` 本地进程与端口**（11501、11502……），角色槽位自动改写为 `provider=llamacpp` 指向各自端口。
- 如果有 N 卡并安装了 CUDA 版 llama.cpp，可在 `app/models_config.json` 的 `llamacpp.gpu_layers` 设置 `99` 启用 GPU 卸载。
- 该接口同样兼容 **LM Studio / vLLM / 任意 OpenAI 兼容本地服务**：把槽位 `provider` 改成 `openai` 或 `llamacpp`，填 `base_url`（如 `http://127.0.0.1:1234/v1`）和模型名即可。

### 硬件配置参考
| 你的电脑配置 | 建议模式 | 体验 |
|---|---|---|
| 8GB 内存 / 无独显 | Ollama 省内存双模型（1.5B + 3B Q4），或纯离线人格 | CPU 可跑，每次发言约 3~15 秒 |
| 16GB 内存 / 4~8GB 显存 | 3~4 个模型，设 `OLLAMA_MAX_LOADED_MODELS=2~3` | 流畅 |
| 32GB 内存 / 12GB+ 显存 | 全部 5 个不同模型同驻 | 真·全角色异构模型辩论 |

---

## 五、目录结构

```
rulebook/
├── run_dev.py                     # 本地一键启动（0.0.0.0:8787，打印局域网地址）
├── requirements.txt
├── rulebook.spec                  # PyInstaller 单文件打包配置（已实测通过）
├── packaging/
│   ├── launcher.py                # EXE 入口：启动服务 + 自动开浏览器 + 显示局域网地址
│   └── build_windows_exe.bat      # Windows 一键构建 Rulebook.exe
├── android/                       # 原生 Java WebView APK 工程（零第三方依赖）
├── app/
│   ├── main.py                    # FastAPI：游戏 REST API + 模型管理 API + 静态托管
│   ├── models_config.json         # 6 个模型槽位默认配置与省内存预设
│   ├── engine/
│   │   ├── game.py                # 核心状态机（探索→夜间行动→讨论→投票→多结局）
│   │   ├── rules.py               # 用户规则解析、语义标签、真假污染、事件抉择结算
│   │   └── scenarios.py           # 4 个内置场景（规则/房间/道具/氛围文本）
│   ├── ai/
│   │   ├── provider.py            # 统一模型层：Ollama / OpenAI兼容 / llama.cpp / Mock
│   │   ├── director.py            # 多模型并行调度、投票 JSON 解析、超时降级兜底
│   │   ├── prompts.py             # 各角色人格提示词 + 异常误导策略提示词
│   │   └── mock_brain.py          # 离线人格大脑（保证无模型时玩法完整可玩）
│   ├── models/manager.py          # Ollama 拉取 / llama.cpp 二进制与 GGUF 下载及多进程管理
│   └── static/                    # 规则怪谈暗黑风网页前端（原生 HTML/CSS/JS，零构建）
├── scripts/                       # Ollama 拉模型脚本、Android 构建脚本
├── tests/smoke_test.py            # 全流程冒烟测试（自定义规则注入 + 多夜结局 + 降级兜底）
├── prebuilt/                      # 预编译产物（APK / Linux 可执行文件）
└── .github/workflows/build-clients.yml  # 云端一键自动构建 Windows EXE + Android APK 并发布
```

## 六、运行测试
```bash
python tests/smoke_test.py
```


---

## 七、v1.2 新增：借鉴 PocketPal 原版与 MobiInfer 的端侧深度优化

在参考 [a-ghorbani/pocketpal-ai](https://github.com/a-ghorbani/pocketpal-ai)（10.7k★ 原版）与 [IPADS-SAI/Mobiinfer-Android](https://github.com/IPADS-SAI/Mobiinfer-Android)（上海交大 IPADS 实验室端侧推理引擎）后，v1.2 加入了以下能力：

### 1. KV 前缀缓存复用（手机本地推理提速核心）
- 原版桥接每轮都 `llama_kv_cache_clear` 清空 KV，导致每句话都要从头重算几百 token 的提示词。
- 现在 C++ JNI 桥自动保留提示词 KV，只淘汰并计算**分歧后缀**，生成完后清理回答 token、保留提示词缓存。
- 模型面板实时显示精确指标：`解码 X tok/s · 前缀命中 N/M tok（预填仅 T ms）`。

### 2. 一键接入 MobiInfer / PocketPal 的本机 API（让游戏吃到 Hexagon NPU 加速）
- MobiInfer 与 PocketPal 原版都内置了 **OpenAI 兼容本地 API**（默认地址均为 `http://127.0.0.1:8080/v1`）。
- 我们的 APK 通过内置 Python（httpx / urllib，**不携带浏览器 Origin 头**）直连 `127.0.0.1`，不受 PocketPal 网页跨域 `web_apps_off` 或 CORS 限制。
- **用法**：
  1. 在安卓手机上安装 MobiInfer（骁龙 8 Elite 等旗舰机可用 Hexagon NPU 跑 Qwen3 4B 甚至 35B-A3B MoE）或 PocketPal 官方包。
  2. 在它们的 App 里**加载模型**，并开启**本地 API 服务**（MobiInfer 默认端口 8080，PocketPal 也在 8080）。若 PocketPal 设了 API Key 请记下；另外若长期挂着玩建议关闭 PocketPal 的 Auto Offload/Load 防止自动卸载。
  3. 回到《诡夜守则》→「手机本机离线玩」→ 右上角「本地模型部署」→ 在「方案 C」点 **「连接并接管全部角色」**。
  4. 游戏会自动调用 `/v1/models` 获取模型 ID，并把全部 6 个角色槽位切到该引擎。
- 游戏请求会自动携带 `chat_template_kwargs: {"enable_thinking": false}` 关闭思考链（若引擎不支持返回 400 会自动去掉该字段重试），避免模型把 max_tokens 全耗在 `<think>` 里导致空回复。
- **源码级适配细节（v1.3）**：多角色并发请求在客户端串行排队并自动对 `503 server_busy` / `429` 退避重试（因 PocketPal 原版 `LocalApiServerStore` 限制最多 2 个在途请求，超出直接返回 503 不排队）；探测请求携带 API Key；自动识别 PocketPal `/v1/models` 返回空列表（未加载模型或触发 Auto Offload）并给出中文指引；只填 `IP:端口` 也能自动补全 `/v1`。
- 电脑浏览器也可以把地址填成手机局域网 IP（如 `http://192.168.1.20:8080/v1`，需在 MobiInfer/PocketPal 里开启允许局域网访问），让电脑游戏借用手机的 NPU。

### 3. ModelScope 国内高速下载源 + 安卓内存压力自动卸载
- 手机 GGUF 下载源顺序升级为：**ModelScope 魔搭（优先）→ hf-mirror → HuggingFace**，解决镜像偶发 429 和下载慢问题。
- 重写 `MainActivity.onTrimMemory`：当 Android 系统报告内存吃紧（`TRIM_MEMORY_RUNNING_LOW`）时，在后台线程自动卸载驻留模型，避免游戏因 OOM 被系统强杀（借鉴 MobiInfer 弹性专家缓存与 PocketPal Auto Offload 思路）。

### 4. 夜间广播与角色语音朗读（安卓系统离线 TTS）
- 手机模式下顶部新增 **「语音朗读：关 / 开」** 按钮。开启后，夜间广播播报和幸存者新发言会通过安卓系统自带 TTS 用中文朗读出来（音调略压低营造怪谈氛围），零额外模型下载、离线可用。回到电脑版网页不会显示此按钮。


---

## 八、v1.3 关键修复与使用须知

1. **手机本地引擎崩溃修复**：旧版 Java 用 `osEnv.put(key, val)` 传环境变量，但 Chaquopy `PyObject.put(String, Object)` 源码实际是 Python `setattr()`（只给对象挂属性，不会写入 `os.environ`），导致引擎回退到硬编码 `/tmp/models`（Android 无此可写目录）报 `PermissionError: [Errno 13]`。现已改为 `os.get("environ").asMap().put(...)` 写入真实环境变量，并同时通过 `start_server(...)` 显式参数传递应用私有目录路径双保险。
2. **专属图标与干净字体**：桌面图标与名称已改为「诡夜守则」；应用内打包了 2.13MB 开源 `Noto Sans SC`（OFL 协议）子集字体，界面与原生弹窗均使用该字体，不再受手机系统「拼音注音字体」主题影响，按钮英文也不再被强制全大写。
3. **内置引擎 C++ 升级**：使用 GGUF 自带 Jinja 聊天模板（失败回退 ChatML）、上下文超长时保留 system 规则头与最新对话尾部（旧版从头截断会把规则删掉）、随机种子每次随机并加 `repeat_penalty`（避免台词复读）、Q8_0 KV 缓存 + Flash Attention（不支持时自动回退 F16）、512 token 分块预填与 90 秒超时取消保护。
4. **PocketPal 原版注意**：阅读其源码确认，原版开启「本地 API 服务」需要 Plus 付费解锁（`isPlusUnlocked()`），免费用户建议直接使用《诡夜守则》内置 llama.cpp 引擎或开源的 MobiInfer。
