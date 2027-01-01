package com.ldbsmh.telegrambubbleback;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.graphics.Rect;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedCallback;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam;

/**
 * Telegram 进程内「气泡根页面返回贴边」极简模块。
 *
 * <p>实证依据（Telegram 13.4.6 / org.telegram.messenger.web，classes2.dex 静态解析）：
 * <ul>
 *   <li>{@code org.telegram.ui.BubbleActivity#onBackPressed}：页面栈
 *       （ActionBarLayout#getFragmentStack）size==1 时直接 super.onBackPressed() 退出；
 *       多层时走 ActionBarLayout#F() 逐层退。BubbleActivity 未注册预测性返回回调。</li>
 *   <li>{@code org.telegram.ui.LaunchActivity} 在 onCreate 末尾以 PRIORITY_DEFAULT(0)
 *       向 getOnBackInvokedDispatcher() 注册自有回调（SDK&gt;=34 为
 *       OnBackAnimationCallback，含 onBackStarted/Progressed/Cancelled 滑动动画；
 *       SDK 33 为普通 OnBackInvokedCallback），onDestroy 注销。其回调最终走
 *       onBackPressed()/ActionBarLayout#F()，根页面经 delegate 同步调用 finish()。</li>
 *   <li>应用 manifest enableOnBackInvokedCallback=true。</li>
 * </ul>
 *
 * <p>接管方式（三层，互为兜底，任一层命中都不重复处理）：
 * <ol>
 *   <li>onCreate 后以 PRIORITY_OVERLAY(1) 注册本模块预测性返回回调；
 *       started/progressed/cancelled 转发给 Telegram 自有回调（保滑动动画），
 *       invoked 时：BubbleActivity 根页面+气泡模式直接 moveTaskToBack(true)；
 *       其余转发原生路径，并置 handlingBack 标记。</li>
 *   <li>hook Telegram 自有回调类的 onBackInvoked（反射发现，不依赖混淆类名）：
 *       若 overlay 优先级未被系统采纳、原生回调被直接调用，仍能置 handlingBack。</li>
 *   <li>hook 两 Activity 的 onBackPressed（非预测路径/硬件返回）与 Activity#finish：
 *       handlingBack 期间、气泡模式、根页面时，finish 转换为 moveTaskToBack(true)，
 *       不 finish。这样 LaunchActivity 的浮层/抽屉/搜索等原生优先处理全部保留，
 *       只有原生确实决定退出时才贴边。</li>
 * </ol>
 *
 * <p>未实证（待真机）：moveTaskToBack 在气泡任务上是否等价于贴边收起；
 * PRIORITY_OVERLAY 对普通应用回调是否被系统采纳（有第 2/3 层兜底）；
 * windowingMode 在气泡展开/收起态的实际取值（日志会打印）。
 */
public class TgBubbleBackModule extends XposedModule {
    private static final String TAG = "TgBubbleBack";
    private static final String BUILD_TAG = "v0.1.2";

    private static final String PKG_WEB = "org.telegram.messenger.web";
    private static final String PKG_MAIN = "org.telegram.messenger";
    private static final String CLS_LAUNCH = "org.telegram.ui.LaunchActivity";
    private static final String CLS_BUBBLE = "org.telegram.ui.BubbleActivity";
    private static final String CLS_LAYOUT = "org.telegram.ui.ActionBar.ActionBarLayout";

    // WindowConfiguration windowing modes（反射读取，避免隐藏 API 编译依赖）
    private static final int WINDOWING_MODE_FULLSCREEN = 1;
    private static final int WINDOWING_MODE_PINNED = 2;
    private static final int WINDOWING_MODE_FREEFORM = 5;

    // OnBackInvokedDispatcher.PRIORITY_OVERLAY
    private static final int PRIORITY_OVERLAY = 1;

    /** 本模块为每个 Activity 注册的回调，onDestroy 时注销。 */
    private static final Map<Activity, OnBackInvokedCallback> sOurCallbacks = new WeakHashMap<>();
    /** 已 hook 过 onBackInvoked 的 Telegram 自有回调类。 */
    private static final Set<Class<?>> sHookedTgCallbackClasses = ConcurrentHashMap.newKeySet();
    private static volatile boolean sHooked;

