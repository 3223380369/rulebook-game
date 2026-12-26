package com.rulebook.game;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ComponentCallbacks2;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 《诡夜守则》Android 客户端（结合 PocketPal 与 MobiInfer 源码经验的双模式）：
 * 1) 手机本机离线模式：内置 Python 游戏服务端 + 原生 llama.cpp 在手机上本地跑 GGUF 模型，无需电脑。
 * 2) 连接电脑模式：连接 PC 上运行的 EXE / Python 服务端，用手机操控电脑上的更强本地模型。
 */
public class MainActivity extends Activity {
    private static final int LOCAL_PORT = 18787;
    private WebView webView;
    private LinearLayout configPanel;
    private EditText urlInput;
    private TextView statusText;
    private SharedPreferences prefs;
    private Typeface uiTypeface;
    private volatile boolean localServerReady = false;
    private volatile boolean webAvailable = false; // v1.4：WebView 初始化是否成功
    private Button btnLocal; // v1.6：启动期间禁用，防止"连点无响应"误判
    private final AtomicBoolean startingLocal = new AtomicBoolean(false);
    private long lastBack = 0;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashGuard.install(this); // v1.4：全局崩溃日志，闪退后面板可一键查看原因
        prefs = getSharedPreferences("rulebook", MODE_PRIVATE);

        // 预置网页资源到内部存储；v1.4 起界面字体跟随手机系统字体，不再强制使用打包字体
        try {
            prepareLocalAssets();
        } catch (Throwable ignored) {}
        uiTypeface = Typeface.DEFAULT; // 直接使用手机系统字体

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0d0b0e"));

