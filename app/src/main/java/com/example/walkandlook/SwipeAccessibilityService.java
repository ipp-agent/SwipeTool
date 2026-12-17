package com.example.walkandlook;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Path;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * 基于无障碍服务的屏幕滑动引擎。
 *
 * 通过 GestureDescription 向系统发送标准的触摸手势（stroke），
 * 支持直线与带弧度的轨迹、可调时长与循环。
 * 这里只做通用的输入事件模拟，不针对任何具体 App 做识别或对抗。
 *
 * 调度方式：上一次手势的完成回调到达后，再等待设定间隔派发下一次，
 * 保证同一时刻只有一笔注入手势在系统里执行（系统规定新注入会取消旧手势）。
 * 手势被系统取消、未被接受或等待回调超时时，只丢弃当前这一轮并稍后重试，
 * 不会让整次运行提前结束；只有手动停止、完成设定次数或达到时长上限才会停止。
 */
public class SwipeAccessibilityService extends AccessibilityService {

    private static final String TAG = "SwipeService";

    /** 静态实例，供 Activity 直接调用（同进程内）。 */
    private static SwipeAccessibilityService sInstance;
    private static volatile String sServiceIssue = "";

    /** 系统单次手势最多包含的笔画数，超出需要分批发送。 */
    private static final int MAX_STROKES_PER_GESTURE = 10;
    /** 系统单次手势的最长时长（毫秒）。 */
    private static final long MAX_GESTURE_DURATION_MS = 60000L;
    /** 手势被取消 / 未被系统接受后的重试间隔（毫秒）。 */
    private static final long RETRY_DELAY_MS = 800L;
    /** 等待系统手势回调的兜底超时余量（毫秒）。 */
    private static final long WATCHDOG_MARGIN_MS = 3000L;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private SwipeConfig mConfig;
    private boolean mRunning = false;
    private int mDoneCount = 0;
    /** 本轮运行同时滑动的区域数：普通模式 1，平板分屏模式 2。用于计数换算。 */
    private int mRegionCount = 1;
    private long mStartTime = 0L;
    /** 已完成的循环数（用于日志展示）。 */
    private int mCycleIndex = 0;

    /** 当前周期的分批手势：参数模式 1 批；录制序列每 10 笔一批。 */
    private final List<Batch> mBatches = new ArrayList<>();
    private int mBatchIndex = 0;
    /** 当前周期开始时的 uptimeMillis，用于按录制时间轴排程各批。 */
    private long mCycleStartUptime = 0L;
    /** 当前是否处于一个周期内（手势批次已生成，但尚未全部完成）。 */
    private boolean mInCycle = false;

    /** 录制序列按 run 缓存，避免每个循环都从磁盘读取解析 JSON。 */
    private RecordedSequence mRecordedSeq;

    /** 每次派发手势递增；回调 / 看门狗只认最新一次派发，停止或重试之后迟到的回调直接丢弃。 */
    private int mDispatchSeq = 0;
    private Runnable mWatchdogRunnable;
    /** 主界面延迟启动任务；由本服务统一调度，确保通知栏停止也能取消。 */
    private Runnable mPendingStartRunnable;

    /** 一批手势：对应一次 dispatchGesture。 */
    private static final class Batch {
        final GestureDescription gesture;
        /** 相对周期开始的启动时间（毫秒），参数模式为 0。 */
        final long startMs;
        /** 这一批手势的总时长（毫秒），用于看门狗与日志。 */
        final long durationMs;

        Batch(GestureDescription gesture, long startMs, long durationMs) {
            this.gesture = gesture;
            this.startMs = startMs;
            this.durationMs = durationMs;
        }
    }

