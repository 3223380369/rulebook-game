package com.rulebook.game;

import android.os.Build;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 手机本机模型运行时（结合 PocketPal ModelStore / GenerationLease 与 MobiInfer 内存压力控制源码设计）：
 * - GGUF 直接由内置 llama.cpp 在手机 CPU 上推理，数据完全不出手机；
 * - 所有加载与推理由同一把 synchronized 锁串行化（等价 PocketPal runExclusive / generation lease），杜绝并发释放与显存/内存踩踏；
 * - 动态驻留上限：物理内存 < 7GB 只驻留 1 个模型，>= 7GB 最多 2 个，LRU 淘汰最久未用模型；
 * - 加载前检查 /proc/meminfo MemAvailable（参考 MobiInfer read_proc_mem_available_mb 与 PocketPal memoryEstimator），
 *   内存不足先主动卸载其它模型，仍不足则明确报错交由 Python 离线人格兜底，而不是把整局游戏 OOM 闪退；
 * - 记录最近一次推理 tokens/s 与前缀缓存命中率供游戏面板展示。
 */
public class LocalModelRuntime {
    private static final LocalModelRuntime INSTANCE = new LocalModelRuntime();
    public static LocalModelRuntime getInstance() { return INSTANCE; }

    private static final String TAG = "RulebookRuntime";
    private final Map<String, Long> loaded = new LinkedHashMap<String, Long>(4, 0.75f, true);
    private String lastSpeedText = "";
    private long lastModelBytes = 0;

    static {
        try { LlamaJni.nativeBackendInit(); } catch (Throwable ignored) {}
    }

    public synchronized String getLastSpeedText() {
        return lastSpeedText;
    }

    public synchronized boolean isLoaded(String path) {
        return loaded.containsKey(path);
    }

    private static long readMemInfoKb(String key) {
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/meminfo"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith(key + ":")) {
                    String[] parts = line.trim().split("\\s+");
                    return Long.parseLong(parts[1]);
                }
            }
        } catch (Throwable ignored) {}
        return -1L;
    }

    private int maxLoadedModels() {
        long totalMb = readMemInfoKb("MemTotal") / 1024L;
        // 默认保守按单模型驻留，8GB 以上才允许双模型同时在内存
        return (totalMb >= 7200L) ? 2 : 1;
    }

    private void evictIfNeededBeforeInsert() {
        int cap = maxLoadedModels();
        while (loaded.size() >= cap) {
            String eldestKey = loaded.keySet().iterator().next();
            freeEntry(eldestKey);
            Log.i(TAG, "LRU 自动卸载最久未用模型: " + eldestKey);
        }
    }

    private void freeEntry(String key) {
        Long ptr = loaded.remove(key);
        if (ptr != null) {
            try { LlamaJni.nativeCancel(ptr); } catch (Throwable ignored) {}
            try { LlamaJni.nativeFree(ptr); } catch (Throwable ignored) {}
        }
    }

    public synchronized void unloadAll() {
        for (Long ptr : new ArrayList<>(loaded.values())) {
            try { LlamaJni.nativeCancel(ptr); } catch (Throwable ignored) {}
            try { LlamaJni.nativeFree(ptr); } catch (Throwable ignored) {}
        }
        loaded.clear();
        lastModelBytes = 0;
    }

    private long getSession(String modelPath) {
        Long ptr = loaded.get(modelPath);
        if (ptr != null) return ptr;
        File f = new File(modelPath);
        if (!f.exists() || f.length() < 1024 * 1024) {
            throw new IllegalStateException("模型文件不存在或未下载完整: " + modelPath);
        }
        long sizeMb = f.length() / (1024L * 1024L);
        // 预估加载所需内存：权重 + KV/计算缓冲/重排余量（约 1.18 倍 + 220MB）
        long needMb = (long) (sizeMb * 1.18) + 220L;
        long availMb = readMemInfoKb("MemAvailable") / 1024L;
        if (availMb > 0 && availMb < needMb + 750L) {
            // 先卸载其它驻留模型释放内存
            for (String k : new ArrayList<>(loaded.keySet())) {
                if (!k.equals(modelPath)) freeEntry(k);
            }
            System.gc();
            availMb = readMemInfoKb("MemAvailable") / 1024L;
            if (availMb > 0 && availMb < needMb + 600L) {
                throw new IllegalStateException(String.format(Locale.US,
                    "手机可用内存偏紧（当前可用 %dMB，模型约需 %dMB 并需为系统预留 600MB），已安全降级离线人格以防闪退；建议改用 0.5B 小模型或连接 MobiInfer 引擎",
                    availMb, needMb));
            }
        }
        evictIfNeededBeforeInsert();

        int cores = Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors() - 1));
        if (Build.VERSION.SDK_INT >= 0) {
            // 大核多的现代手机可用到 6~7 线程，但留 1~2 核给 UI/WebView 防卡顿
            int cpu = Runtime.getRuntime().availableProcessors();
            cores = Math.max(2, Math.min(cpu >= 8 ? 6 : 4, cpu - 1));
        }
        long handle = LlamaJni.nativeLoad(modelPath, 2048, cores);
        if (handle == 0L) throw new IllegalStateException("llama.cpp 加载模型失败: " + f.getName());
        loaded.put(modelPath, handle);
        lastModelBytes = f.length();
        return handle;
    }

    public synchronized String chat(String modelPath, String systemPrompt, String userPrompt, int maxTokens, double temperature) {
        long session = getSession(modelPath);
        String sys = (systemPrompt == null || systemPrompt.isEmpty())
                ? "你是中文规则怪谈角色扮演助手，直接输出口语台词，不要加名字前缀。" : systemPrompt;
        String out = LlamaJni.nativeGenerate(session, sys, userPrompt == null ? "" : userPrompt, maxTokens, (float) temperature);
        try {
            long[] st = LlamaJni.nativeLastStats(session);
            if (st != null && st.length >= 5 && st[2] > 0 && st[4] > 0) {
                double tps = st[2] / (st[4] / 1000.0);
                lastSpeedText = String.format(Locale.US,
                    "解码 %.1f tok/s · KV前缀命中 %d/%d tok（预填 %d ms）", tps, st[0], st[1], st[3]);
            }
        } catch (Throwable ignored) {}
        return out == null ? "" : out.trim();
    }
}
