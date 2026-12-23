// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Clean, airy Android Material Design 3 (Material You) home & multi-distro manager.
 * One-tap mirror download & full desktop installation for Ubuntu (GNOME), Debian (GNOME),
 * Fedora (GNOME), Kali (XFCE4), and Alpine (XFCE4).
 */
public final class HomeActivity extends Activity {
    private SharedPreferences prefs;
    private String selectedMirror;

    private LinearLayout mirrorRow;
    private TextView probeBadge;
    private LinearLayout installedSection;
    private LinearLayout catalogContainer;
    private String lastProbeRaw = "检测中...";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(UbuntuRuntime.PREFS, MODE_PRIVATE);
        selectedMirror = prefs.getString(UbuntuRuntime.PREF_MIRROR, DistroCatalog.MIRROR_TUNA);

        buildLayout();
        setupEdgeToEdge();
        runHardwareProbe();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 100);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshCards();
    }

    private void setupEdgeToEdge() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            boolean night = (getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                    == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(night ? 0 : mask, mask);
            }
        }
    }

    private void buildLayout() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(getColor(R.color.md_surface));
        scroll.setFillViewport(true);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(24), dp(24), dp(24), dp(36));
        scroll.addView(page);

        if (Build.VERSION.SDK_INT >= 30) {
            page.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(dp(24) + sys.left, dp(20) + sys.top, dp(24) + sys.right, dp(32) + sys.bottom);
                return insets;
            });
        }

        // Top App Bar (MD3 Large Title + Runtime Status Pill)
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        topBar.addView(titleCol, tlp);

        TextView title = new TextView(this);
        title.setText("uDroid");
        title.setTextColor(getColor(R.color.md_on_surface));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        titleCol.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("ARM64 原生 Linux 完整桌面 · 免 Root / 免虚拟机");
        subtitle.setTextColor(getColor(R.color.md_on_surface_variant));
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        subtitle.setPadding(0, dp(2), 0, 0);
        titleCol.addView(subtitle);

        probeBadge = new TextView(this);
        probeBadge.setText("● 检测运行时...");
        probeBadge.setTextColor(getColor(R.color.md_on_surface_variant));
        probeBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        probeBadge.setPadding(dp(14), dp(8), dp(14), dp(8));
        probeBadge.setBackground(pillRipple(getColor(R.color.md_surface_container_high), 0, dp(20)));
        probeBadge.setOnClickListener(v -> showProbeDialog());
        topBar.addView(probeBadge);

        page.addView(topBar);

        // Mirror Filter Chips row
        LinearLayout mirrorBar = new LinearLayout(this);
        mirrorBar.setOrientation(LinearLayout.HORIZONTAL);
        mirrorBar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(18);
        mlp.bottomMargin = dp(20);
        mirrorBar.setLayoutParams(mlp);

        TextView mLabel = new TextView(this);
        mLabel.setText("下载镜像源");
        mLabel.setTextColor(getColor(R.color.md_on_surface_variant));
        mLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        mLabel.setPadding(0, 0, dp(12), 0);
        mirrorBar.addView(mLabel);

        mirrorRow = new LinearLayout(this);
        mirrorRow.setOrientation(LinearLayout.HORIZONTAL);
        mirrorBar.addView(mirrorRow);
        page.addView(mirrorBar);

        // Installed Distros section
        installedSection = new LinearLayout(this);
        installedSection.setOrientation(LinearLayout.VERTICAL);
        page.addView(installedSection);

        // Available Distros Catalog section
        TextView catHeader = sectionTitle("一键下载 Linux 完整桌面");
        page.addView(catHeader);

        catalogContainer = new LinearLayout(this);
        catalogContainer.setOrientation(LinearLayout.VERTICAL);
        page.addView(catalogContainer);

        setContentView(scroll);
        renderMirrorChips();
        refreshCards();
    }

    private void renderMirrorChips() {
        mirrorRow.removeAllViews();
        String[][] mirrors = new String[][] {
                { DistroCatalog.MIRROR_TUNA, "清华 TUNA" },
                { DistroCatalog.MIRROR_USTC, "中科大 USTC" },
                { DistroCatalog.MIRROR_OFFICIAL, "官方源" }
        };
        for (String[] m : mirrors) {
            boolean sel = m[0].equals(selectedMirror);
            TextView chip = new TextView(this);
            chip.setText(sel ? ("✓ " + m[1]) : m[1]);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            chip.setTextColor(sel ? getColor(R.color.md_on_secondary_container) : getColor(R.color.md_on_surface_variant));
            chip.setPadding(dp(14), dp(8), dp(14), dp(8));
            chip.setBackground(pillRipple(
                    sel ? getColor(R.color.md_secondary_container) : Color.TRANSPARENT,
                    sel ? 0 : getColor(R.color.md_outline_variant),
                    dp(16)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(8);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                selectedMirror = m[0];
                prefs.edit().putString(UbuntuRuntime.PREF_MIRROR, selectedMirror).apply();
                renderMirrorChips();
            });
            mirrorRow.addView(chip);
        }
    }

    private void refreshCards() {
        installedSection.removeAllViews();
        catalogContainer.removeAllViews();

        List<DistroCatalog.Distro> installed = new ArrayList<>();
        List<DistroCatalog.Distro> available = new ArrayList<>();
        for (DistroCatalog.Distro d : DistroCatalog.ALL) {
            if (UbuntuRuntime.isInstalled(this, d.id)) installed.add(d);
            else available.add(d);
        }

        boolean twoCols = getResources().getConfiguration().screenWidthDp >= 720;

        if (!installed.isEmpty()) {
            installedSection.addView(sectionTitle("已安装系统"));
            populateGrid(installedSection, installed, true, twoCols);
        }

        if (!available.isEmpty()) {
            populateGrid(catalogContainer, available, false, twoCols);
        } else {
            TextView done = new TextView(this);
            done.setText("全部发行版均已安装。");
            done.setTextColor(getColor(R.color.md_on_surface_variant));
            done.setPadding(dp(4), dp(8), dp(4), dp(8));
            catalogContainer.addView(done);
        }
    }

    private void populateGrid(LinearLayout parent, List<DistroCatalog.Distro> items, boolean isInstalled, boolean twoCols) {
        if (!twoCols) {
            for (DistroCatalog.Distro d : items) {
                parent.addView(buildDistroCard(d, isInstalled));
            }
            return;
        }
        for (int i = 0; i < items.size(); i += 2) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            row.setLayoutParams(rlp);

            View left = buildDistroCard(items.get(i), isInstalled);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            llp.rightMargin = dp(7);
            llp.bottomMargin = dp(14);
            row.addView(left, llp);

            if (i + 1 < items.size()) {
                View right = buildDistroCard(items.get(i + 1), isInstalled);
                LinearLayout.LayoutParams rclp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                rclp.leftMargin = dp(7);
                rclp.bottomMargin = dp(14);
                row.addView(right, rclp);
            } else {
                View spacer = new View(this);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, 1, 1f);
                slp.leftMargin = dp(7);
                row.addView(spacer, slp);
            }
            parent.addView(row);
        }
    }

    private View buildDistroCard(DistroCatalog.Distro d, boolean isInstalled) {
        boolean runningNow = d.id.equals(UbuntuRuntime.activeDistroId());

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(getColor(isInstalled ? R.color.md_surface_container_high : R.color.md_surface_container));
        bg.setCornerRadius(dp(24));
        if (runningNow) {
            bg.setStroke(dp(2), getColor(R.color.md_ok));
        }
        card.setBackground(bg);

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = dp(14);
        card.setLayoutParams(cardLp);

        // Header row: Emblem + Title/Version + Badge
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView emblem = new TextView(this);
        emblem.setText(d.emblem);
        emblem.setTextColor(Color.WHITE);
        emblem.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        emblem.setTypeface(Typeface.DEFAULT_BOLD);
        emblem.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(d.brandColor);
        emblem.setBackground(circle);
        head.addView(emblem, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout meta = new LinearLayout(this);
        meta.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        metaLp.leftMargin = dp(14);
        head.addView(meta, metaLp);

        TextView nameTv = new TextView(this);
        nameTv.setText(d.name);
        nameTv.setTextColor(getColor(R.color.md_on_surface));
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        nameTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        meta.addView(nameTv);

        TextView verTv = new TextView(this);
        verTv.setText(d.version + " · " + d.desktopLabel);
        verTv.setTextColor(getColor(R.color.md_on_surface_variant));
        verTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        verTv.setPadding(0, dp(2), 0, 0);
        meta.addView(verTv);

        TextView badge = new TextView(this);
        badge.setText(runningNow ? "运行中" : d.badge);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        badge.setTextColor(runningNow ? getColor(R.color.md_ok) : getColor(R.color.md_on_primary_container));
        badge.setPadding(dp(10), dp(4), dp(10), dp(4));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(runningNow ? getColor(R.color.md_ok_container) : getColor(R.color.md_primary_container));
        badgeBg.setCornerRadius(dp(12));
        badge.setBackground(badgeBg);
        head.addView(badge);

        card.addView(head);

        // Description
        TextView desc = new TextView(this);
        desc.setText(d.description);
        desc.setTextColor(getColor(R.color.md_on_surface_variant));
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        desc.setLineSpacing(dp(2), 1.0f);
        desc.setPadding(0, dp(12), 0, dp(16));
        card.addView(desc);

        // Action row (MD3 Pill Buttons)
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);

        if (isInstalled) {
            Button launchBtn = mdButton(runningNow ? "回到桌面" : "启动桌面",
                    getColor(R.color.md_primary), getColor(R.color.md_on_primary), 0);
            launchBtn.setOnClickListener(v -> launchDistro(d.id));
            LinearLayout.LayoutParams lbp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(42));
            lbp.rightMargin = dp(10);
            actions.addView(launchBtn, lbp);

            Button manageBtn = mdButton("管理",
                    Color.TRANSPARENT, getColor(R.color.md_primary), getColor(R.color.md_outline));
            manageBtn.setOnClickListener(v -> showManageDialog(d));
            actions.addView(manageBtn, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)));
        } else {
            Button installBtn = mdButton("一键安装 · " + d.desktopLabel,
                    getColor(R.color.md_primary_container), getColor(R.color.md_on_primary_container), 0);
            installBtn.setOnClickListener(v -> startInstallWithDialog(d));
            actions.addView(installBtn, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)));
        }

        card.addView(actions);
        return card;
    }

    private void launchDistro(String distroId) {
        Intent i = new Intent(this, MainActivity.class);
        i.putExtra(MainActivity.EXTRA_DISTRO_ID, distroId);
        startActivity(i);
    }

    private void showManageDialog(DistroCatalog.Distro d) {
        String currentDe = UbuntuRuntime.preferredDesktop(this, d.id);
        List<String> labels = new ArrayList<>();
        labels.add("启动桌面");
        if (UbuntuRuntime.hasGnome(this, d.id) && UbuntuRuntime.hasXfce(this, d.id)) {
            labels.add("切换默认桌面（当前：" + ("gnome".equals(currentDe) ? "GNOME" : "XFCE4") + "）");
        }
        labels.add("修复 / 重新安装依赖");
        labels.add("卸载此发行版");

        new AlertDialog.Builder(this)
                .setTitle(d.name)
                .setItems(labels.toArray(new String[0]), (dlg, which) -> {
                    String picked = labels.get(which);
                    if (picked.startsWith("启动")) {
                        launchDistro(d.id);
                    } else if (picked.startsWith("切换")) {
                        String next = "gnome".equals(currentDe) ? "xfce" : "gnome";
                        UbuntuRuntime.setPreferredDesktop(this, d.id, next);
                        Toast.makeText(this, "已切换为 " + ("gnome".equals(next) ? "GNOME" : "XFCE4"), Toast.LENGTH_SHORT).show();
                        refreshCards();
                    } else if (picked.startsWith("修复")) {
                        startInstallWithDialog(d);
                    } else if (picked.startsWith("卸载")) {
                        new AlertDialog.Builder(this)
                                .setTitle("确认卸载 " + d.name + "？")
                                .setMessage("将删除该发行版根目录下的全部系统与个人文件。")
                                .setPositiveButton("卸载", (dd, w) -> {
                                    UbuntuRuntime.deleteDistro(this, d.id);
                                    refreshCards();
                                    Toast.makeText(this, "已卸载 " + d.name, Toast.LENGTH_SHORT).show();
                                })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void startInstallWithDialog(DistroCatalog.Distro distro) {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(20), dp(24), dp(12));

        TextView phaseTv = new TextView(this);
        phaseTv.setText("准备从 " + DistroCatalog.mirrorDisplayName(selectedMirror) + " 下载...");
        phaseTv.setTextColor(getColor(R.color.md_on_surface));
        phaseTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        box.addView(phaseTv);

        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setProgress(0);
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(8));
        pblp.topMargin = dp(14);
        pblp.bottomMargin = dp(12);
        box.addView(pb, pblp);

        TextView toggleLog = new TextView(this);
        toggleLog.setText("展开详细终端日志 ▾");
        toggleLog.setTextColor(getColor(R.color.md_primary));
        toggleLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        toggleLog.setPadding(0, dp(4), 0, dp(8));
        box.addView(toggleLog);

        ScrollView logScroll = new ScrollView(this);
        logScroll.setVisibility(View.GONE);
        GradientDrawable logBg = new GradientDrawable();
        logBg.setColor(0xFF100E12);
        logBg.setCornerRadius(dp(12));
        logScroll.setBackground(logBg);
        TextView logTv = new TextView(this);
        logTv.setTextColor(0xFF8BE9A8);
        logTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        logTv.setTypeface(Typeface.MONOSPACE);
        logTv.setPadding(dp(10), dp(10), dp(10), dp(10));
        logScroll.addView(logTv);
        box.addView(logScroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(190)));

        toggleLog.setOnClickListener(v -> {
            boolean show = logScroll.getVisibility() != View.VISIBLE;
            logScroll.setVisibility(show ? View.VISIBLE : View.GONE);
            toggleLog.setText(show ? "收起详细终端日志 ▴" : "展开详细终端日志 ▾");
        });

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("安装 " + distro.name)
                .setView(box)
                .setCancelable(false)
                .setPositiveButton("立即启动桌面", null)
                .setNegativeButton("关闭", null)
                .create();
        dialog.show();
        Button okBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        Button closeBtn = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        okBtn.setVisibility(View.GONE);
        closeBtn.setEnabled(false);

        final StringBuilder logBuf = new StringBuilder();
        BackgroundService.start(this, "正在安装 " + distro.name);
        new Thread(() -> UbuntuInstaller.install(this, distro, selectedMirror, new UbuntuInstaller.Callback() {
            @Override
            public void onPhase(String title, int percent) {
                runOnUiThread(() -> {
                    phaseTv.setText(title);
                    pb.setProgress(percent);
                });
            }

            @Override
            public void onLog(String line) {
                runOnUiThread(() -> {
                    if (logBuf.length() > 20000) logBuf.delete(0, 6000);
                    logBuf.append(line).append('\n');
                    logTv.setText(logBuf.toString());
                    if (logScroll.getVisibility() == View.VISIBLE) {
                        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
                    }
                });
            }

            @Override
            public void onDone() {
                runOnUiThread(() -> {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    if (UbuntuRuntime.activeDistroId() == null) BackgroundService.stop();
                    phaseTv.setText(distro.name + " 安装成功！");
                    pb.setProgress(100);
                    closeBtn.setEnabled(true);
                    okBtn.setVisibility(View.VISIBLE);
                    okBtn.setOnClickListener(v -> {
                        dialog.dismiss();
                        launchDistro(distro.id);
                    });
                    refreshCards();
                });
            }

            @Override
            public void onError(String message) {
                runOnUiThread(() -> {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    if (UbuntuRuntime.activeDistroId() == null) BackgroundService.stop();
                    phaseTv.setText("安装失败：" + message);
                    phaseTv.setTextColor(getColor(R.color.md_error));
                    logScroll.setVisibility(View.VISIBLE);
                    closeBtn.setEnabled(true);
                    refreshCards();
                });
            }
        }), "udroid-install-" + distro.id).start();
    }

    private void runHardwareProbe() {
        new Thread(() -> {
            String raw = UbuntuRuntime.probe(this);
            lastProbeRaw = raw;
            boolean ok = raw.contains("LIKELY VIABLE") && raw.contains("RESULT    OK");
            runOnUiThread(() -> {
                probeBadge.setText(ok ? "● ARM64 用户态内核就绪" : "● 运行时受限");
                probeBadge.setTextColor(ok ? getColor(R.color.md_ok) : getColor(R.color.md_warn));
                probeBadge.setBackground(pillRipple(
                        ok ? getColor(R.color.md_ok_container) : getColor(R.color.md_surface_container_high),
                        0, dp(20)));
            });
        }, "udroid-probe").start();
    }

    private void showProbeDialog() {
        new AlertDialog.Builder(this)
                .setTitle("用户态内核自检 (chroot-ng --probe)")
                .setMessage(lastProbeRaw.trim())
                .setPositiveButton("确定", null)
                .show();
    }

    private TextView sectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(getColor(R.color.md_on_surface));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setPadding(dp(4), dp(8), dp(4), dp(12));
        return tv;
    }

    private Button mdButton(String text, int fillColor, int textColor, int strokeColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(textColor);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setPadding(dp(20), 0, dp(20), 0);
        b.setBackground(pillRipple(fillColor, strokeColor, dp(21)));
        b.setGravity(Gravity.CENTER);
        return b;
    }

    private RippleDrawable pillRipple(int fillColor, int strokeColor, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fillColor);
        shape.setCornerRadius(radius);
        if (strokeColor != 0) shape.setStroke(dp(1), strokeColor);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(radius);
        return new RippleDrawable(ColorStateList.valueOf(0x28888888), shape, mask);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