    /** 一次返回处理上下文：finish 转换只认返回开始时锁存的判定。 */
    private static final class BackCtx {
        final Activity activity;
        final boolean isBubble;
        final boolean root;
        final String depths;
        int depth;

        BackCtx(Activity a, boolean isBubble, boolean root, String depths) {
            this.activity = a;
            this.isBubble = isBubble;
            this.root = root;
            this.depths = depths;
        }
    }

    private static final ThreadLocal<BackCtx> sHandling = new ThreadLocal<>();

    private static void log(String msg) {
        Log.i(TAG, msg);
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log("module loaded: process=" + param.getProcessName()
                + " systemServer=" + param.isSystemServer()
                + " api=" + getApiVersion() + " build=" + BUILD_TAG);
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        String pkg = param.getPackageName();
        if (!PKG_WEB.equals(pkg) && !PKG_MAIN.equals(pkg)) return;
        if (sHooked) return;
        sHooked = true;
        ClassLoader cl = param.getDefaultClassLoader();
        log("package loaded: pkg=" + pkg + " first=" + param.isFirstPackage());
        try {
            hookActivityClass(cl.loadClass(CLS_LAUNCH));
        } catch (Throwable t) {
            log("hook LaunchActivity failed: " + t);
        }
        try {
            hookActivityClass(cl.loadClass(CLS_BUBBLE));
        } catch (Throwable t) {
            log("hook BubbleActivity failed: " + t);
        }
        // finish 声明在 Activity 上，hook 后按 thisObject 类名过滤。
        try {
            hook(Activity.class.getMethod("finish")).intercept(chain -> {
                Object self = chain.getThisObject();
                if (self instanceof Activity && isTargetActivity((Activity) self)) {
                    if (maybeConvertFinish((Activity) self)) return null;
                }
                return chain.proceed();
            });
            log("hooked Activity.finish (filtered)");
        } catch (Throwable t) {
            log("hook Activity.finish failed: " + t);
        }
    }

    private static boolean isTargetActivity(Activity a) {
        String n = a.getClass().getName();
        return CLS_LAUNCH.equals(n) || CLS_BUBBLE.equals(n);
    }

    private void hookActivityClass(Class<?> cls) throws Throwable {
        Method onCreate = cls.getDeclaredMethod("onCreate", Bundle.class);
        onCreate.setAccessible(true);
        hook(onCreate).intercept(chain -> {
            Object result = chain.proceed();
            Activity a = (Activity) chain.getThisObject();
            try {
                registerOurCallback(a);
            } catch (Throwable t) {
                log("register callback failed: activity=" + a.getClass().getSimpleName() + " err=" + t);
            }
            try {
                hookTgOwnCallback(a);
            } catch (Throwable t) {
                log("hook tg callback failed: activity=" + a.getClass().getSimpleName() + " err=" + t);
            }
            return result;
        });

        Method onDestroy = cls.getDeclaredMethod("onDestroy");
        onDestroy.setAccessible(true);
        hook(onDestroy).intercept(chain -> {
            Activity a = (Activity) chain.getThisObject();
            unregisterOurCallback(a);
            return chain.proceed();
        });

        Method onBackPressed = cls.getDeclaredMethod("onBackPressed");
        onBackPressed.setAccessible(true);
        hook(onBackPressed).intercept(chain -> {
            Activity a = (Activity) chain.getThisObject();
            if (sHandling.get() != null) {
                // 已在本次返回处理中（预测回调转发进来），原生照常走，
                // finish 转换由 finish hook 按锁存判定处理。
                return chain.proceed();
            }
            State st = evaluate(a);
            log("onBackPressed: activity=" + a.getClass().getSimpleName() + " " + st.describe());
            if (isBubbleActivity(a) && st.isBubble && st.root) {
                // BubbleActivity 根页面原生直接 super 退出，无浮层优先处理，
                // 直接贴边，避免 super -> dispatcher -> 本模块回调的递归。
                moveToBack(a, "onBackPressed");
                return null;
            }
            BackCtx ctx = new BackCtx(a, st.isBubble, st.root, st.depths);
            ctx.depth = 1;
            sHandling.set(ctx);
            try {
                return chain.proceed();
            } finally {
                sHandling.remove();
            }
        });
        log("hooked " + cls.getName() + " onCreate/onDestroy/onBackPressed");
    }

