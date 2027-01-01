# TgBB

极简 **LSPosed / libxposed 现代 API** 模块，只作用于 Telegram 进程。

作用只有一件事：**在气泡模式下，根页面按返回时贴边收起（`moveTaskToBack(true)`），而不是 finish 退出。**

- 非根页面：完全放行 Telegram 原生逐层返回。
- 全屏形态：放行原生退出（包括气泡展开成全屏的场景）。
- 行为默认开启、不可运行时开关；模块 App 只有一个**日志开关**（默认关，排查适配问题时才打开）。
- 无网络权限，无第三方依赖，只编译期依赖 `io.github.libxposed:api`。

---

## 1. 项目信息

| 项 | 值 |
| --- | --- |
| 模块名 / 应用名 | `TgBB`（Telegram Bubble Back 缩写） |
| 包名 / namespace | `com.ldbsmh.tgbb` |
| 入口类 | `com.ldbsmh.tgbb.TgBBModule` |
| 版本 | `0.2.0`（versionCode `9`） |
| 仓库 | https://github.com/ldbsmh/TgBB |
| minSdk / targetSdk / compileSdk | 33 / 37 / 37 |
| buildToolsVersion | `36.0.0` |
| Java 语言级别 | 17 |
| AGP / Gradle | `9.2.1` / `9.4.1` |
| libxposed api | `101.0.0`（`compileOnly`） |
| Xposed 框架版本声明 | `minApiVersion=102`、`targetApiVersion=102` |
| 静态作用域 | `staticScope=true` |

### 作用域（`app/src/main/resources/META-INF/xposed/scope.list`）

```
org.telegram.messenger.web
org.telegram.messenger
```

两条都声明为静态作用域（`module.prop` 中 `staticScope=true`），模块不会被注入到其他进程。

`java_init.list` 指向入口类；`autoHotReload=true` 允许热重载。

---

## 2. 设计依据（Telegram 13.4.6，`org.telegram.messenger.web`，classes2.dex 静态解析）

这些是对 Telegram 真实行为的前置观察，模块的接管方案依赖它们：

1. `org.telegram.ui.BubbleActivity#onBackPressed`
   - 页面栈 `size == 1` 时直接 `super.onBackPressed()` 退出；
   - 多层时走 `ActionBarLayout#F()` 逐层回退；
   - **BubbleActivity 自己没有注册预测性返回回调**。

2. `org.telegram.ui.LaunchActivity`
   - `onCreate` 末尾以 `PRIORITY_DEFAULT(0)` 向 `getOnBackInvokedDispatcher()` 注册自有回调；
     - SDK >= 34：`OnBackAnimationCallback`，包含 `started / progressed / cancelled` 滑动动画；
     - SDK 33：普通 `OnBackInvokedCallback`；
   - `onDestroy` 时注销；
   - 其回调最终仍走 `onBackPressed()` / `ActionBarLayout#F()`，根页面经 delegate **同步调用 `finish()`**。

3. 应用 manifest 中 `enableOnBackInvokedCallback=true`。
   `BubbleActivity` 为 `documentLaunchMode=intoExisting`、`resizeableActivity=true`。

4. 页面栈来源
   - Activity 字段中类型为 `org.telegram.ui.ActionBar.ActionBarLayout` 者，调**未混淆**的 `getFragmentStack()` 取堆栈大小；
   - `BubbleActivity` 有 1 个 layout；`LaunchActivity` 有 3 个（主栏 / 平板副栏等）；
   - 根页面判定：**各栈合计 <= 1 层**；找不到 layout 时保守放行原生返回。

---

## 3. 接管方式：三层互为兜底

任一层命中即不再重复处理，三层之间靠状态标记去重。

### 第 1 层：注册自己的高优先级预测性返回回调

`onCreate` 之后，以 `PRIORITY_OVERLAY(1)` 注册本模块的回调：

- `started / progressed / cancelled` 转发给 Telegram 自有回调 —— **保留滑动动画，取消时不贴边**；
- `invoked` 时判定：
  - `BubbleActivity` + 根页面 + 气泡模式 → 直接 `moveTaskToBack(true)`；
  - 其余 → 转发原生路径，并置 `handlingBack` 标记。

### 第 2 层：hook Telegram 自有回调类的 `onBackInvoked`