    private final Runnable mStepRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                step();
            } catch (Throwable t) {
                onEngineError("step", t);
            }
        }
    };

    private final BroadcastReceiver mScreenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                SwipeLog.i(TAG, "屏幕熄灭" + (mRunning ? "（运行中，系统可能取消当前手势）" : ""));
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                SwipeLog.i(TAG, "屏幕点亮" + (mRunning ? "（继续运行）" : ""));
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        SwipeLog.install(this);
        SwipeLog.i(TAG, "无障碍服务 onCreate");
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mScreenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(mScreenReceiver, filter);
            }
        } catch (Throwable t) {
            SwipeLog.w(TAG, "注册屏幕状态监听失败: " + t);
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        sServiceIssue = "";
        DisplayMetrics dm = new DisplayMetrics();
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm != null) wm.getDefaultDisplay().getMetrics(dm);
        } catch (Throwable ignored) {
        }
        SwipeLog.i(TAG, "无障碍服务已连接 onServiceConnected（屏幕 " + dm.widthPixels + "×"
                + dm.heightPixels + "，density=" + dm.density + "）");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 本服务不需要监听事件，仅用于执行手势
    }

    @Override
    public void onInterrupt() {
        SwipeLog.w(TAG, "onInterrupt：系统中断无障碍服务");
        sServiceIssue = "系统中断了无障碍服务，请检查系统设置后重新开启";
        stopInternal("系统中断无障碍服务");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        SwipeLog.w(TAG, "onUnbind：无障碍服务被系统解绑");
        stopInternal("无障碍服务被系统解绑");
        if (sInstance == this) sInstance = null;
        sServiceIssue = "无障碍服务被系统断开（可能被后台清理），请在无障碍设置重新开启并允许后台运行";
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        SwipeLog.i(TAG, "无障碍服务 onDestroy");
        stopInternal("服务销毁");
        if (sInstance == this) sInstance = null;
        try {
            unregisterReceiver(mScreenReceiver);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    /** 服务是否已连接到系统。 */
    public static boolean isConnected() {
        return sInstance != null;
    }

    /** 最近一次服务或手势中断原因，供主界面区分「未连接」与「已中断」。 */
    public static String getServiceIssue() {
        return sServiceIssue;
    }

    /** 当前是否正在滑动。 */
    public static boolean isRunning() {
        return sInstance != null && sInstance.mRunning;
    }

    /** 是否有主界面发起、仍在倒计时中的启动任务。 */
    public static boolean isStartPending() {
        return sInstance != null && sInstance.mPendingStartRunnable != null;
    }

    /** 已完成的滑动次数。 */
    public static int getDoneCount() {
        return sInstance == null ? 0 : sInstance.mDoneCount;
    }

    /** 本次运行的循环次数上限：0 表示无限。 */
    public static int getLoops() {
        if (sInstance == null || sInstance.mConfig == null) return 0;
        return sInstance.mConfig.loops;
    }

    /** 剩余次数（所有区域合计）；无限循环或未运行时返回 -1。 */
    public static int getRemainingCount() {
        if (sInstance == null || sInstance.mConfig == null) return -1;
        int loops = sInstance.mConfig.loops;
        if (loops <= 0) return -1;
        return Math.max(0, loops * sInstance.mRegionCount - sInstance.mDoneCount);
    }

    /** 启动滑动。 */
    public static void start(SwipeConfig config) {
        if (sInstance == null) {
            SwipeLog.w(TAG, "start 被调用但无障碍服务未连接");
            return;
        }
        sInstance.startInternal(config);
    }

    /** 按配置中的 startDelaySec 延迟启动；重复调用会取消上一项待启动任务。 */
    public static void startDelayed(SwipeConfig config) {
        if (sInstance == null) {
            SwipeLog.w(TAG, "startDelayed 被调用但无障碍服务未连接");
            return;
        }
        sInstance.startDelayedInternal(config);
    }

    /** 停止滑动，同时取消尚未到期的延迟启动。 */
    public static void stop() {
        if (sInstance != null) sInstance.stopInternal("手动停止");
    }

    private void startDelayedInternal(final SwipeConfig config) {
        if (config == null) {
            SwipeLog.w(TAG, "忽略空配置");
            return;
        }
        stopInternal("重新开始");
        if (config.startDelaySec <= 0) {
            startInternal(config);
            return;
        }
        mPendingStartRunnable = new Runnable() {
            @Override
            public void run() {
                mPendingStartRunnable = null;
                startInternal(config);
            }
        };
        SwipeLog.i(TAG, "已安排延迟启动: " + config.startDelaySec + "s");
        mHandler.postDelayed(mPendingStartRunnable, config.startDelaySec * 1000L);
    }

    private void cancelPendingStart() {
        if (mPendingStartRunnable != null) {
            mHandler.removeCallbacks(mPendingStartRunnable);
            mPendingStartRunnable = null;
        }
    }

    private void startInternal(SwipeConfig config) {
        if (config == null) {
            SwipeLog.w(TAG, "忽略空配置");
            return;
        }
        stopInternal("重新开始");
        sServiceIssue = "";
        mConfig = config;
        mDoneCount = 0;
        mCycleIndex = 0;
        // 平板分屏模式：同时滑动两个区域；录制序列回放时不分屏（按整屏回放）。
        mRegionCount = (config.splitMode && !config.useRecorded) ? 2 : 1;
        mRecordedSeq = null;
        if (config.useRecorded) {
            try {
                long t0 = SystemClock.uptimeMillis();
                RecordedSequence seq = RecordedSwipeStore.find(this, config.recordedId);
                if (seq != null && hasPlayableStroke(seq)) {
                    mRecordedSeq = seq;
                    SwipeLog.i(TAG, "已加载录制序列「" + seq.name + "」笔数=" + seq.strokes.size()
                            + " 序列时长=" + seq.totalDurationMs() + "ms 读取耗时="
                            + (SystemClock.uptimeMillis() - t0) + "ms");
                } else {
                    // 用户明确选择录制回放时绝不静默改成另一组参数手势。
                    sServiceIssue = "录制序列不存在或没有有效轨迹，请重新选择";
                    SwipeLog.w(TAG, "录制序列不可用 id=" + config.recordedId + "，本次不启动");
                    return;
                }
            } catch (Throwable t) {
                sServiceIssue = "读取录制序列失败，请重新选择";
                SwipeLog.e(TAG, "读取录制序列失败，本次不启动", t);
                mRecordedSeq = null;
                return;
            }
        }
        mRunning = true;
        mStartTime = SystemClock.elapsedRealtime();
        SwipeLog.i(TAG, "开始运行: loops=" + config.loops + " 区域数=" + mRegionCount
                + " split=" + config.splitMode + " recorded=" + config.useRecorded
                + " 时长=" + config.durationMinMs + "~" + config.durationMaxMs + "ms"
                + " 往返=" + config.roundTrip + "(停顿" + config.pauseMs + "ms)"
                + " 间隔=" + (config.intervalRandom
                ? config.intervalMinMs + "~" + config.intervalMaxMs + "ms(随机)"
                : config.intervalMs + "ms")
                + " 抖动=" + Math.round(config.jitterPercent) + "%"
                + " 时长上限=" + config.maxDurationSec + "s");
        scheduleStep(0L);
    }

    private static boolean hasPlayableStroke(RecordedSequence seq) {
        for (RecordedSequence.Stroke stroke : seq.strokes) {
            if (stroke.points.size() >= 2) return true;
        }
        return false;
    }

    private void stopInternal(String reason) {
        boolean wasRunning = mRunning;
        boolean hadPendingStart = mPendingStartRunnable != null;
        cancelPendingStart();
        int done = mDoneCount;
        long elapsed = mStartTime > 0L ? SystemClock.elapsedRealtime() - mStartTime : 0L;
        SwipeConfig cfg = mConfig;
        mRunning = false;
        mDispatchSeq++; // 让已派发手势的回调失效
        mHandler.removeCallbacks(mStepRunnable);
        cancelWatchdog();
        mInCycle = false;
        mBatches.clear();
        mBatchIndex = 0;
        if (wasRunning && cfg != null) {
            String target = cfg.loops > 0 ? String.valueOf(cfg.loops * mRegionCount) : "∞";
            SwipeLog.i(TAG, "停止运行: 原因=" + reason + " 已完成=" + done + "/" + target
                    + " 用时=" + elapsed + "ms");
        }
        if (hadPendingStart) {
            SwipeLog.i(TAG, "已取消延迟启动: 原因=" + reason);
        }
        FloatingService.setGestureInProgress(false);
    }

    private void scheduleStep(long delayMs) {
        mHandler.removeCallbacks(mStepRunnable);
        if (delayMs <= 0L) {
            mHandler.post(mStepRunnable);
        } else {
            mHandler.postDelayed(mStepRunnable, delayMs);
        }
    }

    /** 调度器单步：不在周期内就开启新周期，在周期内就派发下一批。 */
    private void step() {
        if (!mRunning || mConfig == null) return;
        if (mInCycle) {
            dispatchCurrentBatch();
        } else {
            beginCycle();
        }
    }

    private void beginCycle() {
        // 运行时长上限（0 = 不限）
        if (mConfig.maxDurationSec > 0
                && SystemClock.elapsedRealtime() - mStartTime >= mConfig.maxDurationSec * 1000L) {
            stopInternal("达到运行时长上限 " + mConfig.maxDurationSec + "s");
            return;
        }
        // 循环次数上限（loops 指每个区域的次数；总目标 = loops × 区域数）
        if (mConfig.loops > 0 && mDoneCount >= (long) mConfig.loops * mRegionCount) {
            stopInternal("已完成设定次数");
            return;
        }
        List<Batch> batches = buildBatches(mConfig);
        if (batches == null || batches.isEmpty()) {
            sServiceIssue = "暂时无法生成手势，正在重试";
            SwipeLog.w(TAG, "生成手势失败（无有效批次），" + RETRY_DELAY_MS + "ms 后重试");
            scheduleStep(RETRY_DELAY_MS);
            return;
        }
        mBatches.clear();
        mBatches.addAll(batches);
        mBatchIndex = 0;
        mCycleStartUptime = SystemClock.uptimeMillis();
        mInCycle = true;
        scheduleStep(Math.max(0L, mBatches.get(0).startMs));
    }

    private void dispatchCurrentBatch() {
        if (mBatchIndex >= mBatches.size()) {
            // 防御：批次索引异常越界时按本周期完成处理
            onCycleCompleted();
            return;
        }
        final Batch batch = mBatches.get(mBatchIndex);
        long wait = mCycleStartUptime + batch.startMs - SystemClock.uptimeMillis();
        if (wait > 20L) {
            scheduleStep(wait);
            return;
        }
        final int seq = ++mDispatchSeq;
        FloatingService.setGestureInProgress(true);
        scheduleWatchdog(seq, batch.durationMs);
        final long t0 = SystemClock.uptimeMillis();
        boolean accepted;
        try {
            accepted = dispatchGesture(batch.gesture, new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription gestureDescription) {
                    try {
                        onGestureResult(seq, true, t0);
                    } catch (Throwable t) {
                        onEngineError("onCompleted", t);
                    }
                }

                @Override
                public void onCancelled(GestureDescription gestureDescription) {
                    try {
                        onGestureResult(seq, false, t0);
                    } catch (Throwable t) {
                        onEngineError("onCancelled", t);
                    }
                }
            }, mHandler);
        } catch (Throwable t) {
            SwipeLog.e(TAG, "dispatchGesture 抛出异常", t);
            accepted = false;
        }
        if (!accepted) {
            cancelWatchdog();
            mDispatchSeq++; // 丢弃可能迟到的回调
            FloatingService.setGestureInProgress(false);
            onCycleFailed("系统未接受手势（dispatchGesture 返回 false）", -1L);
            return;
        }
        SwipeLog.i(TAG, "第 " + (mCycleIndex + 1) + " 次 · 第 " + (mBatchIndex + 1) + "/"
                + mBatches.size() + " 批手势已派发（计划时长 " + batch.durationMs + "ms"
                + (batch.startMs > 0 ? "，起始偏移 " + batch.startMs + "ms" : "") + "）");
    }

    private void onGestureResult(int seq, boolean completed, long t0) {
        if (seq != mDispatchSeq || !mRunning) return; // 过期回调（已停止 / 已重试 / 已超时）
        cancelWatchdog();
        FloatingService.setGestureInProgress(false);
        long elapsed = SystemClock.uptimeMillis() - t0;
        if (!completed) {
            onCycleFailed("手势被系统取消（可能被其他触摸 / 系统手势 / 息屏打断）", elapsed);
            return;
        }
        mBatchIndex++;
        SwipeLog.i(TAG, "第 " + (mCycleIndex + 1) + " 次 · 第 " + mBatchIndex + "/" + mBatches.size()
                + " 批手势完成（实际耗时 " + elapsed + "ms）");
        if (mBatchIndex < mBatches.size()) {
            long delay = mCycleStartUptime + mBatches.get(mBatchIndex).startMs - SystemClock.uptimeMillis();
            scheduleStep(Math.max(0L, delay));
        } else {
            onCycleCompleted();
        }
    }

    private void onCycleCompleted() {
        mInCycle = false;
        mBatches.clear();
        mBatchIndex = 0;
        mDoneCount += mRegionCount;
        mCycleIndex++;
        sServiceIssue = "";
        int loops = mConfig.loops;
        int target = loops > 0 ? loops * mRegionCount : 0;
        SwipeLog.i(TAG, "第 " + mCycleIndex + " 次滑动完成，累计 " + mDoneCount + "/"
                + (target > 0 ? String.valueOf(target) : "∞"));
        if (loops > 0 && mDoneCount >= target) {
            stopInternal("已完成设定次数");
            return;
        }
        long interval = SwipeConfig.resolveInterval(mConfig);
        if (mConfig.maxDurationSec > 0) {
            long remain = mConfig.maxDurationSec * 1000L
                    - (SystemClock.elapsedRealtime() - mStartTime);
            if (remain <= 0) {
                stopInternal("达到运行时长上限 " + mConfig.maxDurationSec + "s");
                return;
            }
            // 间隔很长时也保证到达时长上限能按时停下
            interval = Math.min(interval, remain);
        }
        scheduleStep(interval);
    }

    /** 当前周期失败：不计入次数，稍后整轮重试；不会停止整次运行。 */
    private void onCycleFailed(String reason, long elapsed) {
        mInCycle = false;
        mBatches.clear();
        mBatchIndex = 0;
        sServiceIssue = reason;
        SwipeLog.w(TAG, "第 " + (mCycleIndex + 1) + " 次滑动未完成: " + reason
                + (elapsed >= 0 ? "（耗时 " + elapsed + "ms）" : "")
                + "，不计入次数，" + RETRY_DELAY_MS + "ms 后整轮重试");
        scheduleStep(RETRY_DELAY_MS);
    }

    private void onEngineError(String where, Throwable t) {
        SwipeLog.e(TAG, "运行异常 @" + where, t);
        sServiceIssue = "运行异常，已停止：" + t;
        try {
            stopInternal("运行异常: " + t);
        } catch (Throwable ignored) {
        }
    }

    private void scheduleWatchdog(final int seq, long durationMs) {
        cancelWatchdog();
        final long timeout = durationMs + WATCHDOG_MARGIN_MS;
        mWatchdogRunnable = new Runnable() {
            @Override
            public void run() {
                try {
                    if (seq != mDispatchSeq || !mRunning) return;
                    mDispatchSeq++; // 丢弃可能迟到的回调
                    FloatingService.setGestureInProgress(false);
                    SwipeLog.w(TAG, "等待手势回调超时（" + timeout
                            + "ms 内未收到 onCompleted / onCancelled），按失败处理");
                    onCycleFailed("等待系统手势回调超时，稍后重试", -1L);
                } catch (Throwable t) {
                    onEngineError("watchdog", t);
                }
            }
        };
        mHandler.postDelayed(mWatchdogRunnable, timeout);
    }

    private void cancelWatchdog() {
        if (mWatchdogRunnable != null) {
            mHandler.removeCallbacks(mWatchdogRunnable);
            mWatchdogRunnable = null;
        }
    }

    private DisplayMetrics getScreenMetrics() {
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) return null;
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getMetrics(dm);
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0) return null;
        return dm;
    }

    /** 生成一个周期内的手势批次：录制序列优先，否则按参数生成。 */
    private List<Batch> buildBatches(SwipeConfig c) {
        if (c.useRecorded) {
            return mRecordedSeq == null
                    ? Collections.emptyList() : buildRecordedBatches(mRecordedSeq);
        }
        return buildParamBatches(c);
    }

    /** 按参数生成一批手势（整屏或平板分屏两条路径共用一个手势）。 */
    private List<Batch> buildParamBatches(SwipeConfig c) {
        DisplayMetrics dm = getScreenMetrics();
        if (dm == null) return null;
        Random random = new Random();
        long duration = Math.max(1L, SwipeConfig.resolveDuration(c));
        long pause = 0L;
        if (c.roundTrip) {
            // 系统限制单次手势总时长 ≤ 60s，超出会让 StrokeDescription 直接抛异常（会拖垮整条无障碍服务）
            pause = Math.max(0L, Math.min(c.pauseMs, MAX_GESTURE_DURATION_MS - 2L));
            long maxDur = Math.max(1L, (MAX_GESTURE_DURATION_MS - pause) / 2L);
            if (duration > maxDur) {
                SwipeLog.w(TAG, "往返总时长超出系统上限，单程时长已从 " + duration + "ms 收敛到 " + maxDur + "ms");
                duration = maxDur;
            }
            if (pause != c.pauseMs) {
                SwipeLog.w(TAG, "往返停顿超出系统上限，已收敛到 " + pause + "ms");
            }
        } else if (duration > MAX_GESTURE_DURATION_MS) {
            SwipeLog.w(TAG, "滑动时长超出系统上限，已收敛到 " + MAX_GESTURE_DURATION_MS + "ms");
            duration = MAX_GESTURE_DURATION_MS;
        }

        try {
            GestureDescription.Builder builder = new GestureDescription.Builder();
            long span;
            if (c.splitMode && !c.useRecorded) {
                // 平板分屏模式：同一个手势里给每个半区各加一笔 stroke，两根手指完全同步
                Region[] regions = splitRegions(dm);
                for (Region r : regions) {
                    SwipeTrajectory t = SwipeTrajectory.generateInRegion(
                            c, r.w, r.h, r.x, r.y, dm.density, random);
                    builder.addStroke(new GestureDescription.StrokeDescription(
                            t.buildPath(random, false), 0, duration));
                    if (c.roundTrip) {
                        builder.addStroke(new GestureDescription.StrokeDescription(
                                t.buildPath(random, true), duration + pause, duration));
                    }
                }
                span = c.roundTrip ? duration * 2L + pause : duration;
            } else {
                SwipeTrajectory trajectory = SwipeTrajectory.generate(
                        c, dm.widthPixels, dm.heightPixels, dm.density, random);
                builder.addStroke(new GestureDescription.StrokeDescription(
                        trajectory.buildPath(random, false), 0, duration));
                if (c.roundTrip) {
                    // 去程 + 回程，回程在去程结束后再开始
                    builder.addStroke(new GestureDescription.StrokeDescription(
                            trajectory.buildPath(random, true), duration + pause, duration));
                    span = duration * 2L + pause;
                } else {
                    span = duration;
                }
            }
            List<Batch> result = new ArrayList<>(1);
            result.add(new Batch(builder.build(), 0L, span));
            return result;
        } catch (Throwable t) {
            // 轨迹生成失败时按本轮失败处理并重试（下次会重新随机），不再拖垮整次运行
            SwipeLog.w(TAG, "生成参数手势失败，本轮稍后重试: " + t);
            return null;
        }
    }

    /** 按屏幕方向切出两个半区：横屏左右、竖屏上下。用浮点切分，兼容奇数分辨率。 */
    private static Region[] splitRegions(DisplayMetrics dm) {
        float w = dm.widthPixels;
        float h = dm.heightPixels;
        if (w >= h) {
            // 横屏：左右分屏
            return new Region[]{
                    new Region(0f, 0f, w / 2f, h),
                    new Region(w / 2f, 0f, w - w / 2f, h)
            };
        }
        // 竖屏：上下分屏
        return new Region[]{
                new Region(0f, 0f, w, h / 2f),
                new Region(0f, h / 2f, w, h - h / 2f)
        };
    }

    /** 一个滑动区域：左上角 (x, y)、宽 w、高 h，单位像素。 */
    private static final class Region {
        final float x, y, w, h;

        Region(float x, float y, float w, float h) {
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
        }
    }

    /**
     * 把录制序列切分成手势批次：每一笔按其录制时的启动时间与持续时间发送，
     * 路径由密集的归一化采样点映射到当前屏幕，保留人手自然的抖动。
     * 系统单次手势最多 10 笔，超过时按时间顺序分批（回放时逐批串行派发）。
     */
    private List<Batch> buildRecordedBatches(RecordedSequence seq) {
        List<Batch> result = new ArrayList<>();
        DisplayMetrics dm = getScreenMetrics();
        if (dm == null) return result;
        final int w = dm.widthPixels;
        final int h = dm.heightPixels;

        List<RecordedSequence.Stroke> strokes = new ArrayList<>();
        for (RecordedSequence.Stroke s : seq.strokes) {
            if (s.points.size() >= 2) strokes.add(s);
        }
        if (strokes.isEmpty()) return result;
        Collections.sort(strokes, (a, b) -> Long.compare(a.startMs, b.startMs));

        for (int i = 0; i < strokes.size(); i += MAX_STROKES_PER_GESTURE) {
            int end = Math.min(strokes.size(), i + MAX_STROKES_PER_GESTURE);
            long batchStart = strokes.get(i).startMs;
            if (batchStart >= MAX_GESTURE_DURATION_MS) break;
            GestureDescription.Builder builder = new GestureDescription.Builder();
            boolean added = false;
            long batchDuration = 0L;

            for (int j = i; j < end; j++) {
                RecordedSequence.Stroke s = strokes.get(j);
                long start = Math.max(0L, s.startMs - batchStart);
                if (start >= MAX_GESTURE_DURATION_MS) continue;
                Path path = new Path();
                boolean started = false;
                for (RecordedSequence.Point p : s.points) {
                    float x = clamp(p.x * (w - 1f) + 0.5f, 1f, w - 1f);
                    float y = clamp(p.y * (h - 1f) + 0.5f, 1f, h - 1f);
                    if (!started) {
                        path.moveTo(x, y);
                        started = true;
                    } else {
                        path.lineTo(x, y);
                    }
                }
                if (!started) continue;
                long dur = Math.max(1L, Math.min(s.durationMs, MAX_GESTURE_DURATION_MS - start));
                try {
                    builder.addStroke(new GestureDescription.StrokeDescription(path, start, dur));
                } catch (Throwable t) {
                    SwipeLog.w(TAG, "跳过无法回放的一笔（start=" + start + "ms dur=" + dur + "ms）: " + t);
                    continue;
                }
                batchDuration = Math.max(batchDuration, start + dur);
                added = true;
            }
            if (!added) continue;
            GestureDescription gesture;
            try {
                gesture = builder.build();
            } catch (Throwable t) {
                SwipeLog.e(TAG, "录制序列批次构建失败，跳过该批", t);
                continue;
            }
            result.add(new Batch(gesture, batchStart, batchDuration));
        }
        return result;
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }
}