        // v1.4 WebView 防御：少数设备 WebView Provider 缺失/损坏时给出明确提示，避免点开直接闪退
        try {
            webView = new WebView(this);
            WebSettings ws = webView.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setDomStorageEnabled(true);
            ws.setAllowFileAccess(true);
            ws.setLoadWithOverviewMode(true);
            ws.setUseWideViewPort(true);
            ws.setBuiltInZoomControls(false);
            webView.setWebViewClient(new WebViewClient());
            webView.setWebChromeClient(new WebChromeClient());
            ws.setMediaPlaybackRequiresUserGesture(false);
            webAvailable = true;
        } catch (Throwable t) {
            webAvailable = false;
        }
        try {
            tts = new TextToSpeech(getApplicationContext(), status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    int r = tts.setLanguage(Locale.CHINA);
                    ttsReady = (r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED);
                    tts.setPitch(0.88f);
                    tts.setSpeechRate(0.95f);
                }
            });
            webView.addJavascriptInterface(new TtsBridge(), "AndroidTTS");
        } catch (Throwable ignored) {}
        if (webAvailable) {
            root.addView(webView, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        }

        // ---------- 启动选择面板 ----------
        configPanel = new LinearLayout(this);
        configPanel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(22);
        configPanel.setPadding(pad, dp(36), pad, pad);
        configPanel.setBackgroundColor(Color.parseColor("#111014"));
        ScrollView sv = new ScrollView(this);
        // v1.6 修复「两个界面重叠」：ScrollView 满屏不透明背景，杜绝底层 WebView 从面板下方透出
        sv.setBackgroundColor(Color.parseColor("#111014"));
        sv.addView(configPanel);

        TextView title = makeText("诡夜守则", 34, "#c93b3b", Gravity.CENTER);
        title.setLetterSpacing(0.22f);
        title.setPadding(0, dp(12), 0, 0);
        configPanel.addView(title);

        TextView sub = makeText("规则怪谈 · 多本地模型驱动\n手机离线运行 GGUF · 可接 MobiInfer / PocketPal 加速", 13, "#b9b3bd", Gravity.CENTER);
        sub.setPadding(0, dp(12), 0, dp(20));
        configPanel.addView(sub);

        btnLocal = makeButton("手机本机离线玩（内置 llama.cpp 模型引擎）", "#8f2424");
        configPanel.addView(btnLocal, fullLp());

        TextView hintLocal = makeText("无需电脑、无需联网也能玩（默认离线人格开局；进入游戏后点右上角「本地模型部署」可一键下载 Qwen 小模型装进手机本地推理）。", 12, "#8f8494", Gravity.LEFT);
        hintLocal.setPadding(0, dp(6), 0, dp(18));
        configPanel.addView(hintLocal);

        TextView sep = makeText("—— 或者连接电脑上的模型服务端 ——", 13, "#c5ab77", Gravity.CENTER);
        sep.setPadding(0, dp(10), 0, dp(10));
        configPanel.addView(sep);

        urlInput = new EditText(this);
        urlInput.setTypeface(uiTypeface);
        urlInput.setHint("http://192.168.1.100:8787");
        urlInput.setTextColor(Color.WHITE);
        urlInput.setHintTextColor(Color.GRAY);
        urlInput.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlInput.setText(prefs.getString("server_url", ""));
        configPanel.addView(urlInput);

        Button btnPc = makeButton("连接电脑游玩（手机控制电脑的大模型）", "#352d42");
        configPanel.addView(btnPc, fullLp());

        statusText = makeText("", 12, "#9ecfa9", Gravity.LEFT);
        statusText.setTextIsSelectable(true);
        statusText.setPadding(0, dp(14), 0, 0);
        configPanel.addView(statusText);

        // v1.4 新增：从手机存储导入任意 GGUF 模型（下载目录之外的模型也能给角色绑定）
        Button btnImport = makeButton("从手机存储导入 GGUF 模型文件（可选）", "#2c3d54");
        btnImport.setOnClickListener(v -> importGguf());
        configPanel.addView(btnImport, fullLp());

        // v1.4 新增：上次闪退崩溃日志入口（一键复制，方便反馈修复）
        String lastCrash = CrashGuard.last(this);
        if (lastCrash != null) {
            TextView crashInfo = makeText("⚠ 检测到上次运行闪退崩溃，点此复制崩溃日志反馈修复", 12, "#ef9d7d", Gravity.LEFT);
            crashInfo.setPadding(0, dp(10), 0, 0);
            crashInfo.setOnClickListener(v -> {
                try {
                    Object svc = getSystemService(CLIPBOARD_SERVICE);
                    if (svc instanceof android.content.ClipboardManager) {
                        ((android.content.ClipboardManager) svc).setPrimaryClip(
                                android.content.ClipData.newPlainText("rulebook_crash", lastCrash));
                        showToast("崩溃日志已复制，可粘贴发给开发者");
                    }
                } catch (Throwable ignored) {}
            });
            configPanel.addView(crashInfo);
        }

        btnLocal.setOnClickListener(v -> startLocalMode());
        btnPc.setOnClickListener(v -> connectPc());
        urlInput.setOnEditorActionListener((tv, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO) { connectPc(); return true; }
            return false;
        });

        root.addView(sv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);

        // v1.5 沉浸式全屏：内容延伸进状态栏/手势条区域，网页用 CSS env(safe-area-inset-*) 自适应避让
        try {
            android.view.Window w = getWindow();
            android.view.View decor = w.getDecorView();
            decor.setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            w.setStatusBarColor(android.graphics.Color.TRANSPARENT);
            w.setNavigationBarColor(android.graphics.Color.TRANSPARENT);
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                w.getAttributes().layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
        } catch (Throwable ignored) {}
    }

    private TextView makeText(String text, float sp, String colorHex, int gravity) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTypeface(uiTypeface);
        tv.setTextColor(Color.parseColor(colorHex));
        tv.setTextSize(sp);
        tv.setGravity(gravity);
        return tv;
    }

    private Button makeButton(String text, String bgHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTransformationMethod(null);
        b.setTypeface(uiTypeface, Typeface.NORMAL);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setBackgroundColor(Color.parseColor(bgHex));
        return b;
    }

    /** 自定义图标与字体的 Toast，避免默认系统 Toast 出现机器人蓝图图标或系统拼音字体 */
    private void showToast(String msg) {
        try {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.HORIZONTAL);
            box.setGravity(Gravity.CENTER_VERTICAL);
            int p = dp(14);
            box.setPadding(p, p, p, p);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.parseColor("#2b252d"));
            bg.setCornerRadius(dp(22));
            box.setBackground(bg);

            ImageView icon = new ImageView(this);
            if (getApplicationInfo().icon != 0) {
                icon.setImageDrawable(getResources().getDrawable(getApplicationInfo().icon, getTheme()));
            }
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(34), dp(34));
            ip.rightMargin = dp(12);
            box.addView(icon, ip);

            TextView tv = makeText(msg, 14, "#f1eaf1", Gravity.LEFT);
            box.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            Toast t = new Toast(this);
            t.setView(box);
            t.setDuration(msg.length() > 40 ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT);
            t.show();
        } catch (Throwable e) {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        }
    }

    private LinearLayout.LayoutParams fullLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        return lp;
    }

    private void prepareLocalAssets() throws Exception {
        File filesDir = getFilesDir();
        File wwwDir = new File(filesDir, "www");
        if (!wwwDir.exists()) wwwDir.mkdirs();
        copyAsset("web/index.html", new File(wwwDir, "index.html"));
        copyAsset("web/style.css", new File(wwwDir, "style.css"));
        copyAsset("web/game.js", new File(wwwDir, "game.js"));
        copyAsset("web/favicon.png", new File(wwwDir, "favicon.png"));
        copyAsset("web/favicon.ico", new File(wwwDir, "favicon.ico"));
        // v1.4：不再复制打包字体 ui.ttf（界面跟随手机系统字体），并清理旧版残留
        new File(wwwDir, "fonts/ui.ttf").delete();
        copyAsset("models_config.json", new File(filesDir, "default_models_config.json"));

        File modelDir = new File(filesDir, "models");
        if (!modelDir.exists()) modelDir.mkdirs();
        getCacheDir().mkdirs();
    }

    private void copyAsset(String assetPath, File dest) throws Exception {
        dest.getParentFile().mkdirs();
        try (InputStream in = getAssets().open(assetPath); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private void setStatus(final String msg, final String colorHex) {
        new Handler(Looper.getMainLooper()).post(() -> {
            statusText.setText(msg);
            statusText.setTextColor(Color.parseColor(colorHex));
        });
    }

    private boolean isLocalPortAlive() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", LOCAL_PORT), 400);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 用 Chaquopy 官方 asMap().put 写入 Python os.environ（PyObject.put 是 setattr 而非键值赋值！） */
    private static void setPyEnv(PyObject osEnviron, String key, String value) {
        osEnviron.asMap().put(PyObject.fromJava(key), PyObject.fromJava(value));
    }

    private void startLocalMode() {
        if (!webAvailable) {
            showToast("本机缺少可用的 WebView 组件，请到应用商店更新「Android System WebView」后重试");
            return;
        }
        if (localServerReady && isLocalPortAlive()) {
            configPanel.setVisibility(View.GONE);
            if (webAvailable) webView.setVisibility(View.VISIBLE);
            webView.loadUrl("http://127.0.0.1:" + LOCAL_PORT + "/");
            return;
        }
        if (!startingLocal.compareAndSet(false, true)) {
            showToast("本地引擎正在启动中，请稍候…");
            return;
        }
        btnLocal.setEnabled(false); // 启动期间禁用按钮，明确告知而非"点了没反应"
        setStatus("正在启动手机本机游戏引擎…（首次启动约 10~30 秒，请耐心等待）", "#9ecfa9");
        new Thread(() -> {
            try {
                prepareLocalAssets();
                if (!Python.isStarted()) {
                    Python.start(new AndroidPlatform(getApplicationContext()));
                }
                Python py = Python.getInstance();
                PyObject osMod = py.getModule("os");
                PyObject osEnv = osMod.get("environ");

                String filesDir = getFilesDir().getAbsolutePath();
                String staticDir = new File(getFilesDir(), "www").getAbsolutePath();
                String userCfg = new File(getFilesDir(), "user_models_config.json").getAbsolutePath();
                String modelsJson = new File(getFilesDir(), "default_models_config.json").getAbsolutePath();
                String modelsDir = new File(getFilesDir(), "models").getAbsolutePath();

                // 双保险：既通过 asMap() 写入真实 os.environ，又作为参数显式传给 start_server
                setPyEnv(osEnv, "HOME", filesDir);
                setPyEnv(osEnv, "TMPDIR", getCacheDir().getAbsolutePath());
                setPyEnv(osEnv, "RULEBOOK_STATIC_DIR", staticDir);
                setPyEnv(osEnv, "RULEBOOK_USER_CFG_JSON", userCfg);
                setPyEnv(osEnv, "RULEBOOK_MODELS_JSON", modelsJson);
                setPyEnv(osEnv, "RULEBOOK_MOBILE_MODELS_DIR", modelsDir);

                // 若进程内已有服务在跑，不重复 import 失败，直接复用
                PyObject mod = py.getModule("app.android_server");
                int port;
                if (localServerReady && isLocalPortAlive()) {
                    port = LOCAL_PORT;
                } else {
                    port = mod.callAttr("start_server", LOCAL_PORT, staticDir, userCfg, modelsJson, modelsDir).toInt();
                }
                localServerReady = true;
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    startingLocal.set(false);
                    btnLocal.setEnabled(true);
                    configPanel.setVisibility(View.GONE);
                    if (webAvailable) webView.setVisibility(View.VISIBLE);
                    webView.loadUrl("http://127.0.0.1:" + port + "/");
                }, 500);
            } catch (Throwable e) {
                startingLocal.set(false);
                String msg = "本地引擎启动失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                setStatus(msg, "#ef7d7d");
                new Handler(Looper.getMainLooper()).post(() -> {
                    if (btnLocal != null) btnLocal.setEnabled(true);
                    showToast(msg);
                });
            }
        }, "rulebook-bootstrap").start();
    }

    private void connectPc() {
        String u = urlInput.getText().toString().trim();
        if (u.isEmpty() || u.equals("http://") || u.equals("https://")) {
            showToast("请先输入电脑服务端地址，例如 http://192.168.1.100:8787");
            return;
        }
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
        if (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (!webAvailable) {
            showToast("本机缺少可用的 WebView 组件，请到应用商店更新「Android System WebView」后重试");
            return;
        }
        prefs.edit().putString("server_url", u).apply();
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(urlInput.getWindowToken(), 0);
        configPanel.setVisibility(View.GONE);
        if (webAvailable) webView.setVisibility(View.VISIBLE);
        webView.loadUrl(u + "/");
    }

    /** v1.4 新增：通过系统文件选择器（SAF）导入手机存储中的任意 GGUF 到应用模型目录，
     *  导入后即可在「本地模型部署」面板为任意角色绑定该模型（无需下载内置目录里的模型）。 */
    private static final int REQ_IMPORT_GGUF = 4201;

    private void importGguf() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_IMPORT_GGUF);
        } catch (Throwable e) {
            showToast("当前系统不支持文件选择器：" + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_IMPORT_GGUF || resultCode != RESULT_OK
                || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        setStatus("正在导入 GGUF 模型…", "#c5ab77");
        new Thread(() -> {
            try {
                String name = queryFileName(uri);
                if (name == null || name.isEmpty()) {
                    name = "imported_" + System.currentTimeMillis() + ".gguf";
                }
                if (!name.toLowerCase(Locale.US).endsWith(".gguf")) name = name + ".gguf";
                File dest = new File(new File(getFilesDir(), "models"), name);
                long total = 0;
                try (java.io.InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(dest)) {
                    byte[] head = new byte[4];
                    int hn = in.read(head);
                    if (hn < 4 || head[0] != 'G' || head[1] != 'G' || head[2] != 'U' || head[3] != 'F') {
                        throw new IllegalArgumentException("所选文件不是有效的 GGUF 模型文件（缺少 GGUF 文件头）");
                    }
                    out.write(head, 0, hn);
                    total += hn;
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                    }
                }
                if (total < 1024 * 1024) {
                    dest.delete();
                    throw new IllegalArgumentException("文件太小，不像是完整模型，请选择完整的 GGUF 文件");
                }
                String ok = String.format(Locale.US,
                        "已导入模型：%s（%dMB）。到「本地模型部署」面板为角色绑定即可使用",
                        name, total / (1024 * 1024));
                setStatus(ok, "#9ecfa9");
                runOnUiThread(() -> showToast(ok));
            } catch (Throwable e) {
                String msg = "导入失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                setStatus(msg, "#ef7d7d");
                runOnUiThread(() -> showToast(msg));
            }
        }, "rulebook-import").start();
    }

    private String queryFileName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String s = c.getString(idx);
                    if (s != null && !s.trim().isEmpty()) return s.trim();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (configPanel.getVisibility() != View.VISIBLE) {
                // v1.6 修复「返回卡成两个界面重叠 + 无法点击/滑动」：
                // 返回面板时隐藏 WebView（旧逻辑只 stopLoading，网页仍留在原地被透出，
                // 且全屏 ScrollView 拦截所有触摸，导致网页区域点不动、滑不动）
                if (webAvailable) webView.setVisibility(View.GONE);
                configPanel.setVisibility(View.VISIBLE);
                if (btnLocal != null) btnLocal.setEnabled(true);
                lastBack = System.currentTimeMillis();
                showToast("已返回模式选择面板；再按一次退出诡夜守则");
                return true;
            }
            if (System.currentTimeMillis() - lastBack < 2000) {
                finish();
            } else {
                showToast("再按一次退出游戏");
                lastBack = System.currentTimeMillis();
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    /** 供网页调用的系统离线 TTS 桥 */
    public class TtsBridge {
        @JavascriptInterface
        public void speak(final String text) {
            if (text == null) return;
            runOnUiThread(() -> {
                if (tts == null || !ttsReady) return;
                String clean = text.replaceAll("[（(][^）)]{0,40}[）)]", "").replace("\n", "，").trim();
                if (clean.length() > 160) clean = clean.substring(0, 160);
                if (clean.isEmpty()) return;
                try {
                    tts.speak(clean, TextToSpeech.QUEUE_ADD, null, "rb_" + System.currentTimeMillis());
                } catch (Throwable ignored) {}
            });
        }

        @JavascriptInterface
        public void stop() {
            runOnUiThread(() -> {
                try { if (tts != null) tts.stop(); } catch (Throwable ignored) {}
            });
        }
    }

    /** 借鉴 MobiInfer 弹性缓存与 PocketPal Auto Offload：系统内存吃紧时自动卸载驻留 GGUF */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            new Thread(() -> {
                try { LocalModelRuntime.getInstance().unloadAll(); } catch (Throwable ignored) {}
            }).start();
        }
    }

    @Override
    protected void onDestroy() {
        try {
            if (tts != null) { tts.stop(); tts.shutdown(); }
        } catch (Throwable ignored) {}
        new Thread(() -> {
            try { LocalModelRuntime.getInstance().unloadAll(); } catch (Throwable ignored) {}
        }).start();
        super.onDestroy();
    }
}
