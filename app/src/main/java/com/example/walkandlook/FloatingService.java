package com.example.walkandlook;

import android.animation.ValueAnimator;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 悬浮球服务：在任何应用之上提供一个可拖动的圆形按钮，
 * 单击切换「开始 / 停止」滑动，同时在前台通知里提供相同操作。
 *
 * 仅作为控制入口，本身不执行任何平台识别或对抗逻辑。
 */
public class FloatingService extends Service {

    private static final String TAG = "FloatingService";
    private static FloatingService sInstance;

    public static final String ACTION_START = "com.example.walkandlook.FLOAT_START";
    public static final String ACTION_STOP = "com.example.walkandlook.FLOAT_STOP";
    public static final String ACTION_TOGGLE = "com.example.walkandlook.FLOAT_TOGGLE";

    private static final String CHANNEL_ID = "floating_swipe";
    private static final int NOTIF_ID = 2001;

    /** 松手时距左右边缘小于该值（dp）才贴边隐藏。 */
    private static final int EDGE_SNAP_THRESHOLD_DP = 48;
    /** 贴边后仍露出的宽度（dp），避免完全藏起来点不到。 */
    private static final int EDGE_PEEK_DP = 24;

    private WindowManager mWindowManager;
    private FrameLayout mBall;        // 圆形外框：渐变背景 + 阴影
    private ImageView mBallIcon;      // 居中的播放 / 停止图标
    private TextView mBadge;          // 底部小角标：剩余次数 / 已完成次数
    private WindowManager.LayoutParams mParams;
    private boolean mRunning = false;
    private boolean mTouchThrough = false;
    private ValueAnimator mEdgeAnimator;