    // ---------- 预测性返回回调 ----------

    private void registerOurCallback(Activity a) {
        if (Build.VERSION.SDK_INT < 33) {
            log("register callback skipped: sdk=" + Build.VERSION.SDK_INT);
            return;
        }
        synchronized (sOurCallbacks) {
            if (sOurCallbacks.containsKey(a)) return;
        }
        OnBackInvokedCallback cb = Build.VERSION.SDK_INT >= 34
                ? new AnimCallback(a) : new PlainCallback(a);
        a.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(PRIORITY_OVERLAY, cb);
        synchronized (sOurCallbacks) {
            sOurCallbacks.put(a, cb);
        }
        log("callback registered: activity=" + a.getClass().getSimpleName()
                + " priority=" + PRIORITY_OVERLAY + " sdk=" + Build.VERSION.SDK_INT);
    }

    private static void unregisterOurCallback(Activity a) {
        OnBackInvokedCallback cb;
        synchronized (sOurCallbacks) {
            cb = sOurCallbacks.remove(a);
        }
        if (cb == null) return;
        try {
            a.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(cb);
            log("callback unregistered: activity=" + a.getClass().getSimpleName());
        } catch (Throwable t) {
            log("callback unregister failed: " + t);
        }
    }

    /** SDK 33：普通回调，无动画事件。 */
    private final class PlainCallback implements OnBackInvokedCallback {
        private final Activity activity;

        PlainCallback(Activity a) {
            this.activity = a;
        }

        @Override
        public void onBackInvoked() {
            handleInvoked(activity, "callback33");
        }
    }

    /** SDK 34+：动画回调，started/progressed/cancelled 转发 Telegram 自有回调保动画。 */
    private final class AnimCallback implements OnBackAnimationCallback {
        private final Activity activity;

        AnimCallback(Activity a) {
            this.activity = a;
        }

        @Override
        public void onBackStarted(BackEvent backEvent) {
            State st = evaluate(activity);
            log("onBackStarted: activity=" + activity.getClass().getSimpleName() + " " + st.describe());
            OnBackInvokedCallback tg = findTgCallback(activity);
            if (tg instanceof OnBackAnimationCallback) {
                ((OnBackAnimationCallback) tg).onBackStarted(backEvent);
            }
        }

        @Override
        public void onBackProgressed(BackEvent backEvent) {
            OnBackInvokedCallback tg = findTgCallback(activity);
            if (tg instanceof OnBackAnimationCallback) {
                ((OnBackAnimationCallback) tg).onBackProgressed(backEvent);
            }
        }

        @Override
        public void onBackCancelled() {
            log("onBackCancelled: activity=" + activity.getClass().getSimpleName()
                    + " action=pass(cancelled, no moveTaskToBack)");
            OnBackInvokedCallback tg = findTgCallback(activity);
            if (tg instanceof OnBackAnimationCallback) {
                ((OnBackAnimationCallback) tg).onBackCancelled();
            }
        }

        @Override
        public void onBackInvoked() {
            handleInvoked(activity, "callback34");
        }
    }

    private void handleInvoked(Activity a, String via) {
        if (sHandling.get() != null) {
            // 递归进入（原生 super.onBackPressed 经 dispatcher 回到本回调）：
            // 按锁存判定直接收尾，不再转发。
            BackCtx ctx = sHandling.get();
            log("onBackInvoked reentrant: activity=" + a.getClass().getSimpleName()
                    + " via=" + via + " isBubble=" + ctx.isBubble + " root=" + ctx.root);
            if (ctx.isBubble && ctx.root) {
                moveToBack(a, via + "-reentrant");
            } else {
                a.finish();
            }
            return;
        }
        State st = evaluate(a);
        log("onBackInvoked: activity=" + a.getClass().getSimpleName() + " via=" + via + " " + st.describe());
        if (isBubbleActivity(a) && st.isBubble && st.root) {
            moveToBack(a, via);
            return;
        }
        BackCtx ctx = new BackCtx(a, st.isBubble, st.root, st.depths);
        ctx.depth = 1;
        sHandling.set(ctx);
        try {
            OnBackInvokedCallback tg = findTgCallback(a);
            if (tg != null) {
                log("forward to tg callback: " + tg.getClass().getName());
                tg.onBackInvoked();
            } else {
                a.onBackPressed();
            }
        } finally {
            sHandling.remove();
        }
    }

