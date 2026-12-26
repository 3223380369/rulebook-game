package com.rulebook.game;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.content.ComponentCallbacks2;
import android.speech.tts.TextToSpeech;
import java.util.Locale;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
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

/**
 * 《守则》Android 客户端（PocketPal 式双模式）：
 * 1) 手机本机离线模式：内置 Python 游戏服务端 + 原生 llama.cpp 在手机上本地跑 GGUF 模型，无需电脑、可完全离线。
 * 2) 连接电脑模式：连接 PC 上运行的 EXE / Python 服务端，用手机操控电脑上的更强本地模型。
 */
public class MainActivity extends Activity {
    private static final int LOCAL_PORT = 18787;
    private WebView webView;
    private LinearLayout configPanel;
    private EditText urlInput;
    private TextView statusText;
    private SharedPreferences prefs;
    private volatile boolean localServerReady = false;
    private long lastBack = 0;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("rulebook", MODE_PRIVATE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0d0b0e"));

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
        root.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // ---------- 启动选择面板 ----------
        configPanel = new LinearLayout(this);
        configPanel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(22);
        configPanel.setPadding(pad, dp(36), pad, pad);
        configPanel.setBackgroundColor(Color.parseColor("#111014"));
        ScrollView sv = new ScrollView(this);
        sv.addView(configPanel);

        TextView title = new TextView(this);
        title.setText("守  则");
        title.setTextColor(Color.parseColor("#c93b3b"));
        title.setTextSize(34);
        title.setGravity(Gravity.CENTER);
        configPanel.addView(title);

        TextView sub = new TextView(this);
        sub.setText("规则怪谈 · 多本地模型驱动\n借鉴 PocketPal 架构：模型可直接装进手机离线运行");
        sub.setTextColor(Color.parseColor("#b9b3bd"));
        sub.setTextSize(13);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, dp(12), 0, dp(20));
        configPanel.addView(sub);

        Button btnLocal = new Button(this);
        btnLocal.setText("手机本机离线玩（内置 llama.cpp 模型引擎）");
        btnLocal.setTextColor(Color.WHITE);
        btnLocal.setTextSize(14);
        btnLocal.setBackgroundColor(Color.parseColor("#8f2424"));
        configPanel.addView(btnLocal, fullLp());

        TextView hintLocal = new TextView(this);
        hintLocal.setText("无需电脑、无需联网也能玩（首次离线人格开局；进入游戏后点右上角「本地模型部署」可一键下载 Qwen 小模型装进手机本地推理）。");
        hintLocal.setTextColor(Color.parseColor("#8f8494"));
        hintLocal.setTextSize(12);
        hintLocal.setPadding(0, dp(6), 0, dp(18));
        configPanel.addView(hintLocal);

        TextView sep = new TextView(this);
        sep.setText("—— 或者连接电脑上的模型服务端 ——");
        sep.setTextColor(Color.parseColor("#c5ab77"));
        sep.setTextSize(13);
        sep.setGravity(Gravity.CENTER);
        sep.setPadding(0, dp(10), 0, dp(10));
        configPanel.addView(sep);

        urlInput = new EditText(this);
        urlInput.setHint("http://192.168.1.100:8787");
        urlInput.setTextColor(Color.WHITE);
        urlInput.setHintTextColor(Color.GRAY);
        urlInput.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlInput.setText(prefs.getString("server_url", "http://"));
        configPanel.addView(urlInput);

        Button btnPc = new Button(this);
        btnPc.setText("连接电脑游玩（手机控制电脑的大模型）");
        btnPc.setTextColor(Color.WHITE);
        btnPc.setBackgroundColor(Color.parseColor("#352d42"));
        configPanel.addView(btnPc, fullLp());

        statusText = new TextView(this);
        statusText.setTextColor(Color.parseColor("#9ecfa9"));
        statusText.setTextSize(12);
        statusText.setPadding(0, dp(14), 0, 0);
        configPanel.addView(statusText);

        btnLocal.setOnClickListener(v -> startLocalMode());
        btnPc.setOnClickListener(v -> connectPc());
        urlInput.setOnEditorActionListener((tv, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO) { connectPc(); return true; }
            return false;
        });

        root.addView(sv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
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
        copyAsset("models_config.json", new File(filesDir, "default_models_config.json"));

        File modelDir = new File(filesDir, "models");
        if (!modelDir.exists()) modelDir.mkdirs();
        File userCfg = new File(filesDir, "user_models_config.json");

    }

    private void copyAsset(String assetPath, File dest) throws Exception {
        try (InputStream in = getAssets().open(assetPath); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private void startLocalMode() {
        statusText.setText("正在启动手机本机游戏引擎…");
        new Thread(() -> {
            try {
                prepareLocalAssets();
                if (!Python.isStarted()) {
                    Python.start(new AndroidPlatform(getApplicationContext()));
                }
                Python py = Python.getInstance();
                PyObject osEnv = py.getModule("os").get("environ");
                osEnv.put("RULEBOOK_STATIC_DIR", new File(getFilesDir(), "www").getAbsolutePath());
                osEnv.put("RULEBOOK_USER_CFG_JSON", new File(getFilesDir(), "user_models_config.json").getAbsolutePath());
                osEnv.put("RULEBOOK_MODELS_JSON", new File(getFilesDir(), "default_models_config.json").getAbsolutePath());
                osEnv.put("RULEBOOK_MOBILE_MODELS_DIR", new File(getFilesDir(), "models").getAbsolutePath());
                PyObject mod = py.getModule("app.android_server");
                PyObject portObj = mod.callAttr("start_server", LOCAL_PORT);
                int port = portObj.toInt();
                localServerReady = true;
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    configPanel.setVisibility(android.view.View.GONE);
                    webView.loadUrl("http://127.0.0.1:" + port + "/");
                }, 600);
            } catch (Throwable e) {
                new Handler(Looper.getMainLooper()).post(() ->
                        Toast.makeText(this, "本地引擎启动失败：" + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }, "rulebook-bootstrap").start();
    }

    private void connectPc() {
        String u = urlInput.getText().toString().trim();
        if (!u.startsWith("http")) u = "http://" + u;
        if (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        prefs.edit().putString("server_url", u).apply();
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(urlInput.getWindowToken(), 0);
        configPanel.setVisibility(android.view.View.GONE);
        webView.loadUrl(u + "/");
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (configPanel.getVisibility() != android.view.View.VISIBLE) {
                configPanel.setVisibility(android.view.View.VISIBLE);
                return true;
            }
            Toast.makeText(this, "再按一次退出游戏", Toast.LENGTH_SHORT).show();
            if (System.currentTimeMillis() - lastBack < 2000) finish();
            lastBack = System.currentTimeMillis();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    /** 供网页调用的系统离线 TTS 桥（0 额外模型体积，借鉴 PocketPal 语音播报思路） */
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

    /** 借鉴 MobiInfer 弹性缓存与 PocketPal Auto Offload：系统内存吃紧时后台自动卸载驻留 GGUF */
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
