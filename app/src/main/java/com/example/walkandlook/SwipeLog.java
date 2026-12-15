package com.example.walkandlook;

import android.content.Context;
import android.util.Log;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 轻量本地日志：写入 App 私有目录 filesDir/logs/swipe.log，按大小滚动（保留上一份），
 * 供「执行」页的「查看运行日志」排查断连 / 手势被取消 / 进程被杀等问题。
 * 每行写入后立即 flush，进程崩溃时已写内容不会丢失；同时接管未捕获异常处理器，
 * 在进程崩溃前把堆栈落盘。
 */
public final class SwipeLog {

    private static final String LOG_DIR = "logs";
    private static final String FILE_NAME = "swipe.log";
    private static final long MAX_BYTES = 256L * 1024L;
    private static final Object LOCK = new Object();

    private static File sDir;
    private static File sFile;
    private static BufferedWriter sWriter;
    private static boolean sInstalled = false;

    private SwipeLog() {
    }

    /** 初始化日志目录并安装崩溃记录器；可在任意入口重复调用。 */
    public static void install(Context ctx) {
        synchronized (LOCK) {
            if (!sInstalled) {
                try {
                    File dir = new File(ctx.getApplicationContext().getFilesDir(), LOG_DIR);
                    if (!dir.exists()) dir.mkdirs();
                    sDir = dir;
                    sFile = new File(dir, FILE_NAME);
                    openWriterLocked();
                    sInstalled = true;
                    String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
                    writeLocked("I", "Log", "==== 日志开始 " + time + " ====", null);
                } catch (Throwable t) {
                    sWriter = null;
                }
            }
            installCrashHandlerLocked();
        }
    }

    public static void i(String tag, String msg) {
        synchronized (LOCK) {
            writeLocked("I", tag, msg, null);
        }
    }

    public static void w(String tag, String msg) {
        synchronized (LOCK) {
            writeLocked("W", tag, msg, null);
        }
    }

    public static void e(String tag, String msg, Throwable t) {
        synchronized (LOCK) {
            writeLocked("E", tag, msg, t);
        }
    }

    /** 读取最近 maxLines 行（先旧文件再当前文件），供界面展示。 */
    public static String readTail(Context ctx, int maxLines) {
        synchronized (LOCK) {
            if (sWriter != null) {
                try {
                    sWriter.flush();
                } catch (Throwable ignored) {
                }
            }
            File dir = sDir;
            if (dir == null || !dir.exists()) return "";
            StringBuilder all = new StringBuilder();
            appendFile(new File(dir, FILE_NAME + ".1"), all);
            appendFile(new File(dir, FILE_NAME), all);
            if (all.length() == 0) return "";
            String[] lines = all.toString().split("\r?\n");
            int start = Math.max(0, lines.length - maxLines);
            StringBuilder out = new StringBuilder();
            for (int i = start; i < lines.length; i++) {
                if (i > start) out.append('\n');
                out.append(lines[i]);
            }
            return out.toString();
        }
    }

    /** 清空当前日志与备份日志。 */
    public static void clear(Context ctx) {
        synchronized (LOCK) {
            if (!sInstalled) return;
            try {
                if (sWriter != null) sWriter.close();
            } catch (Throwable ignored) {
            }
            sWriter = null;
            try {
                if (sDir != null) {
                    new File(sDir, FILE_NAME + ".1").delete();
                    if (sFile != null) sFile.delete();
                }
                if (sFile != null) openWriterLocked();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void writeLocked(String level, String tag, String msg, Throwable t) {
        if (sWriter == null || sFile == null) return;
        try {
            if (sFile.length() > MAX_BYTES) rotateLocked();
            if (sWriter == null) return;
            String time = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
            StringBuilder sb = new StringBuilder(128);
            sb.append(time).append(' ').append(level).append('/').append(tag).append(": ").append(msg);
            if (t != null) sb.append('\n').append(Log.getStackTraceString(t));
            sb.append('\n');
            sWriter.write(sb.toString());
            sWriter.flush();
        } catch (Throwable ignored) {
        }
    }

    private static void openWriterLocked() throws Exception {
        sWriter = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(sFile, true), StandardCharsets.UTF_8), 4096);
    }

    private static void rotateLocked() {
        try {
            if (sWriter != null) sWriter.close();
        } catch (Throwable ignored) {
        }
        sWriter = null;
        try {
            File old = new File(sDir, FILE_NAME + ".1");
            if (old.exists()) old.delete();
            if (sFile.exists()) sFile.renameTo(old);
            openWriterLocked();
        } catch (Throwable ignored) {
        }
    }

    private static void appendFile(File f, StringBuilder out) {
        if (f == null || !f.exists()) return;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            out.append(bos.toString("UTF-8"));
        } catch (Throwable ignored) {
        }
    }

    private static void installCrashHandlerLocked() {
        Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        if (prev instanceof CrashHandler) return;
        Thread.setDefaultUncaughtExceptionHandler(new CrashHandler(prev));
    }

    /** 进程崩溃前把未捕获异常堆栈写入日志，再交还给系统默认处理器。 */
    private static final class CrashHandler implements Thread.UncaughtExceptionHandler {
        private final Thread.UncaughtExceptionHandler mPrev;

        CrashHandler(Thread.UncaughtExceptionHandler prev) {
            mPrev = prev;
        }

        @Override
        public void uncaughtException(Thread t, Throwable e) {
            try {
                synchronized (LOCK) {
                    writeLocked("E", "Crash", "未捕获异常 thread=" + t.getName(), e);
                }
            } catch (Throwable ignored) {
            }
            if (mPrev != null) {
                mPrev.uncaughtException(t, e);
            } else {
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(10);
            }
        }
    }
}