用**字段扫描反射**发现 Telegram 的回调类，不依赖混淆类名。

目的：如果系统没采纳 `PRIORITY_OVERLAY`、原生回调被系统直接调用，这一层仍能把 `handlingBack` 置上，让第 3 层接手。

### 第 3 层：hook `onBackPressed` 与 `Activity#finish`

- 对象：两个 Activity 的 `onBackPressed`（非预测路径 / 硬件返回），以及 `Activity#finish`（按类名过滤）；
- 条件：`handlingBack` 期间 + 气泡模式 + 根页面；
- 动作：把 `finish()` **转换为 `moveTaskToBack(true)`**，不 finish。

这样做的关键收益是：`LaunchActivity` 的浮层、抽屉、搜索等原生优先处理全部保留，**只有原生确实决定退出时才贴边**。

### 气泡模式判定

优先级从高到低：

1. `Activity#isLaunchedFromBubble()`（反射）作为主判据；
2. `BubbleActivity` 类本身；
3. `windowingMode == WINDOWING_MODE_PINNED(2)` 或 `FREEFORM(5)`。

同时，`windowingMode == FULLSCREEN(1)` 时**一律视为全屏放行**——包含气泡展开成全屏的情况。

> 注意：`0.1.1` 修正过一处判定顺序问题。气泡任务内 Activity 的 `windowingMode` 很可能就是 `PINNED`，早期版本用 FULLSCREEN 做第一分支一票否决，导致 `isLaunchedFromBubble` / `BubbleActivity` 判定永远进不去。现版本先看气泡信号，再看 windowingMode。

补充信号：小窗尺寸本身也被当作气泡证据（`isLaunchedFromBubble` 大概率 false、非 BubbleActivity、windowingMode 未知的个别机型上，气泡信号可能全无）。

---

## 4. DEX 自适应

核心思路：**不写死混淆名，运行时按特征找**。混淆每版都变的是类名 / 字段名 / 方法名；不变的是结构特征。

| 定位方式 | 本模块的用法 |
| --- | --- |
| **按类型找字段** | 页面栈持有者、Telegram 自有回调对象，都扫 Activity 字段按类型 / 接口认定，不记字段名 |
| **按签名找方法** | 页面栈深度优先用未混淆的 `getFragmentStack()`；找不到才挑「无参、返回 List 且名字带 stack」的方法，结果按类缓存 |
| **按 Manifest 锚** | 目标 Activity 类名变了，用 `PackageManager` 查该包 `LAUNCHER` 入口 Activity；气泡 Activity 则查 manifest 里类名含 `Bubble` 的 Activity |
| **按结构特征认气泡** | Activity 类名含 `Bubble` 即按气泡 Activity 处理 |

**候选范围是收紧的**（0.1.3 审阅修正）：

- 已知类型 `ActionBarLayout` 命中时**只用已知类型**，签名候选仅在已知类型**零命中**时才启用。否则任何「有无参返回 List 方法」的字段都会成候选，误纳的候选 List size>1 会抬高 `maxDepth`，根页面被判成非根，返回直接退出——把 0.1.2 已验证的行为破掉。
- 签名方法只认名字带 `stack` 的：随便一个无参返回 List 的方法可能有副作用，不能当栈读取来调。
- 真机核对：看 `stack holder fields: ... via=known count=N`，`count` 明显大于 3 就是误纳。

实际只剩三处版本敏感，且都有稳定锚点：

1. `LaunchActivity` / `BubbleActivity` 类名 —— Manifest 锚定，launcher / manifest 声明兜底；
2. `ActionBarLayout` 类名与 `getFragmentStack` —— 方法未混淆，且可按签名找；
3. 页面栈深度语义 —— 结构真变了才会失效。

因此 `13.4.6` 是**验证基线，不是只能跑这一版**。另外，`onBackPressed` 如果子类没覆写，会回落到 `Activity` 父类上挂钩（父类钩子会按 `isTargetActivity` 过滤，别的 Activity 不会进判定，且同一个父类方法只 hook 一次）；`onDestroy` / `onBackPressed` 挂钩失败只记日志，不影响整类接管。

实现上还有两点防护：

