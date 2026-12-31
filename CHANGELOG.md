# 更新日志

本文件记录工程的可验证变更。仓库历史 Release（39 个 `v1.3.0-*` 构建包）属于早期 Chaquopy/WebView 架构遗留，与当前 Kotlin + Compose 原生 APK 不是同一套实现，故从这里重新开始记录。

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号以 `android/app/build.gradle.kts` 的 `versionName` 为准（当前 `2.0.0-native` / `versionCode 5`）。

---

## [未发布]

以下为相对 `main@5850113` 的本地修复集，尚未合入远端仓库。应用方式见 `CONTRIBUTING.md`。

### 修复

**玩法正确性**
- 投票候选编号改从过滤后的候选列表生成，与解析索引对齐（此前模型投「3. 老周」会被算成苏叶）。
- 局清理改按创建序（dict 插入序），不再把随机 seed 当年龄：2000 次模拟中「最新局被误删」概率从 25.1% 降为 0。
- 自定义规则清洗后为空时回退场景模板，并给夜间异常袭击的 `rng.choice` 加空集防护，消除 `replace` 模式喂 `["a","b"]` 的 500 崩溃链。
- `_context()` 透传 `seed`，离线人格发言/投票恢复跨局差异。
- 安卓 `collectAiVotes` 改为 `coroutineScope + async/awaitAll` 真并行，并接回 `GameEngine` 中原本悬空的入口。

**原生层稳定性**
- 消除 JNI use-after-free：`onTrimMemory` 先 `nativeCancel`，再把 free 投递到推理线程队列末尾与 `nativeGenerate` 串行。
- `future.get(100s)` 超时取消 + C++ prefill 90 秒 deadline（取消/超时整条放弃并清 KV）；`nativeCancel` 从"声明但无调用"变为真实生效。

**玩法平衡**
- `leave` 的 `hint_true` 从「等于规则真伪」改为约 72% 准确的带噪声软线索，文案与前端标签同步改为「只是预感，未必靠谱」。
- 玩家被放逐补 `>=2 票` 门槛，与两端注释一致。

**双端一致性**
- 假规则从纯随机索引改为语义感知的加权无放回抽样（诱导性措辞权重更高），让「它」的篡改行为有规律可推理。
- 补 `door` 事件模板，13 个语义标签全部有对应模板；改为遍历 tags 取首个可匹配模板，无匹配时用中性过渡，消除事件描述与规则原文错配。
- 模型投票候选不再含玩家 `me`，PC 与 Kotlin 口径一致。

**「连接电脑游玩」**
- PC 端补 `/v1/models` 与 `/v1/chat/completions` OpenAI 兼容代理，复用 `chat_once`；含自引用递归防护与采样参数隔离。
- 安卓侧解析 `?token=` 转 `apiKey`（Bearer），`baseUrl` 去查询串，`model` 用槽位名精确映射电脑端 6 个模型槽位。
- 代理端点纳入令牌守卫。

### 安全

- 服务端默认只监听 `127.0.0.1`；`--lan` / `RULEBOOK_HOST=0.0.0.0` 才开局域网，且**强制启用访问令牌**（`RULEBOOK_TOKEN` 可固定），所有 `/api/` 与 `/v1/` 校验 `X-Rulebook-Token` 或 `Authorization: Bearer`（`compare_digest` 防时序侧信道）。
- CORS 从 `allow_origins=["*"]` 收敛为默认空白名单，可用 `RULEBOOK_CORS_ORIGINS` 指定。
- 删除入库的 `android/rulebook.keystore` 与 `build.gradle.kts` 中的明文密码；签名改由 `android/keystore.properties` 或 4 个 CI Secrets 注入，未配置时回退 AGP 默认 debug 签名。
- 前端从 `?token=` 读取令牌写入 localStorage 并自动携带请求头，401 给中文可操作提示。

### 工程

- `CONFIG` 加 `RLock` 覆盖 5 个写端点；`/api/models/setup` 保存 task 强引用并按 `provider:mode` 去重。
- `AppConfig.slots` 改 `Collections.synchronizedMap(LinkedHashMap)`，新增 `withSlots` / `snapshot`，8 处跨线程遍历收敛。
- 解压 llama.cpp 发布包前加 `_safe_extract()`：拒绝绝对路径、Windows 盘符、`..` 逃逸与符号链接条目（Zip Slip）。
- 新增 `assert_gguf()` 魔数校验，接在下载后、缓存命中、进程启动前三处；失败删坏文件换源重试。
- `stop_all_servers()` 注册 `atexit`，退出时 `terminate → wait(3s) → kill` 回收 llama-server 子进程。
- 清理死代码：`MockBrain.kt` 抛异常的重载、`manager.py` 空循环、`provider.py` 无用 cache、`MainActivity` 未使用变量、`Director.reflect` 恒 null 表达式等。

### 能力补齐（原生 APK）

- `/proc/meminfo` 的 `MemTotal` 决定同驻上限（<7.2GB → 1，否则 2）；`MemAvailable` 预检不足时先卸载其它会话，仍不足则放弃加载由离线人格兜底。
- `MainActivity` 覆写系统 `onTrimMemory`，`TRIM_MEMORY_RUNNING_LOW` 起主动卸载。
- `Providers.chatOpenAi` 拆出 `doOpenAiRequest`：最多 5 次重试，503 `server_busy` / 429 线性退避，400 去掉 `chat_template_kwargs` 再试；请求带 `enable_thinking: false`。

### CI / 文档

- 新增 `run-tests` 统一回归门禁 job（compileall、workflow YAML 校验、6 个回归脚本），三个构建/发包 job 全部 `needs: [run-tests]`；补 `pull_request` 触发让门禁真正在 PR 上生效。
- `build-android-apk` 失败时把 gradle 关键错误行转成 check-run annotation（构建日志重定向到 Azure blob 后部分网络环境读不到），方便直接在 PR 上看失败原因。
- **修复 CI 实机编译发现的错误**：`android/app/build.gradle.kts` 里 `java.util.Properties()` 在 Gradle Kotlin DSL 脚本中报 `Unresolved reference: util` / `load`（脚本不会自动导入 `java.util.*`）。改为标准库手写 `key=value` 解析，不依赖任何 import。
- Release 命名从 `v1.3.0-<run_number>` 改为中性 `build-<run_number>`，不再虚标旧架构版本号。
- README 按代码现状重写：删掉 Chaquopy/WebView 架构描述与重复章节，补「历史版本能力与当前状态」对照表、安全须知、真实目录结构与 6 个测试脚本。
- 新增 `CHANGELOG.md`、`CONTRIBUTING.md`。
- 新增 5 个回归测试脚本（`bugfix` / `security` / `pc_bridge` / `gameplay_eng` 及原有 `audit`），共 36 项断言。

---

## [2.0.0-native] - 2026-12-26

- 重构为 Kotlin + Jetpack Compose 原生 APK，JNI 桥接 llama.cpp b4659 实现手机本机离线 GGUF 推理。
- 保留 KV 前缀缓存、系统离线 TTS、Noto Sans SC 字体、GGUF 导入与观战模式。

## [1.3.0 及更早] - 2026-12-26 以前

- Chaquopy / WebView 架构的 APK、Python/FastAPI 电脑端与网页前端、Ollama 与 llama.cpp 多模型部署。
- 历史细节见仓库早期 README 与 Release 记录；**其中关于 APK 架构与端侧能力的描述不适用于当前原生版**。