    /** 定时同步无障碍服务的真实运行状态（主界面也可能直接启动滑动）。 */
    private final Handler mUiHandler = new Handler(Looper.getMainLooper());
    private int mLastNotifiedDone = -1;
    private final Runnable mSyncRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                boolean running = SwipeAccessibilityService.isRunning()
                        || SwipeAccessibilityService.isStartPending();
                if (running != mRunning) {
                    mRunning = running;
                    mLastNotifiedDone = -1;
                    SwipeLog.i(TAG, "同步滑动状态: " + (running ? "运行中" : "已停止"));
                    updateBallLook();
                    updateNotification();
                }
                updateBadge();
                // 运行中完成的次数变化时，同步刷新通知文案
                if (mRunning) {
                    int done = SwipeAccessibilityService.getDoneCount();
                    if (done != mLastNotifiedDone) {
                        mLastNotifiedDone = done;
                        updateNotification();
                    }
                }
            } catch (Throwable t) {
                SwipeLog.e(TAG, "同步悬浮球状态异常", t);
            } finally {
                mUiHandler.postDelayed(this, 500L);
            }
        }
    };

    private void startUiSync() {
        mUiHandler.removeCallbacks(mSyncRunnable);
        mUiHandler.post(mSyncRunnable);
    }

    private void stopUiSync() {
        mUiHandler.removeCallbacks(mSyncRunnable);
    }

    /** 悬浮球服务是否正在运行（供主界面判断是否需要重复拉起）。 */
    private static boolean sRunning = false;

    public static boolean isRunning() {
        return sRunning;
    }

    /** 自动手势执行期间让触摸穿过悬浮球，避免覆盖层截走滑动起点。 */
    public static void setGestureInProgress(boolean inProgress) {
        FloatingService service = sInstance;
        if (service != null) service.setBallTouchThrough(inProgress);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        SwipeLog.install(this);
        sInstance = this;
        SwipeLog.i(TAG, "悬浮球服务 onCreate");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        SwipeLog.i(TAG, "onStartCommand action=" + action);

        if (ACTION_STOP.equals(action)) {
            SwipeLog.i(TAG, "通知栏点「退出」：关闭整个应用");
            sRunning = false;
            stopSwipe();
            removeBall();
            stopForegroundCompat();
            stopSelf();
            // 「退出」= 直接关闭整个应用：结束当前进程，避免通知 / 后台残留
            android.os.Process.killProcess(android.os.Process.myPid());
            return START_NOT_STICKY;
        }

        if (!ensureForeground()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (mBall == null) {
            showBall();
        }
        sRunning = true;
        startUiSync();
        if (ACTION_TOGGLE.equals(action)) {
            toggle();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        SwipeLog.i(TAG, "悬浮球服务 onDestroy");
        if (sInstance == this) sInstance = null;
        sRunning = false;
        stopUiSync();
        stopSwipe();
        removeBall();
        super.onDestroy();
    }

    // ---------- 悬浮球 ----------

    private void showBall() {
        mWindowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (mWindowManager == null) {
            SwipeLog.w(TAG, "WindowManager 不可用：不显示悬浮球，仅通知栏控制");
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            // 没有悬浮窗权限时不显示球，但保留前台服务与通知栏控制（进程进入前台，降低后台被杀概率）
            SwipeLog.i(TAG, "未授予悬浮窗权限：不显示悬浮球，仅通知栏控制");
            return;
        }

        int size = dp(60);
        mBall = new FrameLayout(this);
        mBall.setClickable(true);
        mBall.setFocusable(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            mBall.setElevation(dp(8));
        }
        mBallIcon = new ImageView(this);
        mBallIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        // 图标放进 FrameLayout 并指定 Gravity.CENTER，保证严格居中
        mBall.addView(mBallIcon, new FrameLayout.LayoutParams(
                dp(26), dp(26), Gravity.CENTER));
        mBallIcon.setTranslationY(-dp(4));

        // 底部小角标：运行中显示剩余 / 已完成次数，停止时隐藏
        mBadge = new TextView(this);
        mBadge.setTextColor(Color.WHITE);
        mBadge.setTextSize(9f);
        mBadge.setGravity(Gravity.CENTER);
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setShape(GradientDrawable.RECTANGLE);
        badgeBg.setCornerRadius(dp(7));
        badgeBg.setColor(0xCC000000);
        mBadge.setBackground(badgeBg);
        mBadge.setPadding(dp(3), 0, dp(3), 0);
        mBadge.setVisibility(View.GONE);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        badgeLp.bottomMargin = dp(4);
        mBall.addView(mBadge, badgeLp);

        updateBallLook();
        updateBadge();

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        mParams = new WindowManager.LayoutParams(
                size, size, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        mParams.gravity = Gravity.TOP | Gravity.START;
        mParams.x = dp(12);
        mParams.y = dp(220);

        setupTouch();

        try {
            mWindowManager.addView(mBall, mParams);
            SwipeLog.i(TAG, "悬浮球已显示");
        } catch (Throwable t) {
            SwipeLog.e(TAG, "悬浮球添加失败，降级为仅通知栏控制", t);
            Toast.makeText(this, "悬浮球添加失败，请检查「显示在其他应用上层」权限",
                    Toast.LENGTH_LONG).show();
            mBall = null;
            mBadge = null;
            mParams = null;
        }
    }

    private void updateBallLook() {
        if (mBall == null) return;
        // 渐变填充 + 白色描边，比单色更有质感；运行中绿色，停止时灰蓝
        int[] colors = mRunning
                ? new int[]{0xFF66BB6A, 0xFF2E7D32}
                : new int[]{0xFF78909C, 0xFF37474F};
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR, colors);
        bg.setShape(GradientDrawable.OVAL);
        bg.setStroke(dp(2), Color.WHITE);
        mBall.setBackground(bg);
        if (mBallIcon != null) {
            mBallIcon.setImageResource(mRunning ? R.drawable.ic_stop : R.drawable.ic_play);
        }
        updateBadge();
    }

    /** 刷新悬浮球底部角标：有限循环显示「剩余次数」，无限循环显示「已完成次数」。 */
    private void updateBadge() {
        if (mBadge == null) return;
        if (!mRunning || SwipeAccessibilityService.isStartPending()) {
            mBadge.setVisibility(View.GONE);
            return;
        }
        int remaining = SwipeAccessibilityService.getRemainingCount();
        int done = SwipeAccessibilityService.getDoneCount();
        mBadge.setText(remaining >= 0 ? String.valueOf(remaining) : String.valueOf(done));
        mBadge.setVisibility(View.VISIBLE);
    }

    private void setupTouch() {
        mBall.setOnTouchListener(new View.OnTouchListener() {
            float downRawX, downRawY;
            int startX, startY;
            boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        cancelEdgeAnimation();
                        downRawX = e.getRawX();
                        downRawY = e.getRawY();
                        startX = mParams.x;
                        startY = mParams.y;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int dx = (int) (e.getRawX() - downRawX);
                        int dy = (int) (e.getRawY() - downRawY);
                        if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) {
                            moved = true;
                        }
                        mParams.x = startX + dx;
                        mParams.y = startY + dy;
                        updateBallLayout();
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (!moved) {
                            toggle();
                        } else {
                            // 松手后若靠近左右边缘，贴边半隐藏（保留一小段可见）
                            snapToEdgeIfNeeded();
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private void updateBallLayout() {
        if (mWindowManager == null || mBall == null || mParams == null) return;
        try {
            mWindowManager.updateViewLayout(mBall, mParams);
        } catch (Throwable ignored) {
        }
    }

    private void setBallTouchThrough(boolean touchThrough) {
        if (mParams == null || mTouchThrough == touchThrough) return;
        mTouchThrough = touchThrough;
        if (touchThrough) {
            mParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        } else {
            mParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        }
        updateBallLayout();
    }

    /**
     * 松手后贴边：靠近左侧只露右边一小段，靠近右侧只露左边一小段，
     * 始终保留 {@link #EDGE_PEEK_DP} 宽可见，避免完全隐藏后点不到。
     */
    private void snapToEdgeIfNeeded() {
        if (mWindowManager == null || mBall == null || mParams == null) return;

        DisplayMetrics dm = new DisplayMetrics();
        mWindowManager.getDefaultDisplay().getMetrics(dm);
        int screenW = dm.widthPixels;
        int screenH = dm.heightPixels;
        int size = mParams.width;
        int threshold = dp(EDGE_SNAP_THRESHOLD_DP);
        int peek = Math.min(dp(EDGE_PEEK_DP), size / 2);

        // 纵向先限制在屏幕内
        mParams.y = Math.max(0, Math.min(mParams.y, screenH - size));

        boolean nearLeft = mParams.x <= threshold;
        boolean nearRight = mParams.x + size >= screenW - threshold;
        if (nearLeft && nearRight) {
            // 屏幕异常狭窄时取更近的一侧
            nearLeft = mParams.x + size / 2 <= screenW / 2;
            nearRight = !nearLeft;
        }

        if (nearLeft) {
            animateBallTo(-size + peek);
        } else if (nearRight) {
            animateBallTo(screenW - peek);
        } else {
            mParams.x = Math.max(0, Math.min(mParams.x, screenW - size));
            updateBallLayout();
        }
    }

    /** 平滑移动到目标 X（贴边用）。 */
    private void animateBallTo(final int targetX) {
        if (mParams == null) return;
        int startX = mParams.x;
        if (startX == targetX) {
            updateBallLayout();
            return;
        }
        cancelEdgeAnimation();
        mEdgeAnimator = ValueAnimator.ofInt(startX, targetX);
        mEdgeAnimator.setDuration(180L);
        mEdgeAnimator.setInterpolator(new DecelerateInterpolator());
        mEdgeAnimator.addUpdateListener(a -> {
            if (mParams == null) return;
            mParams.x = (int) a.getAnimatedValue();
            updateBallLayout();
        });
        mEdgeAnimator.start();
    }

    private void cancelEdgeAnimation() {
        if (mEdgeAnimator != null) {
            mEdgeAnimator.cancel();
            mEdgeAnimator = null;
        }
    }

    private void removeBall() {
        cancelEdgeAnimation();
        stopUiSync();
        if (mWindowManager != null && mBall != null) {
            try {
                mWindowManager.removeView(mBall);
            } catch (Throwable ignored) {
            }
        }
        mBall = null;
        mBadge = null;
    }

    // ---------- 启停 ----------

    private void toggle() {
        if (mRunning || SwipeAccessibilityService.isRunning()
                || SwipeAccessibilityService.isStartPending()) {
            stopSwipe();
        } else {
            startSwipe();
        }
    }

    private void startSwipe() {
        SwipeConfig c = SwipeConfigStore.load(this);
        if (!SwipeAccessibilityService.isConnected()) {
            SwipeLog.w(TAG, "悬浮球开始滑动失败：无障碍服务未连接");
            Toast.makeText(this, "无障碍服务未连接，请先开启无障碍权限", Toast.LENGTH_LONG).show();
            return;
        }
        SwipeLog.i(TAG, "悬浮球触发开始滑动");
        SwipeAccessibilityService.start(c);
        mRunning = SwipeAccessibilityService.isRunning();
        updateBallLook();
        updateNotification();
    }

    private void stopSwipe() {
        SwipeLog.i(TAG, "悬浮球触发停止滑动");
        SwipeAccessibilityService.stop();
        mRunning = false;
        updateBallLook();
        updateNotification();
    }

    // ---------- 前台通知 ----------

    /** 启动前台通知；失败时记录日志并返回 false，避免异常拖垮整个进程（无障碍服务也会随之断掉）。 */
    private boolean ensureForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "悬浮滑动控制", NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
        }
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, n);
            }
            return true;
        } catch (Throwable t) {
            SwipeLog.e(TAG, "startForeground 失败，前台服务无法启动", t);
            return false;
        }
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        try {
            nm.notify(NOTIF_ID, buildNotification());
        } catch (Throwable t) {
            SwipeLog.w(TAG, "更新通知失败: " + t);
        }
    }

    private Notification buildNotification() {
        PendingIntent togglePi = PendingIntent.getService(this, 1,
                new Intent(this, FloatingService.class).setAction(ACTION_TOGGLE),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        // 「退出」：停止滑动 + 移除悬浮球 + 结束前台服务
        PendingIntent exitPi = PendingIntent.getService(this, 2,
                new Intent(this, FloatingService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        // 点击通知主体回到 App 主界面
        PendingIntent openPi = PendingIntent.getActivity(this, 3,
                new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        String text;
        if (SwipeAccessibilityService.isStartPending()) {
            text = "等待延迟启动 · 点「停止」可取消";
        } else if (mRunning) {
            int done = SwipeAccessibilityService.getDoneCount();
            int remaining = SwipeAccessibilityService.getRemainingCount();
            text = remaining >= 0
                    ? "运行中 · 已完成 " + done + " 次，还剩 " + remaining + " 次"
                    : "运行中 · 已完成 " + done + " 次";
        } else {
            text = "已就绪 · 点悬浮球开始，点「退出」关闭应用";
        }

        b.setContentTitle("屏幕滑动 · 悬浮控制")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_play,
                        mRunning ? "停止" : "开始", togglePi).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        "退出", exitPi).build());

        return b.build();
    }

    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics());
    }
}
