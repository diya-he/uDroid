// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.app.Activity;
import android.graphics.Insets;
import android.os.Build;
import android.view.DisplayCutout;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

/**
 * Sticky edge-to-edge fullscreen helper modeled on iDroid's ImmersiveMode.
 */
final class ImmersiveMode {
    private static final long REHIDE_DELAY_MS = 1800L;

    static ImmersiveMode attach(Activity activity, View content, boolean padSafeArea) {
        ImmersiveMode mode = new ImmersiveMode(activity, content, padSafeArea);
        mode.install();
        mode.apply();
        return mode;
    }

    private final Activity activity;
    private final View decor;
    private final View content;
    private final boolean padSafeArea;
    private final int baseL, baseT, baseR, baseB;
    private final Runnable rehide = this::apply;

    private ImmersiveMode(Activity activity, View content, boolean padSafeArea) {
        this.activity = activity;
        this.decor = activity.getWindow().getDecorView();
        this.content = content;
        this.padSafeArea = padSafeArea;
        this.baseL = content.getPaddingLeft();
        this.baseT = content.getPaddingTop();
        this.baseR = content.getPaddingRight();
        this.baseB = content.getPaddingBottom();
    }

    private void install() {
        if (Build.VERSION.SDK_INT >= 30) {
            decor.setOnApplyWindowInsetsListener((v, insets) -> {
                boolean barsVisible = insets.isVisible(WindowInsets.Type.statusBars())
                        || insets.isVisible(WindowInsets.Type.navigationBars());
                if (activity.hasWindowFocus() && !activity.isInMultiWindowMode()
                        && !insets.isVisible(WindowInsets.Type.ime()) && barsVisible) {
                    v.removeCallbacks(rehide);
                    v.postDelayed(rehide, REHIDE_DELAY_MS);
                } else {
                    v.removeCallbacks(rehide);
                }
                return v.onApplyWindowInsets(insets);
            });
        }
        if (padSafeArea) {
            content.setOnApplyWindowInsetsListener((v, insets) -> {
                int l, t, r, b;
                if (Build.VERSION.SDK_INT >= 30) {
                    Insets nav = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars());
                    Insets cut = insets.getInsets(WindowInsets.Type.displayCutout());
                    l = Math.max(nav.left, cut.left);
                    t = cut.top;
                    r = Math.max(nav.right, cut.right);
                    b = Math.max(nav.bottom, cut.bottom);
                } else {
                    l = insets.getStableInsetLeft();
                    t = insets.getStableInsetTop();
                    r = insets.getStableInsetRight();
                    b = insets.getStableInsetBottom();
                    if (Build.VERSION.SDK_INT >= 28) {
                        DisplayCutout cut = insets.getDisplayCutout();
                        if (cut != null) {
                            l = Math.max(l, cut.getSafeInsetLeft());
                            t = Math.max(t, cut.getSafeInsetTop());
                            r = Math.max(r, cut.getSafeInsetRight());
                            b = Math.max(b, cut.getSafeInsetBottom());
                        }
                    }
                }
                v.setPadding(baseL + l, baseT + t, baseR + r, baseB + b);
                return insets;
            });
            content.requestApplyInsets();
        }
    }

    @SuppressWarnings("deprecation")
    void apply() {
        if (activity.isFinishing()) return;
        Window window = activity.getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController c = window.getInsetsController();
            if (c != null) {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(WindowInsets.Type.systemBars());
            }
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                    ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(lp);
        }
    }

    void cancel() {
        decor.removeCallbacks(rehide);
    }
}
