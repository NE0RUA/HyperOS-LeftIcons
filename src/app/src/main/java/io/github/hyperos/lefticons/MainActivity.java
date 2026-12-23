package io.github.hyperos.lefticons;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * Settings UI for configuring which status bar icons move to the left side
 * and syncing preferences to LSPosed RemotePreferences.
 */
public class MainActivity extends Activity {

    private SharedPreferences localPrefs;
    private volatile SharedPreferences remotePrefs;
    private TextView statusBadge;
    private final List<Switch> slotSwitches = new ArrayList<Switch>();

    private boolean isDarkTheme() {
        int mask = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mask == Configuration.UI_MODE_NIGHT_YES;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private GradientDrawable cardBg(int fillColor, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(16));
        d.setStroke(dp(1), strokeColor);
        return d;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        localPrefs = getSharedPreferences(Prefs.PREFS_NAME, Context.MODE_PRIVATE);
        Prefs.ensureDefaults(localPrefs);

        final boolean dark = isDarkTheme();
        final int bgColor = dark ? Color.parseColor("#0F1115") : Color.parseColor("#F5F7FA");
        final int cardColor = dark ? Color.parseColor("#181C24") : Color.WHITE;
        final int strokeColor = dark ? Color.parseColor("#2A303C") : Color.parseColor("#E2E8F0");
        final int textPrimary = dark ? Color.parseColor("#F1F5F9") : Color.parseColor("#0F172A");
        final int textSecondary = dark ? Color.parseColor("#94A3B8") : Color.parseColor("#64748B");
        final int dividerColor = dark ? Color.parseColor("#252B36") : Color.parseColor("#EEF2F6");

        ScrollView scrollView = new ScrollView(this);
        scrollView.setBackgroundColor(bgColor);
        scrollView.setClipToPadding(false);

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        final int basePad = dp(16);
        root.setPadding(basePad, basePad, basePad, basePad);
        scrollView.addView(root);

        scrollView.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets sys = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            root.setPadding(
                    basePad + sys.left,
                    basePad + sys.top,
                    basePad + sys.right,
                    basePad + sys.bottom
            );
            return insets;
        });

        // Header card
        LinearLayout headerCard = new LinearLayout(this);
        headerCard.setOrientation(LinearLayout.VERTICAL);
        headerCard.setBackground(cardBg(cardColor, strokeColor));
        headerCard.setPadding(dp(16), dp(16), dp(16), dp(16));

        TextView titleView = new TextView(this);
        titleView.setText("状态栏图标左移 v1.0.14（HyperOS 4 专版）");
        titleView.setTextColor(textPrimary);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        headerCard.addView(titleView);

        TextView subView = new TextView(this);
        subView.setText("光学统一间距 · 原生多图标并排 · 超级岛避让 · 零负担热路径");
        subView.setTextColor(textSecondary);
        subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subView.setPadding(0, dp(4), 0, dp(10));
        headerCard.addView(subView);

        statusBadge = new TextView(this);
        statusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusBadge.setPadding(dp(10), dp(6), dp(10), dp(6));
        updateStatusBadge(false, dark);
        headerCard.addView(statusBadge);

        root.addView(headerCard);

        // Spacer + Master enable card
        View sp1 = new View(this);
        root.addView(sp1, new LinearLayout.LayoutParams(1, dp(12)));

        LinearLayout masterCard = new LinearLayout(this);
        masterCard.setOrientation(LinearLayout.VERTICAL);
        masterCard.setBackground(cardBg(cardColor, strokeColor));
        masterCard.setPadding(dp(16), dp(4), dp(16), dp(4));

        boolean masterEnabled = Prefs.readEnabled(localPrefs);
        Switch masterSwitch = addSwitchRow(
                masterCard,
                "启用左侧系统图标",
                "总开关（关闭后全部恢复系统右侧显示）",
                masterEnabled,
                textPrimary,
                textSecondary,
                checked -> {
                    saveBoolean(Prefs.KEY_ENABLED, checked);
                    for (Switch s : slotSwitches) {
                        s.setEnabled(checked);
                    }
                }
        );
        root.addView(masterCard);

        // Debug logging card
        View spDbg = new View(this);
        root.addView(spDbg, new LinearLayout.LayoutParams(1, dp(12)));

        LinearLayout debugCard = new LinearLayout(this);
        debugCard.setOrientation(LinearLayout.VERTICAL);
        debugCard.setBackground(cardBg(cardColor, strokeColor));
        debugCard.setPadding(dp(16), dp(4), dp(16), dp(4));
        addSwitchRow(
                debugCard,
                "超级岛优先隐藏大 5G",
                "右侧超级岛触及信号条时优先隐藏大 5G/4G，保留信号指示器（默认开启）",
                Prefs.readIslandHideBig5g(localPrefs),
                textPrimary,
                textSecondary,
                checked -> saveBoolean(Prefs.KEY_ISLAND_HIDE_BIG5G, checked)
        );
        addSwitchRow(
                debugCard,
                "热点超级岛显示时隐藏热点图标",
                "检测到个人热点超级岛显示时自动隐藏 hotspot 图标，超级岛消失后恢复（默认开启）",
                Prefs.readHotspotHideOnIsland(localPrefs),
                textPrimary,
                textSecondary,
                checked -> saveBoolean(Prefs.KEY_HOTSPOT_HIDE_ON_ISLAND, checked)
        );
        addSwitchRow(
                debugCard,
                "禁用实验性几何 Hook（诊断用）",
                "仅关闭超级岛宽度镜像与位移修正；动画接线始终保留。默认关闭，排查问题时才切换",
                Prefs.readNative(localPrefs),
                textPrimary,
                textSecondary,
                checked -> saveBoolean(Prefs.KEY_NATIVE, checked)
        );
        addSwitchRow(
                debugCard,
                "输出调试日志",
                "排查问题时开启；默认关闭以保持最低 SystemUI 负载（标签 HyperOSLeftIcons）",
                Prefs.readDebug(localPrefs),
                textPrimary,
                textSecondary,
                checked -> saveBoolean(Prefs.KEY_DEBUG, checked)
        );
        root.addView(debugCard);

        // Slots selection card
        View sp2 = new View(this);
        root.addView(sp2, new LinearLayout.LayoutParams(1, dp(12)));

        LinearLayout slotsCard = new LinearLayout(this);
        slotsCard.setOrientation(LinearLayout.VERTICAL);
        slotsCard.setBackground(cardBg(cardColor, strokeColor));
        slotsCard.setPadding(dp(16), dp(12), dp(16), dp(4));

        TextView sectionLabel = new TextView(this);
        sectionLabel.setText("选择移动到状态栏左侧的图标");
        sectionLabel.setTextColor(textSecondary);
        sectionLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sectionLabel.setTypeface(Typeface.DEFAULT_BOLD);
        sectionLabel.setPadding(0, 0, 0, dp(4));
        slotsCard.addView(sectionLabel);

        slotSwitches.clear();
        for (int i = 0; i < Prefs.SLOTS.length; i++) {
            final Prefs.SlotItem item = Prefs.SLOTS[i];
            if (i > 0) {
                View divider = new View(this);
                divider.setBackgroundColor(dividerColor);
                slotsCard.addView(divider, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 1));
            }
            boolean checked = localPrefs.getBoolean(item.prefKey(), item.defaultEnabled);
            Switch sw = addSwitchRow(
                    slotsCard,
                    item.title,
                    item.summary,
                    checked,
                    textPrimary,
                    textSecondary,
                    isChecked -> saveBoolean(item.prefKey(), isChecked)
            );
            sw.setEnabled(masterSwitch.isChecked());
            slotSwitches.add(sw);
        }
        root.addView(slotsCard);

        // Tips card
        View sp3 = new View(this);
        root.addView(sp3, new LinearLayout.LayoutParams(1, dp(12)));

        LinearLayout tipsCard = new LinearLayout(this);
        tipsCard.setOrientation(LinearLayout.VERTICAL);
        tipsCard.setBackground(cardBg(cardColor, strokeColor));
        tipsCard.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView tipsTitle = new TextView(this);
        tipsTitle.setText("使用与共存说明");
        tipsTitle.setTextColor(textPrimary);
        tipsTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tipsTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tipsTitle.setPadding(0, 0, 0, dp(6));
        tipsCard.addView(tipsTitle);

        TextView tipsBody = new TextView(this);
        tipsBody.setText(
                "1. 在 LSPosed 管理器中启用本模块，作用域仅需勾选「系统界面 (com.android.systemui)」。\n"
                        + "2. 本模块使用独立包名 (io.github.hyperos.lefticons)，可与 Pengeek 共存；请先在 Pengeek 内关闭「系统图标移到左侧显示」及相关左移图标勾选。\n"
                        + "3. 默认已开启「声音情景」「GPS」「勿扰模式」「个人热点」「漫游（R）」，多图标同时触发时将紧邻时钟横向并排显示。\n"
                        + "4. 修改任意开关后，请在 LSPosed 内重启「系统界面」即可生效。"
        );
        tipsBody.setTextColor(textSecondary);
        tipsBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tipsBody.setLineSpacing(dp(2), 1.0f);
        tipsCard.addView(tipsBody);
        root.addView(tipsCard);

        setContentView(scrollView);

        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override
            public void onServiceBind(XposedService service) {
                try {
                    SharedPreferences rp = service.getRemotePreferences(Prefs.PREFS_NAME);
                    remotePrefs = rp;
                    syncLocalToRemote(rp);
                    runOnUiThread(() -> updateStatusBadge(true, dark));
                } catch (Throwable ignored) {
                }
            }

            @Override
            public void onServiceDied(XposedService service) {
                remotePrefs = null;
                runOnUiThread(() -> updateStatusBadge(false, dark));
            }
        });
    }

    private interface OnToggle {
        void onChanged(boolean checked);
    }

    private Switch addSwitchRow(
            LinearLayout parent,
            String title,
            String summary,
            boolean checked,
            int textPrimary,
            int textSecondary,
            final OnToggle onToggle
    ) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        textLp.setMarginEnd(dp(12));

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextColor(textPrimary);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        textCol.addView(tvTitle);

        TextView tvSummary = new TextView(this);
        tvSummary.setText(summary);
        tvSummary.setTextColor(textSecondary);
        tvSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvSummary.setPadding(0, dp(2), 0, 0);
        textCol.addView(tvSummary);

        row.addView(textCol, textLp);

        final Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((btn, isChecked) -> onToggle.onChanged(isChecked));
        row.addView(sw);

        row.setOnClickListener(v -> {
            if (sw.isEnabled()) {
                sw.toggle();
            }
        });

        parent.addView(row);
        return sw;
    }

    private void saveBoolean(String key, boolean value) {
        localPrefs.edit().putBoolean(key, value).apply();
        SharedPreferences rp = remotePrefs;
        if (rp != null) {
            rp.edit().putBoolean(key, value).apply();
        }
    }

    private void syncLocalToRemote(SharedPreferences rp) {
        if (rp == null) return;
        SharedPreferences.Editor ed = rp.edit();
        ed.putBoolean(Prefs.KEY_ENABLED, Prefs.readEnabled(localPrefs));
        ed.putBoolean(Prefs.KEY_DEBUG, Prefs.readDebug(localPrefs));
        ed.putBoolean(Prefs.KEY_NATIVE, Prefs.readNative(localPrefs));
        ed.putBoolean(Prefs.KEY_ISLAND_HIDE_BIG5G, Prefs.readIslandHideBig5g(localPrefs));
        for (Prefs.SlotItem item : Prefs.SLOTS) {
            ed.putBoolean(item.prefKey(), localPrefs.getBoolean(item.prefKey(), item.defaultEnabled));
        }
        ed.apply();
    }

    private void updateStatusBadge(boolean active, boolean dark) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        if (active) {
            bg.setColor(dark ? Color.parseColor("#133024") : Color.parseColor("#DCFCE7"));
            statusBadge.setTextColor(dark ? Color.parseColor("#4ADE80") : Color.parseColor("#166534"));
            statusBadge.setText("● LSPosed 服务已连接（配置实时同步，默认配置已激活）");
        } else {
            bg.setColor(dark ? Color.parseColor("#2E2312") : Color.parseColor("#FEF3C7"));
            statusBadge.setTextColor(dark ? Color.parseColor("#FBBF24") : Color.parseColor("#92400E"));
            statusBadge.setText("○ 未连接到 LSPosed 服务：请在 LSPosed 勾选本模块并包含「系统界面」");
        }
        statusBadge.setBackground(bg);
    }
}
