package com.example.walkandlook;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;
import android.view.WindowManager;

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
 */
public class SwipeAccessibilityService extends AccessibilityService {

    /** 静态实例，供 Activity 直接调用（同进程内）。 */
    private static SwipeAccessibilityService sInstance;
    private static volatile String sServiceIssue = "";

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private SwipeConfig mConfig;
    private boolean mRunning = false;
    private int mDoneCount = 0;
    /** 本轮运行同时滑动的区域数：普通模式 1，平板分屏模式 2。用于计数换算。 */
    private int mRegionCount = 1;
    private long mStartTime = 0L;
    /** 上一轮手势实际占用的时长（毫秒），用于计算循环间隔（录制序列时长不固定）。 */
    private long mLastGestureSpanMs = 0L;
    private int mActiveGestures = 0;
    private boolean mCycleCounted = false;
    /** 已调度但尚未执行的录制批次，停止时需要一并取消。 */
    private final List<Runnable> mPendingBatches = new ArrayList<>();

    /** 系统单次手势最多包含的笔画数，超出需要分批发送。 */
    private static final int MAX_STROKES_PER_GESTURE = 10;
    /** 系统单次手势的最长时长（毫秒）。 */
    private static final long MAX_GESTURE_DURATION_MS = 60000L;

    private final Runnable mSwipeRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mRunning || mConfig == null) return;

            // 运行时长上限（0 = 不限）
            if (mConfig.maxDurationSec > 0
                    && SystemClock.elapsedRealtime() - mStartTime >= mConfig.maxDurationSec * 1000L) {
                stop();
                return;
            }

            mCycleCounted = false;
            boolean dispatched = swipeOnce(mConfig);
            if (!dispatched) {
                // 手势发送失败（例如屏幕不可交互），稍后重试
                mHandler.postDelayed(this, 1000L);
                return;
            }

            mDoneCount += mRegionCount;
            mCycleCounted = true;
            int loops = mConfig.loops;
            // loops 指「每个区域」的次数；总目标 = loops × 区域数，分屏模式两侧各算一次。
            if (loops > 0 && mDoneCount >= loops * mRegionCount) {
                stop();
                return;
            }
            // 一次完整循环耗时：往返时含去程+停顿+回程；录制序列则取该序列总时长。
            long fallbackDuration = SwipeConfig.resolveDuration(mConfig);
            long gestureSpan = mLastGestureSpanMs > 0L
                    ? mLastGestureSpanMs
                    : (mConfig.roundTrip
                    ? (fallbackDuration * 2L + mConfig.pauseMs)
                    : fallbackDuration);
            // 间隔：固定值，或在「最小~最大」之间随机（再叠加抖动扰动）
            long interval = SwipeConfig.resolveInterval(mConfig);
            long cycle = gestureSpan + interval + 50L; // 50ms 余量，避免手势重叠
            mHandler.postDelayed(this, cycle);
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        sServiceIssue = "";
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 本服务不需要监听事件，仅用于执行手势
    }

    @Override
    public void onInterrupt() {
        sServiceIssue = "系统中断了无障碍服务，请检查系统设置后重新开启";
        mActiveGestures = 0;
        FloatingService.setGestureInProgress(false);
        stopInternal();
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        stopInternal();
        if (sInstance == this) sInstance = null;
        sServiceIssue = "无障碍服务已断开，请回到系统设置重新开启";
        mActiveGestures = 0;
        FloatingService.setGestureInProgress(false);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        stopInternal();
        if (sInstance == this) sInstance = null;
        mActiveGestures = 0;
        FloatingService.setGestureInProgress(false);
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
        if (sInstance == null) return;
        sInstance.startInternal(config);
    }

    /** 停止滑动。 */
    public static void stop() {
        if (sInstance != null) sInstance.stopInternal();
    }

    private void startInternal(SwipeConfig config) {
        stopInternal();
        sServiceIssue = "";
        mConfig = config;
        mDoneCount = 0;
        mCycleCounted = false;
        // 平板分屏模式：同时滑动两个区域；录制序列回放时不分屏（按整屏回放）。
        mRegionCount = (config.splitMode && !config.useRecorded) ? 2 : 1;
        mRunning = true;
        mStartTime = SystemClock.elapsedRealtime();
        mHandler.post(mSwipeRunnable);
    }

    private void stopInternal() {
        mRunning = false;
        mHandler.removeCallbacks(mSwipeRunnable);
        clearPendingBatches();
    }

    private boolean dispatchGestureTracked(GestureDescription gesture) {
        mActiveGestures++;
        FloatingService.setGestureInProgress(true);
        boolean accepted = dispatchGesture(gesture, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription completedGesture) {
                finishGesture(false);
            }

            @Override
            public void onCancelled(GestureDescription cancelledGesture) {
                finishGesture(true);
            }
        }, mHandler);
        if (!accepted) {
            mActiveGestures = Math.max(0, mActiveGestures - 1);
            FloatingService.setGestureInProgress(mActiveGestures > 0);
            sServiceIssue = "系统暂未接受滑动手势，正在重试";
        }
        return accepted;
    }

    private void finishGesture(boolean cancelled) {
        boolean wasActive = mActiveGestures > 0;
        mActiveGestures = Math.max(0, mActiveGestures - 1);
        FloatingService.setGestureInProgress(mActiveGestures > 0);
        if (!cancelled || !wasActive) return;

        sServiceIssue = "系统取消了滑动手势，本轮已停止";
        if (mCycleCounted) {
            mDoneCount = Math.max(0, mDoneCount - mRegionCount);
            mCycleCounted = false;
        }
        stopInternal();
    }

    /**
     * 发送一次滑动手势。启用录制序列时按人手的真实轨迹回放；
     * 否则起点、长度、方向与弯曲都在这里重新随机，轨迹本身带横向摆动。
     */
    private boolean swipeOnce(SwipeConfig c) {
        if (c.useRecorded) {
            RecordedSequence seq = RecordedSwipeStore.find(this, c.recordedId);
            if (seq != null && !seq.strokes.isEmpty()) {
                mLastGestureSpanMs = Math.max(1L, seq.totalDurationMs());
                return playSequence(seq);
            }
            // 录制数据丢失（被删除 / 未选择）时回退到参数滑动，避免直接停住
        }

        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) return false;
        wm.getDefaultDisplay().getMetrics(dm);

        Random random = new Random();
        // 本次滑动的时长在「下限 ~ 上限」之间随机（相等时即固定）
        long duration = SwipeConfig.resolveDuration(c);

        // 录制序列回放时不分屏（保持整屏回放行为），即使序列丢失回退到参数滑动也不拆分。
        if (c.splitMode && !c.useRecorded) {
            return swipeSplit(c, dm, random, duration);
        }

        SwipeTrajectory trajectory = SwipeTrajectory.generate(
                c, dm.widthPixels, dm.heightPixels, dm.density, random);

        GestureDescription.Builder builder = new GestureDescription.Builder();
        if (c.roundTrip) {
            // 去程 + 回程，回程在去程结束后再开始
            builder.addStroke(new GestureDescription.StrokeDescription(
                    trajectory.buildPath(random, false), 0, duration));
            long returnStart = duration + c.pauseMs;
            builder.addStroke(new GestureDescription.StrokeDescription(
                    trajectory.buildPath(random, true), returnStart, duration));
            mLastGestureSpanMs = duration * 2L + c.pauseMs;
        } else {
            builder.addStroke(new GestureDescription.StrokeDescription(
                    trajectory.buildPath(random, false), 0, duration));
            mLastGestureSpanMs = duration;
        }

        return dispatchGestureTracked(builder.build());
    }

    /**
     * 平板分屏模式：把屏幕切成 2 个区域（横屏左右、竖屏上下），
     * 在<strong>同一个</strong> {@link GestureDescription} 里给每个区域各加一笔 stroke，
     * 一次 dispatchGesture 发出两根手指，保证两侧完全同步。起点 / 长度 / 弯曲等百分比
     * 都在各自半区内解析（{@link SwipeTrajectory#generateInRegion}），互不越界。
     */
    private boolean swipeSplit(SwipeConfig c, DisplayMetrics dm, Random random, long duration) {
        Region[] regions = splitRegions(dm);
        GestureDescription.Builder builder = new GestureDescription.Builder();
        for (Region r : regions) {
            SwipeTrajectory t = SwipeTrajectory.generateInRegion(
                    c, r.w, r.h, r.x, r.y, dm.density, random);
            builder.addStroke(new GestureDescription.StrokeDescription(
                    t.buildPath(random, false), 0, duration));
            if (c.roundTrip) {
                builder.addStroke(new GestureDescription.StrokeDescription(
                        t.buildPath(random, true), duration + c.pauseMs, duration));
            }
        }
        mLastGestureSpanMs = c.roundTrip ? duration * 2L + c.pauseMs : duration;
        return dispatchGestureTracked(builder.build());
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
            this.x = x; this.y = y; this.w = w; this.h = h;
        }
    }

    /**
     * 回放一整段录制序列：每一笔按其录制时的启动时间与持续时间发送，
     * 路径由密集的归一化采样点映射到当前屏幕，保留人手自然的抖动。
     * 系统单次手势最多 10 笔，超过时按时间顺序分批发送。
     */
    private boolean playSequence(RecordedSequence seq) {
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) return false;
        wm.getDefaultDisplay().getMetrics(dm);
        final int w = dm.widthPixels;
        final int h = dm.heightPixels;

        List<RecordedSequence.Stroke> strokes = new ArrayList<>();
        for (RecordedSequence.Stroke s : seq.strokes) {
            if (s.points.size() >= 2) strokes.add(s);
        }
        if (strokes.isEmpty()) return false;
        Collections.sort(strokes, (a, b) -> Long.compare(a.startMs, b.startMs));

        clearPendingBatches();

        for (int i = 0; i < strokes.size(); i += MAX_STROKES_PER_GESTURE) {
            int end = Math.min(strokes.size(), i + MAX_STROKES_PER_GESTURE);
            long batchStart = strokes.get(i).startMs;
            GestureDescription.Builder builder = new GestureDescription.Builder();
            boolean added = false;

            for (int j = i; j < end; j++) {
                RecordedSequence.Stroke s = strokes.get(j);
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
                long start = Math.max(0L, s.startMs - batchStart);
                long dur = Math.max(1L, Math.min(s.durationMs,
                        MAX_GESTURE_DURATION_MS - start));
                if (start >= MAX_GESTURE_DURATION_MS) continue;
                builder.addStroke(new GestureDescription.StrokeDescription(path, start, dur));
                added = true;
            }
            if (!added) continue;

            final GestureDescription gesture = builder.build();
            long delay = Math.max(0L, batchStart);
            if (delay == 0L) {
                if (!dispatchGestureTracked(gesture)) return false;
            } else {
                Runnable batch = () -> {
                    if (mRunning && !dispatchGestureTracked(gesture)) {
                        sServiceIssue = "系统未接受录制序列中的一笔滑动，本轮已停止";
                        if (mCycleCounted) {
                            mDoneCount = Math.max(0, mDoneCount - mRegionCount);
                            mCycleCounted = false;
                        }
                        stopInternal();
                    }
                };
                mPendingBatches.add(batch);
                mHandler.postDelayed(batch, delay);
            }
        }
        return true;
    }

    private void clearPendingBatches() {
        for (Runnable r : mPendingBatches) {
            mHandler.removeCallbacks(r);
        }
        mPendingBatches.clear();
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }
}
