package com.rulebook.game;

import android.util.Log;
import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 手机本机模型运行时（借鉴 PocketPal 的设计）：
 * - 模型 GGUF 直接由 llama.cpp 在手机 CPU 上推理，数据完全不出手机；
 * - LRU 缓存最多同时驻留 2 个不同模型（超过自动卸载最久未用的模型，防止手机内存溢出）；
 * - 记录最近一次推理的 tokens/s 速度供游戏内模型面板展示。
 */
public class LocalModelRuntime {
    private static final LocalModelRuntime INSTANCE = new LocalModelRuntime();
    public static LocalModelRuntime getInstance() { return INSTANCE; }

    private static final int MAX_LOADED = 2;
    private final Map<String, Long> loaded = new LinkedHashMap<String, Long>(4, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            if (size() > MAX_LOADED) {
                try { LlamaJni.nativeFree(eldest.getValue()); } catch (Throwable ignored) {}
                Log.i("Rulebook", "LRU 自动卸载模型: " + eldest.getKey());
                return true;
            }
            return false;
        }
    };
    private String lastSpeedText = "";

    static {
        try { LlamaJni.nativeBackendInit(); } catch (Throwable ignored) {}
    }

    public String getLastSpeedText() {
        return lastSpeedText;
    }

    public boolean isLoaded(String path) {
        return loaded.containsKey(path);
    }

    public synchronized void unloadAll() {
        for (Long ptr : loaded.values()) {
            try { LlamaJni.nativeFree(ptr); } catch (Throwable ignored) {}
        }
        loaded.clear();
    }

    private long getSession(String modelPath) {
        Long ptr = loaded.get(modelPath);
        if (ptr != null) return ptr;
        File f = new File(modelPath);
        if (!f.exists()) throw new IllegalStateException("模型文件不存在: " + modelPath);
        int cores = Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors() - 1));
        long handle = LlamaJni.nativeLoad(modelPath, 2048, cores);
        if (handle == 0L) throw new IllegalStateException("llama.cpp 加载模型失败: " + modelPath);
        loaded.put(modelPath, handle);
        return handle;
    }

    public synchronized String chat(String modelPath, String systemPrompt, String userPrompt, int maxTokens, double temperature) {
        long session = getSession(modelPath);
        String sys = (systemPrompt == null || systemPrompt.isEmpty())
                ? "你是中文角色扮演助手，直接说台词，不要加名字前缀。" : systemPrompt;
        String prompt = "<|im_start|>system\n" + sys + "<|im_end|>\n"
                + "<|im_start|>user\n" + (userPrompt == null ? "" : userPrompt) + "<|im_end|>\n"
                + "<|im_start|>assistant\n";
        String out = LlamaJni.nativeGenerate(session, prompt, maxTokens, (float) temperature);
        try {
            long[] st = LlamaJni.nativeLastStats(session);
            if (st != null && st.length >= 5 && st[2] > 0 && st[4] > 0) {
                double tps = st[2] / (st[4] / 1000.0);
                lastSpeedText = String.format(java.util.Locale.US,
                    "解码 %.1f tok/s · 前缀命中 %d/%d tok（预填仅 %d ms）", tps, st[0], st[1], st[3]);
            }
        } catch (Throwable ignored) {}
        return out == null ? "" : out.trim();
    }
}