    /**
     * hook Telegram 自有回调的 onBackInvoked（第 2 层兜底）。
     * 回调对象靠字段扫描发现：Activity 字段中值实现 OnBackInvokedCallback
     * 且不是本模块回调的，即 Telegram 自有回调（13.4.6 LaunchActivity 中
     * SDK&gt;=34 / SDK 33 各一个字段，任一时刻至多一个非空）。
     */
    private void hookTgOwnCallback(Activity a) {
        OnBackInvokedCallback tg = findTgCallback(a);
        if (tg == null) {
            log("no tg own callback: activity=" + a.getClass().getSimpleName());
            return;
        }
        Class<?> cls = tg.getClass();
        if (!sHookedTgCallbackClasses.add(cls)) return;
        try {
            Method m = cls.getMethod("onBackInvoked");
            hook(m).intercept(chain -> {
                if (sHandling.get() != null) return chain.proceed();
                // overlay 未生效、原生回调被系统直接调用：锁存判定后放行原生，
                // 根页面+气泡的 finish 由 finish hook 转换。
                Activity act = findActivityField(chain.getThisObject());
                if (act == null) return chain.proceed();
                State st = evaluate(act);
                log("tg callback onBackInvoked (direct): activity=" + act.getClass().getSimpleName() + " " + st.describe());
                BackCtx ctx = new BackCtx(act, st.isBubble, st.root, st.depths);
                ctx.depth = 1;
                sHandling.set(ctx);
                try {
                    return chain.proceed();
                } finally {
                    sHandling.remove();
                }
            });
            log("hooked tg callback: " + cls.getName());
        } catch (Throwable t) {
            sHookedTgCallbackClasses.remove(cls);
            log("hook tg callback failed: " + cls.getName() + " err=" + t);
        }
    }

