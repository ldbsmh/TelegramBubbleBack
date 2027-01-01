package com.ldbsmh.telegrambubbleback;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

/**
 * 模块设置页：只有一个「日志输出」开关。
 *
 * <p>开关写入模块 App 自己的 SharedPreferences（文件名 {@code tgbb}），
 * LSPosed 会把它同步给被注入的 Telegram 进程，模块侧用
 * {@code XposedInterface.getRemotePreferences("tgbb")} 读取，
 * 于是 Telegram 内可以实时开/关日志而不用重启。
 *
 * <p>targetSdk 37 下默认 edge-to-edge：内容会画到状态栏/标题栏底下，
 * 必须自己消费 WindowInsets 给根布局加顶部避让，否则首行（开关）
 * 被标题栏盖住只露一截。insets 监听里把系统栏高度叠加到 padding 上，
 * 旋转/分屏重建时系统会重新派发，布局自动跟随。
 */
public class SettingsActivity extends Activity {

    /** 与 TgBubbleBackModule.PREFS_NAME / PREF_LOG 保持一致。 */
    private static final String PREFS_NAME = "tgbb";
    private static final String PREF_LOG = "log";

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.app_name);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        final int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        // edge-to-edge 避让：系统栏（状态栏+标题栏区域）高度叠加到上边距，
        // 底部导航栏同理。返回 insets 不消费，避免影响子视图。
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getInsets(WindowInsets.Type.systemBars()).top;
            int bottom = insets.getInsets(WindowInsets.Type.systemBars()).bottom;
            v.setPadding(pad, pad + top, pad, pad + bottom);
            return insets;
        });

        TextView desc = new TextView(this);
        desc.setText(R.string.settings_desc);
        desc.setTextSize(15);
        desc.setLineSpacing(0, 1.25f);
        root.addView(desc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // 开关行：左标签（占满剩余宽，点整行也能拨）、右开关。
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));

        TextView label = new TextView(this);
        label.setText(R.string.settings_log_label);
        label.setTextSize(17);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch logSwitch = new Switch(this);
        logSwitch.setChecked(getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(PREF_LOG, false));
        logSwitch.setOnCheckedChangeListener((v, checked) ->
                // commit 同步落盘：apply 异步写，拨完立刻杀进程/重启可能丢，
                // LSPosed 同步远程偏好也以文件为准，落盘才算数。
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit().putBoolean(PREF_LOG, checked).commit());
        row.addView(logSwitch, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // 点标签/行空白处等价拨开关，触摸目标够大。
        View.OnClickListener toggle = v -> logSwitch.setChecked(!logSwitch.isChecked());
        label.setOnClickListener(toggle);
        row.setOnClickListener(toggle);

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(16);
        root.addView(row, rowLp);

        TextView hint = new TextView(this);
        hint.setText(R.string.settings_log_hint);
        hint.setTextSize(13);
        hint.setLineSpacing(0, 1.25f);
        hint.setAlpha(0.65f);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = dp(8);
        root.addView(hint, hintLp);

        setContentView(root);
        // 首次布局前主动请求一次 insets，避免首帧仍被标题栏盖住。
        root.requestApplyInsets();
    }
}
