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
 *
 * <p><b>DEX 自适应（0.1.3）：不写死混淆名，运行时按特征找。</b>
 * 混淆每版都变的是类名/字段名/方法名，不变的是结构特征：
 * <ul>
 *   <li>按类型找字段：页面栈持有者、Telegram 自有回调对象，都是扫 Activity
 *       字段按类型/接口认定，不记字段名；</li>
 *   <li>按签名找方法：页面栈方法优先 getFragmentStack()（未混淆），
 *       找不到就挑「无参、返回 List」的方法，结果按类缓存；</li>
 *   <li>按 Manifest 锚：目标 Activity 类名变了，就用 PackageManager 查该包
 *       LAUNCHER 入口 Activity 兜底（Manifest 声明的名字跨版本稳定）；</li>
 *   <li>按结构特征认气泡：Activity 类名含 Bubble，即气泡 Activity。</li>
 * </ul>
 * 13.4.6 是验证基线，不是只能跑这一版。
 */
public class TgBubbleBackModule extends XposedModule {
    private static final String TAG = "TgBubbleBack";
    private static final String BUILD_TAG = "v0.1.7";

    public TgBubbleBackModule() {
        // 框架按 java_init.list 反射实例化，构造函数里就把实例挂上，
        // 保证 onModuleLoaded 的第一条日志也能走框架日志 API。
        sInstance = this;
    }

    private static final String PKG_WEB = "org.telegram.messenger.web";
    private static final String PKG_MAIN = "org.telegram.messenger";
    // 类名只作为首选锚点，找不到时依次回落到 Manifest 声明（见 resolveTargetClasses）。
    private static final String CLS_LAUNCH = "org.telegram.ui.LaunchActivity";
    private static final String CLS_BUBBLE = "org.telegram.ui.BubbleActivity";
    private static final String CLS_LAYOUT = "org.telegram.ui.ActionBar.ActionBarLayout";

    /** 已解析出的目标 Activity 类（Manifest 锚点，跨版本稳定）。 */
    private static final Set<Class<?>> sTargetActivityClasses = ConcurrentHashMap.newKeySet();
    /** 已 hook 过的方法（父类兜底可能被两个目标类各请求一次，去重）。 */
    private static final Set<Method> sHookedMethods = ConcurrentHashMap.newKeySet();
    /** 页面栈方法：优先 getFragmentStack，找不到按签名（无参返回 List）兜底。 */
    private static final Map<Class<?>, Method> sStackMethods = new ConcurrentHashMap<>();

    // WindowConfiguration windowing modes（反射读取，避免隐藏 API 编译依赖）
    private static final int WINDOWING_MODE_FULLSCREEN = 1;
    private static final int WINDOWING_MODE_PINNED = 2;
    private static final int WINDOWING_MODE_FREEFORM = 5;

    // OnBackInvokedDispatcher.PRIORITY_OVERLAY
    private static final int PRIORITY_OVERLAY = 1;

    /**
     * 本模块为每个 Activity 注册的回调，onDestroy 时注销。
     * value 必须弱引用：回调对象强引用 Activity，若 value 强引用，
     * WeakHashMap 的 value 反过来钉住 key，onDestroy 注销漏掉时
     * Activity 永远回收不了。注册期间回调由 dispatcher 强持有，
     * 弱 value 不影响存活。
     */
    private static final Map<Activity, java.lang.ref.WeakReference<OnBackInvokedCallback>>
            sOurCallbacks = new WeakHashMap<>();
    /** 已 hook 过 onBackInvoked 的 Telegram 自有回调类。 */
    private static final Set<Class<?>> sHookedTgCallbackClasses = ConcurrentHashMap.newKeySet();
    /** 已装 hook 的包名：web/main 两包同进程时各自装，不能共用一个标志。 */
    private static final Set<String> sHookedPackages = ConcurrentHashMap.newKeySet();
    /** Activity.finish 只 hook 一次（第二个包进来时跳过，避免重复拦截）。 */
    private static volatile boolean sFinishHooked;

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