- **按类缓存**：候选字段表和方法解析结果都按 Activity 类缓存（未命中缓存哨兵），每次按键不再重复扫反射；
- **值类型排除**：`java.*` / `android.*` / `kotlin.*` / 字符串等类型不参与「按签名挑方法」，避免把普通字段误当页面栈持有者。

诊断（0.1.4）：

- `appContext unavailable: ... (manifest fallback disabled)` —— 拿不到 Context 时不再静默，只在首次提示一次（避免刷日志），说明 manifest 兜底已失效；
- `onCreate anchor missing: class=... consequence=class-not-hooked` —— `onCreate` 找不到时明确记录后果；子类没覆写时会退回 `Activity` 父类挂钩（`onCreate anchor via superclass`），`onDestroy` 同理。

---

## 5. 日志判据与日志开关

**日志默认关闭。** 开关在模块 App 里：打开 TgBB App，拨「输出日志」。
开关为关时普通判定日志不输出（`log()` 直接返回），仅加载/适配诊断行（module loaded、target activity、stack holder fields 等）始终输出，方便排查模块是否加载、适配走哪条路；为开时判定日志也写到框架日志。

开关怎么传过去：

| 侧 | 做什么 |
| --- | --- |
| 模块 App（`SettingsActivity`） | 写自己的 `SharedPreferences`：文件名 `tgbb`，键 `log`（boolean） |
| 注入进程（`TgBBModule`） | `getRemotePreferences("tgbb").getBoolean("log", false)` 读取 |

LSPosed 会把模块 App 的这份 prefs 同步给被注入的 Telegram 进程；注册了
`OnSharedPreferenceChangeListener`，所以**在模块 App 里一拨开关，Telegram 进程里立刻生效**，不用重启。
读不到（框架没 attach、模块 App 没装、prefs 不存在）一律按**关闭**处理；读取失败不缓存，
避免把「读不到」误当成「关了」并且再也不刷新。

日志走 **libxposed 框架的日志 API**（`XposedInterface.log(level, tag, msg)`，LSPosed 侧可见），不是 `android.util.Log`：

- 模块实例在构造函数里挂到静态引用上，`onModuleLoaded` 的第一条日志就能走框架；
- 极早期（框架尚未 attach，`log()` 会抛 `IllegalStateException`）或实例还没挂上时，自动回落到 `Log.i`，日志不丢；
- 级别常量用 `android.util.Log` 的数值——libxposed 没有单独定义级别常量。

tag 固定为 **`TgBB`**，每一步判定都会打日志：

```
activity / isBubble / depths / root / windowingMode / launchedFromBubble
action=moveTaskToBack | action=pass
```

另外还会打印：

- 回调注册（含 `priority=1`、`sdk`）；
- 回调转发（`action=pass(cancelled, no moveTaskToBack)` 等）；
- `finish` 转换 / 放行；
- 取消事件。

拿到日志后，可以反推实际走的是三层中的哪一层——这也是当前最重要的验证手段。

---

## 6. 当前未实证项（待真机确认）

| # | 假设 | 风险与兜底 |
| --- | --- | --- |
| 1 | `moveTaskToBack(true)` 在气泡任务上等价于「贴边收起」 | **核心假设**，无兜底，必须真机确认 |
| 2 | `PRIORITY_OVERLAY` 对普通应用回调会被系统采纳 | 有第 2/3 层兜底，日志可判别实际走哪层 |
| 3 | `windowingMode` 在气泡收起 / 展开态的实际取值 | 日志打印，用于校正判定 |
| 4 | 根页面判定在平板双栏、副栏有页面时的可靠性 | 合计 <= 1 的保守判定；副栏有页时放行原生 |

---

## 7. 构建

```sh
./gradlew assembleDebug
```

- **debug**：默认 debug keystore 签名，可直接安装验证（非正式签名）。
- **release**：`minify + shrinkResources`，未配置签名凭据，**产物为未签名 APK，不能直接安装**。
- `lint`：`abortOnError = false`、`checkReleaseBuilds = false`。

CI（`.github/workflows/build.yml`）在 `push` 到 `main`、PR、手动触发时运行：
Temurin JDK 21 → Gradle 9.4.1 → `gradle --no-daemon assembleDebug` → 上传 `TgBB-debug` artifact。

---

## 8. 目录结构

