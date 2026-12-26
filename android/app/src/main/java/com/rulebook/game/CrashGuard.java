package com.rulebook.game;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 崩溃日志记录器（v1.4 新增工具）：
 * - 全局捕获未处理异常，写入应用私有目录 files/crash.log；
 * - 用户点开闪退后再次进入，主面板会出现「上次崩溃日志」入口，可一键查看并复制，
 *   彻底解决"点开闪退但拿不到原因、无法反馈给开发者"的黑盒问题。
 */
public final class CrashGuard {
    private static final String TAG = "RulebookCrash";
    private static final String FILE_NAME = "crash.log";
    private static final int MAX_BYTES = 256 * 1024; // 日志上限 256KB，超出后从头部截断

    private CrashGuard() {}

    /** 在 Activity/Application 创建最早期调用 */
    public static void install(Context ctx) {
        final Context app = ctx.getApplicationContext();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                StringBuilder sb = new StringBuilder();
                sb.append("=== 崩溃时间 ")
                        .append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()))
                        .append(" 线程: ").append(t.getName()).append(" ===\n");
                sb.append(Log.getStackTraceString(e)).append("\n\n");
                File f = new File(app.getFilesDir(), FILE_NAME);
                appendWithCap(f, sb.toString().getBytes("UTF-8"));
            } catch (Throwable ignored) {}
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    /** 读取崩溃日志（无则返回 null） */
    public static String last(Context ctx) {
        try {
            File f = new File(ctx.getFilesDir(), FILE_NAME);
            if (!f.exists() || f.length() == 0) return null;
            long len = Math.min(f.length(), 64 * 1024);
            byte[] b = new byte[(int) len];
            try (FileInputStream fi = new FileInputStream(f)) {
                int n = fi.read(b);
                if (n > 0) return new String(b, 0, n, "UTF-8");
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static void clear(Context ctx) {
        try { new File(ctx.getFilesDir(), FILE_NAME).delete(); } catch (Throwable ignored) {}
    }

    private static void appendWithCap(File f, byte[] data) throws Exception {
        long oldLen = f.exists() ? f.length() : 0;
        if (oldLen + data.length > MAX_BYTES) {
            // 简单截断：只保留最新内容
            try (FileOutputStream fo = new FileOutputStream(f)) {
                fo.write(data);
            }
        } else {
            try (FileOutputStream fo = new FileOutputStream(f, true)) {
                fo.write(data);
            }
        }
    }
}