    /** 模块实例：静态 log() 需要它来走框架侧的日志 API。 */
    private static volatile TgBubbleBackModule sInstance;

    /** 远程偏好组名与日志开关键：模块 App 侧写入，注入进程侧读取。 */
    private static final String PREFS_NAME = "tgbb";
    private static final String PREF_LOG = "log";

    /** 日志开关缓存：null = 还没读（未知），TRUE/FALSE = 已读到的值。 */
    private static volatile Boolean sLogEnabled;

    /**
     * 读取日志开关。远程偏好由 LSPosed 从模块 App 同步过来；
     * 读不到（框架未 attach、App 没装、prefs 不存在）一律按关闭处理。
     * 结果缓存，避免每条日志都查一次 SharedPreferences。
     */
    private static boolean logEnabled() {
        Boolean cached = sLogEnabled;
        if (cached != null) return cached;
        boolean on = false;
        boolean readOk = false;
        TgBubbleBackModule inst = sInstance;
        if (inst != null) {
            try {
                on = inst.getRemotePreferences(PREFS_NAME).getBoolean(PREF_LOG, false);
                readOk = true;
            } catch (Throwable ignored) {
                // 框架未 attach / prefs 不可用
            }
        }
        // 只有真的读到值才缓存；读不到（早期 attach 之前）不缓存，
        // 否则会把「读不到」误当成「关闭」并且再也不刷新。
        if (readOk) sLogEnabled = on;
        return on;
    }

    private static volatile boolean sPrefWatcherRegistered;

    /**
     * 偏好监听器必须静态强引用持有：SharedPreferences 的监听器表是弱引用，
     * 传匿名 lambda 注册完就没人引用，GC 后监听静默失效——拨开关不再
     * 实时生效，只能等进程重启重读。这是日志开关最容易踩的坑。
     */
    private static final android.content.SharedPreferences.OnSharedPreferenceChangeListener
            sPrefListener = (prefs, key) -> {
        // key 为 null 表示整组被 clear，同样要刷新缓存。
        if (key == null || PREF_LOG.equals(key)) {
            sLogEnabled = prefs.getBoolean(PREF_LOG, false);
        }
    };

    /**
     * 注册偏好变更监听：模块 App 里改开关后，注入进程侧能立刻生效，
     * 不必等重启 Telegram。注册失败（框架不支持/已注册）静默忽略，
     * 但不置已注册标记，下次 onPackageLoaded 还能重试。
     */
    private static synchronized void watchLogPref() {
        if (sPrefWatcherRegistered) return;
        TgBubbleBackModule inst = sInstance;
        if (inst == null) return;
        try {
            inst.getRemotePreferences(PREFS_NAME)
                    .registerOnSharedPreferenceChangeListener(sPrefListener);
            sPrefWatcherRegistered = true;
        } catch (Throwable ignored) {
        }
    }

    /**
     * 日志走 libxposed 框架的 log()（LSPosed 侧可见），不再用 android.util.Log。
     * 普通判定日志受设置开关控制；加载/适配诊断走 logAlways 始终输出，
     * 否则日志默认关时排查连模块有没有加载、适配走哪条路都看不到。
     * 框架日志级别常量直接用 android.util.Log 的数值（libxposed 未单独定义）。
     */
    private static void log(String msg) {
        if (!logEnabled()) return;
        logAlways(msg);
    }