```
TgBB/
├─ .github/workflows/build.yml          # CI：assembleDebug + 上传 APK
├─ build.gradle.kts                     # 根构建脚本（仅声明插件）
├─ settings.gradle.kts                  # 仓库配置、模块 include
├─ gradle/libs.versions.toml             # 版本目录
├─ gradle.properties
├─ gradlew / gradlew.bat / gradle/wrapper/
├─ app/
│  ├─ build.gradle.kts                  # 应用配置
│  ├─ proguard-rules.pro                # 入口类 keep 规则
│  └─ src/main/
│     ├─ AndroidManifest.xml            # label/icon/description + 设置页入口
│     ├─ java/com/ldbsmh/tgbb/
│     │  ├─ TgBBModule.java     # 模块逻辑（约 1000 行）
│     │  └─ SettingsActivity.java       # 设置页：日志开关
│     ├─ res/values/strings.xml         # 文案
│     └─ resources/META-INF/xposed/
│        ├─ module.prop                 # minApi/targetApi=102, staticScope
│        ├─ java_init.list              # 入口类
│        └─ scope.list                  # Telegram 两个包名
```

### 混淆规则要点

```
-keep class com.ldbsmh.tgbb.TgBBModule { *; }
-keep,allowoptimization,allowaccessmodification,allowshrinking class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
```

入口类不能改名——LSPosed 按 `java_init.list` 里的全限定类名反射加载。

---

## 9. 版本记录

| 版本 | versionCode | 变更 |
| --- | --- | --- |
| 0.2.0 | 9 | 当前版本；包名改为 com.ldbsmh.tgbb、类名 TgBBModule、日志 tag 改为 TgBB（破坏性：不能覆盖安装旧版） |
| 0.1.7 | 8 |设置页开关不再被标题栏遮挡、日志开关监听器改弱引用、回调弱引用防泄漏、按包名装 hook、加载/适配诊断日志始终输出 |
| 0.1.6 | 7 | 新增日志开关（模块 App 设置页 + 远程偏好同步），日志默认关闭 |
| 0.1.5 | 6 | 日志改走 libxposed 框架日志 API（XposedInterface.log），早期/未 attach 时回落 Log.i |
| 0.1.4 | 5 | 诊断增强：appContext 缺失不再静默、onCreate/onDestroy 父类兜底、明确记录锚点缺失后果 |
| 0.1.3 | 4 | DEX 自适应：目标 Activity 按 Manifest launcher / bubble 声明兜底、页面栈优先已知类型（签名仅零命中时启用）、气泡 Activity 按类名特征认、挂钩目标容错 |
| 0.1.2 | 3 | 补充小窗尺寸作为气泡信号，`BUILD_TAG` 同步 |
| 0.1.1 | 2 | 修复气泡判定顺序：不再用 `windowingMode=FULLSCREEN` 一票否决气泡信号 |
| 0.1.0 | 1 | 初始版本：三层接管 + 日志判据 |

---

## 10. 已知限制

- 结构特征读取依赖 Telegram 的类结构；即使类名、字段名、方法名变化，也会按类型 / 签名 / Manifest 锚点重新定位，实在找不到时**退回原生行为**（放行），不会崩溃。
- 按 launcher / bubble 声明兜底依赖 `PackageManager` 能查到该包的 Activity 信息；查不到时只保留已知类名锚点。
- 页面栈签名候选仅在已知类型零命中时启用；若 Telegram 改了页面栈容器类名，`maxDepth` 判定可能失准，日志里 `via=signature-fallback` 可判别。
- `windowingMode` / 尺寸判定在个别 OEM 上可能取值异常，日志会打印实际值便于校正。
- 包名从 `com.ldbsmh.telegrambubbleback` 改为 `com.ldbsmh.tgbb`：**不能覆盖安装旧版**，需先卸载旧模块再装；LSPosed 里要重新勾选作用域（旧包名的记录已失效）。
- 日志 tag 从 `TgBubbleBack` 改为 `TgBB`：检索日志时用新 tag。
- 模块 App 只有日志开关，没有「关闭模块」的开关；要停用只能停用模块本身。
- 日志开关靠 LSPosed 的远程偏好同步；用非 LSPosed 框架或框架不支持远程偏好时读不到，日志恒为关闭。
- release 未签名，正式分发需要自行配置 keystore。