    /** 在回调对象字段里找它持有的 Activity（13.4.6 为 final LaunchActivity 字段）。 */
    private static Activity findActivityField(Object holder) {
        Class<?> c = holder.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (Activity.class.isAssignableFrom(f.getType())) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(holder);
                        if (v instanceof Activity) return (Activity) v;
                    } catch (Throwable ignored) {
                    }
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static OnBackInvokedCallback findTgCallback(Activity a) {
        OnBackInvokedCallback ours;
        synchronized (sOurCallbacks) {
            ours = sOurCallbacks.get(a);
        }
        Class<?> c = a.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (!OnBackInvokedCallback.class.isAssignableFrom(f.getType())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(a);
                    if (v instanceof OnBackInvokedCallback && v != ours) {
                        return (OnBackInvokedCallback) v;
                    }
                } catch (Throwable ignored) {
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    // ---------- finish 转换 ----------

    /** @return true 表示已转换为 moveTaskToBack，跳过原生 finish。 */
    private static boolean maybeConvertFinish(Activity a) {
        BackCtx ctx = sHandling.get();
        if (ctx == null || ctx.activity != a) {
            State st = evaluate(a);
            log("finish: activity=" + a.getClass().getSimpleName() + " handlingBack=false " + st.describe() + " action=pass");
            return false;
        }
        log("finish: activity=" + a.getClass().getSimpleName()
                + " handlingBack=true isBubble=" + ctx.isBubble
                + " depths=" + ctx.depths + " root=" + ctx.root);
        if (ctx.isBubble && ctx.root) {
            moveToBack(a, "finish-convert");
            return true;
        }
        log("finish action=pass (not bubble-root)");
        return false;
    }

    private static void moveToBack(Activity a, String via) {
        boolean ok = a.moveTaskToBack(true);
        log("action=moveTaskToBack: activity=" + a.getClass().getSimpleName()
                + " via=" + via + " result=" + ok);
    }

    private static boolean isBubbleActivity(Activity a) {
        return CLS_BUBBLE.equals(a.getClass().getName());
    }

    // ---------- 状态判定 ----------

    private static final class State {
        boolean isBubble;
        boolean root;
        String depths = "[]";
        int windowingMode = -1;
        String launchedFromBubble = "unknown";
        int decorW = -1;
        int decorH = -1;
        int displayW = -1;
        int displayH = -1;
        String bubbleReason = "?";
        String rootReason = "?";

        String describe() {
            return "isBubble=" + isBubble + " bubbleReason=" + bubbleReason
                    + " depths=" + depths + " root=" + root + " rootReason=" + rootReason
                    + " windowingMode=" + windowingMode
                    + " launchedFromBubble=" + launchedFromBubble
                    + " decor=" + decorW + "x" + decorH
                    + " display=" + displayW + "x" + displayH;
        }
    }

    private static State evaluate(Activity a) {
        State st = new State();
        st.windowingMode = windowingMode(a);
        Boolean launched = launchedFromBubble(a);
        st.launchedFromBubble = launched == null ? "unknown" : launched.toString();
        measureSizes(a, st);

        // 0.1.1 修复：气泡任务内 Activity 的 windowingMode 很可能就是
        // FULLSCREEN(1)（TaskView 整体缩放呈现），0.1.0 把 FULLSCREEN 放在
        // 第一分支一票否决，isLaunchedFromBubble/BubbleActivity 判定永远
        // 轮不到，气泡判定恒 false、三层兜底全放行。
        // 新顺序：先看气泡信号（launchedFromBubble / BubbleActivity 类 /
        // pinned / freeform），再用 decor 尺寸 vs 显示尺寸区分
        // 「气泡展开态」（decor 明显小于屏幕）与「真全屏」（decor≈屏幕）。
        boolean bubbleSignal = Boolean.TRUE.equals(launched)
                || isBubbleActivity(a)
                || st.windowingMode == WINDOWING_MODE_PINNED
                || st.windowingMode == WINDOWING_MODE_FREEFORM;
        boolean sizeKnown = st.decorW > 0 && st.decorH > 0
                && st.displayW > 0 && st.displayH > 0;
        boolean fullLike = sizeKnown
                && st.decorW >= st.displayW * 0.98
                && st.decorH >= st.displayH * 0.98;
        // 0.1.2：通用应用气泡（key_app_bubble，LaunchActivity）下
        // isLaunchedFromBubble 大概率 false、非 BubbleActivity、
        // windowingMode 未知，气泡信号可能全无。小窗尺寸本身即信号：
        // decor 宽或高明显小于显示尺寸（宽<95% 或高<90%）就按气泡/小窗态
        // 处理，分屏/自由窗同样贴边可接受；真全屏双边≈100% 不命中。
        // 真机实证（通用气泡 LaunchActivity）：decor=1320x2459、
        // display=1440x3200，宽 91.7%、高 76.8%。
        boolean smallWindow = sizeKnown
                && (st.decorW < st.displayW * 0.95
                || st.decorH < st.displayH * 0.90);
        if (!bubbleSignal && smallWindow) {
            st.isBubble = true;
            st.bubbleReason = "small-window-signal";
        } else if (!bubbleSignal) {
            st.isBubble = false;
            st.bubbleReason = sizeKnown
                    ? "no-bubble-signal+fullscreen-size"
                    : "no-bubble-signal+size-unknown";
        } else if (fullLike) {
            // 有气泡信号但 decor 约等于整屏：气泡已展开成真全屏，
            // 保留原生退出。
            st.isBubble = false;
            st.bubbleReason = "bubble-signal-but-fullscreen-size";
        } else if (sizeKnown) {
            st.isBubble = true;
            st.bubbleReason = "bubble-signal+smaller-than-display";
        } else {
            // 尺寸测不到、区分不了：宁可贴边也不要退出（模块目的）。
            st.isBubble = true;
            st.bubbleReason = "bubble-signal+size-unknown";
        }

        List<Integer> depths = stackDepths(a);
        st.depths = depths.toString();
        int max = 0;
        for (int d : depths) max = Math.max(max, d);
        // 0.1.1 修复：LaunchActivity 3 个 ActionBarLayout 副栏可能各有一层，
        // depths 如 [1,1,0] 合计 2，0.1.0 的 sum<=1 会误判非根。
        // 根页面只看最深一栈：max<=1 即无聊天页层级；副栏空/单层不否决。
        // 找不到 layout（depths 为空）时 root=false，保守放行原生。
        if (depths.isEmpty()) {
            st.root = false;
            st.rootReason = "no-layout-found";
        } else if (max <= 1) {
            st.root = true;
            st.rootReason = "maxDepth<=1";
        } else {
            st.root = false;
            st.rootReason = "maxDepth=" + max;
        }
        return st;
    }

    /** decorView 尺寸与显示尺寸：气泡展开窗明显小于屏幕，真全屏约等于屏幕。 */
    private static void measureSizes(Activity a, State st) {
        try {
            View decor = a.getWindow() != null ? a.getWindow().getDecorView() : null;
            if (decor != null) {
                st.decorW = decor.getWidth();
                st.decorH = decor.getHeight();
            }
        } catch (Throwable t) {
            log("measure decor failed: " + t);
        }
        try {
            WindowManager wm = a.getSystemService(WindowManager.class);
            if (wm != null && Build.VERSION.SDK_INT >= 30) {
                Rect b = wm.getCurrentWindowMetrics().getBounds();
                // getCurrentWindowMetrics 是当前窗口 bounds，气泡下即气泡窗；
                // 显示尺寸另取 maximumWindowMetrics。
                Rect max = wm.getMaximumWindowMetrics().getBounds();
                st.displayW = max.width();
                st.displayH = max.height();
                if (st.decorW <= 0) {
                    st.decorW = b.width();
                    st.decorH = b.height();
                }
            }
        } catch (Throwable t) {
            log("measure display failed: " + t);
        }
        if (st.displayW <= 0 || st.displayH <= 0) {
            try {
                st.displayW = a.getResources().getDisplayMetrics().widthPixels;
                st.displayH = a.getResources().getDisplayMetrics().heightPixels;
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 页面栈深度：扫描 Activity 字段中类型为 ActionBarLayout 者，
     * 调其未混淆的 getFragmentStack() 取 size。
     * 13.4.6：BubbleActivity 1 个 layout；LaunchActivity 3 个（主/平板副栏），
     * 非平板气泡下副栏为 null 或空栈。
     */
    private static List<Integer> stackDepths(Activity a) {
        List<Integer> out = new ArrayList<>();
        Class<?> c = a.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (!CLS_LAYOUT.equals(f.getType().getName())) continue;
                try {
                    f.setAccessible(true);
                    Object layout = f.get(a);
                    if (layout == null) continue;
                    Method m = layout.getClass().getMethod("getFragmentStack");
                    Object stack = m.invoke(layout);
                    if (stack instanceof List) out.add(((List<?>) stack).size());
                } catch (Throwable t) {
                    log("stackDepths failed: field=" + f.getName() + " err=" + t);
                }
            }
            c = c.getSuperclass();
        }
        return out;
    }

    private static Boolean launchedFromBubble(Activity a) {
        try {
            Method m = Activity.class.getMethod("isLaunchedFromBubble");
            Object v = m.invoke(a);
            return v instanceof Boolean ? (Boolean) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int windowingMode(Activity a) {
        try {
            Object config = a.getResources().getConfiguration();
            Method getWc = config.getClass().getMethod("getWindowConfiguration");
            Object wc = getWc.invoke(config);
            Method getMode = wc.getClass().getMethod("getWindowingMode");
            Object v = getMode.invoke(wc);
            return v instanceof Integer ? (Integer) v : -1;
        } catch (Throwable t) {
            return -1;
        }
    }
}