    /** 加载/适配诊断日志：不受日志开关控制，始终输出。 */
    private static void logAlways(String msg) {
        TgBubbleBackModule inst = sInstance;
        if (inst != null) {
            try {
                inst.log(Log.INFO, TAG, msg);
                return;
            } catch (Throwable ignored) {
            }
        }
        // 极早期（实例还没挂上）兜底，避免日志丢失。
        Log.i(TAG, msg);
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        logAlways("module loaded: process=" + param.getProcessName()
                + " systemServer=" + param.isSystemServer()
                + " api=" + getApiVersion() + " build=" + BUILD_TAG);
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        String pkg = param.getPackageName();
        if (!PKG_WEB.equals(pkg) && !PKG_MAIN.equals(pkg)) return;
        if (!sHookedPackages.add(pkg)) return;
        watchLogPref();
        ClassLoader cl = param.getDefaultClassLoader();
        logAlways("package loaded: pkg=" + pkg + " first=" + param.isFirstPackage());
        List<Class<?>> targets = resolveTargetClasses(cl, pkg);
        for (Class<?> cls : targets) {
            try {
                hookActivityClass(cls);
            } catch (Throwable t) {
                logAlways("hook activity failed: " + cls.getName() + " err=" + t);
            }
        }
        if (targets.isEmpty()) {
            logAlways("no target activity resolved: module inert");
        }
        // finish 声明在 Activity 上，hook 后按 thisObject 类过滤。
        // 第二个包同进程进来时 finish 已 hook 过，跳过避免重复拦截。
        if (sFinishHooked) return;
        sFinishHooked = true;
        try {
            hook(Activity.class.getMethod("finish")).intercept(chain -> {
                Object self = chain.getThisObject();
                if (self instanceof Activity && isTargetActivity((Activity) self)) {
                    if (maybeConvertFinish((Activity) self)) return null;
                }
                return chain.proceed();
            });
            logAlways("hooked Activity.finish (filtered)");
        } catch (Throwable t) {
            sFinishHooked = false;
            logAlways("hook Activity.finish failed: " + t);
        }
    }

    /**
     * 目标 Activity 解析：不写死混淆名。
     * 首选已知类名（Manifest 中声明，跨版本稳定）；类名变更时依次回落：
     *   1) 包管理器里该应用的 LAUNCHER 入口 Activity（Manifest 锚点）；
     *   2) 该包 manifest 里声明的、类名含 Bubble 的 Activity（气泡入口）。
     */
    private static List<Class<?>> resolveTargetClasses(ClassLoader cl, String pkg) {
        List<Class<?>> out = new ArrayList<>();
        Class<?> launch = tryLoad(cl, CLS_LAUNCH);
        Class<?> bubble = tryLoad(cl, CLS_BUBBLE);
        if (launch != null && isActivityClass(launch)) out.add(launch);
        if (bubble != null && isActivityClass(bubble) && bubble != launch) out.add(bubble);

        if (launch == null) {
            // LaunchActivity 名变了：用 Manifest 的 launcher 入口兜底。
            for (String name : launcherActivities(pkg)) {
                Class<?> c = tryLoad(cl, name);
                if (c != null && isActivityClass(c) && !out.contains(c)) {
                    out.add(c);
                    logAlways("resolved launch via manifest launcher: " + name);
                    break;
                }
            }
        }
        if (bubble == null) {
            // BubbleActivity 名变了：它不是 launcher，从 manifest 里找
            // 类名含 Bubble 的 Activity（应用内声明的气泡入口）。
            for (String name : bubbleActivityNames(pkg)) {
                Class<?> c = tryLoad(cl, name);
                if (c != null && isActivityClass(c) && !out.contains(c)) {
                    out.add(c);
                    logAlways("resolved bubble via manifest: " + name);
                    break;
                }
            }
        }
        sTargetActivityClasses.addAll(out);
        for (Class<?> c : out) logAlways("target activity: " + c.getName());
        return out;
    }

