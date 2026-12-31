# 贡献指南

## 开发环境

| 端 | 需要 |
|---|---|
| 电脑端 / 测试 | Python 3.10+，`pip install -r requirements.txt pyyaml` |
| Windows EXE | Python 3.10+ + PyInstaller，或直接用 CI |
| 安卓 APK | JDK 17、Android SDK（platform 34 / build-tools 34）、NDK 26.3.11579264、CMake 3.22.1、Gradle 8.7，以及 llama.cpp **b4659** 源码放在 `android/third_party/llama.cpp` |

启动电脑端：

```bash
python run_dev.py          # 默认仅 127.0.0.1:8787
python run_dev.py --lan    # 开局域网，打印带 ?token= 的地址与令牌
```

## 提交前必跑

```bash
python -m compileall -q app packaging tests run_dev.py android/app/src/main/python
for t in smoke_test audit_regression_test bugfix_regression_test \
         security_regression_test pc_bridge_regression_test gameplay_eng_regression_test; do
  python "tests/$t.py" || exit 1
done
```

CI 的 `run-tests` job 跑的是同一组命令，**三个构建/发包 job 都依赖它**，测试挂了不会发包。历史 CI 约 30% 的失败是「缺 import / 编译错误」这类本地可发现的问题，请务必本地跑完再推。

改动 Kotlin/C++ 后还需在 Android 环境验证：

```bash
cd android && gradle :app:assembleDebug --no-daemon
```

CI 的 `build-android-apk` 会自动装 NDK/CMake 并拉取 llama.cpp b4659 源码执行这一步。

## 两条容易踩的规矩

**1. 双份 Python 引擎必须同步**

`app/`（电脑端）与 `android/app/src/main/python/app/`（旧 Python 引擎副本，**当前 APK 不使用，仅为兼容保留**）是逐文件一致的两份代码。改了前者要同步后者：

```bash
python scripts/sync_android.py    # 同步 Python 引擎与前端静态资源
cp app/main.py android/app/src/main/python/app/main.py   # sync 脚本当前未覆盖入口，需手动
```

`tests/gameplay_eng_regression_test.py` 与 `tests/security_regression_test.py` 都断言了双份逐文件一致，CI 会拦住漂移。

**2. 前端静态资源也是双份**

`app/static/` 与 `android/app/src/main/assets/web/`：改 `game.js` / `style.css` / `index.html` 后同样用 `sync_android.py` 同步。`tests/security_regression_test.py` 断言两份 `game.js` 一致。

## 安全与签名

- **不要把密钥、keystore、`keystore.properties`、令牌提交进仓库**（`.gitignore` 已覆盖 `*.keystore` / `*.jks` / `android/keystore.properties`）。
- 本地打正式签名包：复制 `android/keystore.properties.example` 为 `android/keystore.properties` 填入自己的签名；未配置时 debug 构建用 AGP 默认 debug 签名。
- CI 正式签名用 4 个 Secrets：`RELEASE_KEYSTORE_BASE64`、`RELEASE_KEYSTORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD`；未配置不影响构建。
- 局域网游玩只在可信网络开启；令牌在 URL 上会被浏览器历史/日志留存，长期部署建议固定 `RULEBOOK_TOKEN` 并配合 HTTPS 反向代理。

相关环境变量（均在 `app/config.py`）：

| 变量 | 作用 |
|---|---|
| `RULEBOOK_HOST` | 绑定地址，默认 `127.0.0.1`，`0.0.0.0` 开局域网 |
| `RULEBOOK_PORT` | 端口，默认 8787 |
| `RULEBOOK_TOKEN` | 固定访问令牌；不设且开局域网时自动生成并打印 |
| `RULEBOOK_CORS_ORIGINS` | 逗号分隔的 CORS 白名单，默认空 |
| `RULEBOOK_PROVIDER` | 整体覆盖槽位 provider |

## 提交与 PR

- 提交信息用简短中文或 `type: 说明`（如 `fix: 投票编号对齐`、`feat: 补 door 事件模板`）。
- PR 里说明：改了哪一端（PC / 安卓原生 / 双份 Python / 前端）、跑过哪些测试、是否涉及签名或令牌行为变更。
- 涉及玩法数值（污染权重、SAN、票数门槛）的改动，请在 PR 里给出实测数据或理由——这些值有回归测试守着，但不代表体验最优。
- 更新用户可见行为时同步 `README.md` 与 `CHANGELOG.md`；README 第七节的能力对照表必须与代码现状一致，避免再次出现虚标。

## 已知待办

- Kotlin 侧缺单元测试（当前靠 Python 侧回归 + 静态守卫覆盖）。
- llama-server 运行中崩溃不自动重启，仅进程退出时统一回收。
- 下载包目前是 GGUF 魔数 + 大小 + 断点续传校验，尚无 sha256 强校验。
- 历史 39 个 `v1.3.0-*` Release tag 未清理（新构建已改用 `build-<run_number>`）。
