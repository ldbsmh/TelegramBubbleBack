-dontwarn io.github.libxposed.annotation.**

# 入口类不能混淆改名：LSPosed 按 java_init.list 里的全限定类名反射加载。
-keep class com.ldbsmh.telegrambubbleback.TgBubbleBackModule { *; }
-keep,allowoptimization,allowaccessmodification,allowshrinking class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}

# 设置页：Manifest 里按类名声明，Activity 类名也不该被改。
-keep class com.ldbsmh.telegrambubbleback.SettingsActivity { *; }