    /** 该包 manifest 中类名含 Bubble 的 Activity 名（气泡 Activity 改名后的锚点）。 */
    private static List<String> bubbleActivityNames(String pkg) {
        List<String> names = new ArrayList<>();
        try {
            android.content.Context ctx = appContext();
            android.content.pm.PackageManager pm =
                    ctx == null ? null : ctx.getPackageManager();
            if (pm == null) return names;
            android.content.pm.ActivityInfo[] ais = pm.getPackageInfo(
                    pkg, android.content.pm.PackageManager.GET_ACTIVITIES).activities;
            if (ais == null) return names;
            for (android.content.pm.ActivityInfo ai : ais) {
                String n = ai == null ? null : ai.name;
                if (n == null) continue;
                String simple = n.substring(n.lastIndexOf('.') + 1);
                if (simple.contains("Bubble") && !names.contains(n)) names.add(n);
            }
        } catch (Throwable t) {
            log("bubbleActivityNames failed: " + t);
        }
        return names;
    }

    /** 取应用 Context 用于查 PackageManager；拿不到返回 null，调用方自动降级。 */
    private static volatile boolean sAppContextWarned;

    private static android.content.Context appContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method cur = at.getMethod("currentApplication");
            Object app = cur.invoke(null);
            if (app instanceof android.content.Context) return (android.content.Context) app;
            warnAppContextOnce("currentApplication returned null");
        } catch (Throwable t) {
            warnAppContextOnce(String.valueOf(t));
        }
        return null;
    }

    /** 拿不到 Context 只提示一次，避免每次解析都刷日志。 */
    private static void warnAppContextOnce(String reason) {
        if (sAppContextWarned) return;
        sAppContextWarned = true;
        log("appContext unavailable: " + reason + " (manifest fallback disabled)");
    }

    private static List<String> launcherActivities(String pkg) {
        List<String> names = new ArrayList<>();
        try {
            android.content.Context ctx = appContext();
            android.content.pm.PackageManager pm =
                    ctx == null ? null : ctx.getPackageManager();
            if (pm == null) return names;
            android.content.Intent intent = new android.content.Intent(
                    android.content.Intent.ACTION_MAIN, null);
            intent.addCategory(android.content.Intent.CATEGORY_LAUNCHER);
            intent.setPackage(pkg);
            List<android.content.pm.ResolveInfo> ris =
                    pm.queryIntentActivities(intent, 0);
            for (android.content.pm.ResolveInfo ri : ris) {
                String n = ri.activityInfo == null ? null : ri.activityInfo.name;
                if (n != null && !names.contains(n)) names.add(n);
            }
        } catch (Throwable t) {
            log("launcherActivities failed: " + t);
        }
        return names;
    }

    private static Class<?> tryLoad(ClassLoader cl, String name) {
        try {
            return cl.loadClass(name);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isActivityClass(Class<?> c) {
        return Activity.class.isAssignableFrom(c) && c != Activity.class;
    }

    private static boolean isTargetActivity(Activity a) {
        return sTargetActivityClasses.contains(a.getClass())
                || CLS_LAUNCH.equals(a.getClass().getName())
                || CLS_BUBBLE.equals(a.getClass().getName());
    }

    private void hookActivityClass(Class<?> cls) throws Throwable {
        // onCreate 是必需锚点：拿不到就无法注册回调。
        // 子类没覆写时不行——那说明它没自有 onCreate，仍可从父类方法挂钩。
        Method onCreate;
        boolean onCreateFromSuper = false;
        try {
            onCreate = cls.getDeclaredMethod("onCreate", Bundle.class);
        } catch (Throwable t) {
            try {
                onCreate = Activity.class.getDeclaredMethod("onCreate", Bundle.class);
                onCreateFromSuper = true;
            } catch (Throwable t2) {
                // 明确记下锚点缺失与后续影响，便于改名场景定位（该类完全不接管）。
                log("onCreate anchor missing: class=" + cls.getName()
                        + " err=" + t + " consequence=class-not-hooked");
                throw t;
            }
            log("onCreate anchor via superclass: class=" + cls.getName()
                    + " method=" + onCreate.getDeclaringClass().getName());
        }
        onCreate.setAccessible(true);
        final boolean onCreateSuper = onCreateFromSuper;
        if (sHookedMethods.contains(onCreate)) {
            log("onCreate already hooked: " + onCreate.getDeclaringClass().getName());
        } else {
            hook(onCreate).intercept(chain -> {
                Object result = chain.proceed();
                Object self = chain.getThisObject();
                if (!(self instanceof Activity)) return result;
                Activity a = (Activity) self;
                if (onCreateSuper && !isTargetActivity(a)) {
                    // 挂在 Activity 父类上时，所有 Activity 的 onCreate 都会进来，
                    // 只处理目标类，别去给别的 Activity 注册回调。
                    return result;
                }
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
            sHookedMethods.add(onCreate);
        }

        try {
            Method onDestroy;
            boolean onDestroyFromSuper = false;
            try {
                onDestroy = cls.getDeclaredMethod("onDestroy");
            } catch (Throwable t) {
                onDestroy = Activity.class.getDeclaredMethod("onDestroy");
                onDestroyFromSuper = true;
                log("onDestroy via superclass: class=" + cls.getName());
            }
            onDestroy.setAccessible(true);
            if (sHookedMethods.contains(onDestroy)) {
                log("onDestroy already hooked: " + onDestroy.getDeclaringClass().getName());
            } else {
                final boolean destroySuper = onDestroyFromSuper;
                hook(onDestroy).intercept(chain -> {
                    Activity a = (Activity) chain.getThisObject();
                    if (!destroySuper || isTargetActivity(a)) {
                        unregisterOurCallback(a);
                    }
                    return chain.proceed();
                });
                sHookedMethods.add(onDestroy);
            }
        } catch (Throwable t) {
            log("hook onDestroy failed (optional): " + cls.getName() + " err=" + t);
        }

        // onBackPressed 声明在 Activity 上，子类未必覆写：父类兜一层，
        // 没覆写也能被 hook 到（这是第 3 层兜底）。
        boolean fromSuperclass = false;
        Method onBackPressed = null;
        try {
            onBackPressed = cls.getDeclaredMethod("onBackPressed");
        } catch (Throwable ignored) {
        }
        if (onBackPressed == null) {
            try {
                onBackPressed = Activity.class.getDeclaredMethod("onBackPressed");
                fromSuperclass = true;
            } catch (Throwable ignored) {
            }
        }
        if (onBackPressed == null) {
            log("no onBackPressed hook target: " + cls.getName());
            return;
        }
        onBackPressed.setAccessible(true);
        final boolean fallbackHook = fromSuperclass;
        if (sHookedMethods.contains(onBackPressed)) {
            // 父类兜底方法已被另一个目标类 hook 过：不重复注册。
            log("onBackPressed already hooked: " + onBackPressed.getDeclaringClass().getName());
            return;
        }
        hook(onBackPressed).intercept(chain -> {
            Activity a = (Activity) chain.getThisObject();
            if (fallbackHook && !isTargetActivity(a)) {
                // 挂在 Activity 父类上时，所有 Activity 的返回都会进来，
                // 必须按目标类过滤，否则别的 Activity 也被拖进判定。
                return chain.proceed();
            }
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
        // hook 成功后才记入去重集合：注册失败时另一个目标类还能重试。
        sHookedMethods.add(onBackPressed);
        log("hooked " + cls.getName() + " onCreate/onDestroy/onBackPressed");
    }

    // ---------- 预测性返回回调 ----------

    private void registerOurCallback(Activity a) {
        if (Build.VERSION.SDK_INT < 33) {
            log("register callback skipped: sdk=" + Build.VERSION.SDK_INT);
            return;
        }
        synchronized (sOurCallbacks) {
            java.lang.ref.WeakReference<OnBackInvokedCallback> ref = sOurCallbacks.get(a);
            if (ref != null && ref.get() != null) return;
        }
        OnBackInvokedCallback cb = Build.VERSION.SDK_INT >= 34
                ? new AnimCallback(a) : new PlainCallback(a);
        a.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(PRIORITY_OVERLAY, cb);
        synchronized (sOurCallbacks) {
            sOurCallbacks.put(a, new java.lang.ref.WeakReference<>(cb));
        }
        log("callback registered: activity=" + a.getClass().getSimpleName()
                + " priority=" + PRIORITY_OVERLAY + " sdk=" + Build.VERSION.SDK_INT);
    }

    private static void unregisterOurCallback(Activity a) {
        OnBackInvokedCallback cb;
        synchronized (sOurCallbacks) {
            java.lang.ref.WeakReference<OnBackInvokedCallback> ref = sOurCallbacks.remove(a);
            cb = ref == null ? null : ref.get();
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
            java.lang.ref.WeakReference<OnBackInvokedCallback> ref = sOurCallbacks.get(a);
            ours = ref == null ? null : ref.get();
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
        Class<?> c = a.getClass();
        if (CLS_BUBBLE.equals(c.getName())) return true;
        // 类名变更时按结构特征认：气泡 Activity 的类名含 Bubble。
        // 收紧：只要顶层类（排除匿名/内部类），避免误判 Telegram 内部类。
        if (c.getEnclosingClass() != null) return false;
        return c.getSimpleName().contains("Bubble");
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
     * 页面栈深度：不写死 ActionBarLayout 类名，靠结构特征找。
     *   1) 候选字段：优先 Activity 字段中类型为 ActionBarLayout 的；
     *      该类型零命中时才启用签名候选（字段类型上有「无参返回 List」
     *      的方法，JDK/Android 值类型排除），且只调名字带 stack 的方法。
     *      候选字段表按 Activity 类缓存，避免每次返回都扫反射。
     *   2) 方法：优先未混淆的 getFragmentStack()，找不到再按签名挑，
     *      解析结果（含未命中）按类缓存。
     * 13.4.6：BubbleActivity 1 个 layout；LaunchActivity 3 个（主/平板副栏）。
     */
    private static List<Integer> stackDepths(Activity a) {
        List<Integer> out = new ArrayList<>();
        // 字段扫描结果按类缓存：每次返回都做一轮反射 + 方法解析太浪费，
        // Activity 类的字段结构不会变。
        List<Field> holders = stackHolderFields(a.getClass());
        for (Field f : holders) {
            Object layout;
            try {
                layout = f.get(a);
            } catch (Throwable t) {
                continue;
            }
            if (layout == null) continue;
            Method m = resolveStackMethod(layout.getClass());
            if (m == null) continue;
            Object stack = invokeMaybe(m, layout);
            if (stack instanceof List) out.add(((List<?>) stack).size());
        }
        return out;
    }

    /** Activity 类 → 已知类型的页面栈字段（ActionBarLayout），按类缓存（含父类字段）。 */
    private static final Map<Class<?>, List<Field>> sKnownHolderFields = new ConcurrentHashMap<>();
    /** Activity 类 → 签名兜底候选字段，仅在已知类型零命中时启用。 */
    private static final Map<Class<?>, List<Field>> sSigHolderFields = new ConcurrentHashMap<>();

    /**
     * 已知类型（ActionBarLayout）命中时只用已知类型；签名候选只在已知类型
     * 零命中时才启用。否则字段类型只要有无参返回 List 的方法都会成候选，
     * 误纳的候选 List size&gt;1 会抬高 maxDepth，根页面被误判成非根。
     */
    private static List<Field> stackHolderFields(Class<?> activityClass) {
        List<Field> known = sKnownHolderFields.get(activityClass);
        if (known == null) {
            known = collectHolderFields(activityClass, true);
            sKnownHolderFields.put(activityClass, known);
            logHolderFields(activityClass, "known", known);
        }
        if (!known.isEmpty()) return known;

        List<Field> sig = sSigHolderFields.get(activityClass);
        if (sig == null) {
            sig = collectHolderFields(activityClass, false);
            sSigHolderFields.put(activityClass, sig);
            logHolderFields(activityClass, "signature-fallback", sig);
        }
        return sig;
    }

    /**
     * @param knownOnly true 只收类型为 ActionBarLayout 的字段；
     *                  false 才收「类型上有无参返回 List 方法」的兜底候选。
     */
    private static List<Field> collectHolderFields(Class<?> activityClass, boolean knownOnly) {
        List<Field> found = new ArrayList<>();
        Class<?> c = activityClass;
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                } catch (Throwable ignored) {
                }
                if (CLS_LAYOUT.equals(f.getType().getName())) {
                    found.add(f);
                    continue;
                }
                if (!knownOnly && resolveStackMethod(f.getType()) != null) {
                    found.add(f);
                }
            }
            c = c.getSuperclass();
        }
        return found;
    }

    /** 每个 Activity 类只解析一次，日志也只在首次打印。 */
    private static void logHolderFields(Class<?> activityClass, String via, List<Field> fields) {
        StringBuilder sb = new StringBuilder("stack holder fields: class=")
                .append(activityClass.getSimpleName())
                .append(" via=").append(via)
                .append(" count=").append(fields.size());
        for (Field f : fields) {
            sb.append(" ").append(f.getName())
                    .append(":").append(f.getType().getSimpleName());
        }
        // 适配结果诊断：始终输出，日志开关关时也能判 via=known/signature-fallback。
        logAlways(sb.toString());
    }

    /** 页面栈方法解析：getFragmentStack 优先，否则按签名（无参返回 List）挑一个。 */
    private static final Method NO_METHOD; // 哨兵：解析不到方法（ConcurrentHashMap 不允许 null 值）

    static {
        try {
            NO_METHOD = Object.class.getMethod("toString");
        } catch (Throwable t) {
            throw new ExceptionInInitializerError(t);
        }
    }

    private static Method resolveStackMethod(Class<?> cls) {
        Method cached = sStackMethods.get(cls);
        if (cached == NO_METHOD) return null;
        if (cached != null) return cached;

        Method found = null;
        try {
            found = cls.getMethod("getFragmentStack");
        } catch (Throwable ignored) {
        }
        if (found == null && !isJdkValueType(cls)) {
            // 只认名字里带 stack 的无参 List 方法：随便一个无参返回 List 的方法
            // 可能有副作用，不能当栈读取调。
            for (Method m : cls.getMethods()) {
                if (m.getParameterCount() != 0) continue;
                if (!List.class.isAssignableFrom(m.getReturnType())) continue;
                if (m.getDeclaringClass() == Object.class) continue;
                String n = m.getName().toLowerCase();
                if (n.contains("stack")) {
                    found = m;
                    break;
                }
            }
        }
        if (found != null) {
            try {
                found.setAccessible(true);
            } catch (Throwable ignored) {
            }
        }
        // 未命中也缓存哨兵，避免每次返回都重扫一遍方法表。
        sStackMethods.put(cls, found == null ? NO_METHOD : found);
        return found;
    }

    /**
     * 排除 JDK/Android 自带的容器与值类型：它们的无参 List 方法（如
     * CharSequence 相关）不可能是 Telegram 页面栈，否则会把普通字段误当候选。
     */
    private static boolean isJdkValueType(Class<?> cls) {
        String n = cls.getName();
        if (n.startsWith("java.") || n.startsWith("javax.")
                || n.startsWith("android.") || n.startsWith("kotlin.")) return true;
        if (cls.isPrimitive() || cls.isArray() || cls.isEnum()) return true;
        String s = cls.getSimpleName();
        return "String".equals(s) || "StringBuilder".equals(s) || "StringBuffer".equals(s);
    }

    private static Object invokeMaybe(Method m, Object target) {
        try {
            return m.invoke(target);
        } catch (Throwable t) {
            return null;
        }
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
