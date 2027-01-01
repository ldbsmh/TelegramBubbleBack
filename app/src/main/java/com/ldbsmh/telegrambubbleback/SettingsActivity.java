package com.ldbsmh.telegrambubbleback;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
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
 * <p>这是模块唯一的界面，逻辑全部在代码里构建视图，不依赖 XML 布局，
 * 保持 0 额外依赖。
 */
public class SettingsActivity extends Activity {

    /** 与 TgBubbleBackModule.PREFS_NAME / PREF_LOG 保持一致。 */
    private static final String PREFS_NAME = "tgbb";
    private static final String PREF_LOG = "log";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.app_name);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView desc = new TextView(this);
        desc.setText(R.string.settings_desc);
        root.addView(desc);

        Switch logSwitch = new Switch(this);
        logSwitch.setText(R.string.settings_log_label);
        logSwitch.setChecked(getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(PREF_LOG, false));
        logSwitch.setOnCheckedChangeListener((v, checked) ->
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit().putBoolean(PREF_LOG, checked).apply());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = pad;
        root.addView(logSwitch, lp);

        TextView hint = new TextView(this);
        hint.setText(R.string.settings_log_hint);
        root.addView(hint);

        setContentView(root);
    }
}
