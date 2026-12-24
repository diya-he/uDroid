// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.SparseArray;
import android.util.SparseIntArray;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Notch-style pull-down desktop control bar modeled directly on iDroid's MacControls.
 * Gives one-tap access to Trackpad/Touch toggle, soft IME keyboard (with CJK text support),
 * sticky Ctrl/Alt/Super and momentary Shift, Esc/Tab/Arrows, resolution presets, audio,
 * terminal launcher, and power/diagnostics menu.
 */
final class DesktopControls extends FrameLayout {
    interface Host {
        boolean onKeyCode(int code, boolean down, boolean canceled);
        void onKeySym(int keySym, boolean down);
        void onCommitText(String text);
        void onToggleTrackpad();
        boolean isTrackpadMode();
        void onPasteClipboard();
        void onPickResolution();
        void onTogglePerformance();
        void onToggleAudio();
        boolean isAudioMuted();
        void onOpenTerminal();
        void onOpenMenu();
        void onEndSession();
    }

    private final Host host;
    private final InputSink inputSink;
    private final View topHandle;
    private final HorizontalScrollView keyBar;
    private final TextView modeChip;
    private final TextView keyboardChip;
    private final TextView audioChip;
    private final SparseArray<TextView> latched = new SparseArray<>();
    // Remember what was actually sent, even if modifiers change before key-up.
    private final SparseIntArray heldCodes = new SparseIntArray();
    private final SparseIntArray heldSyms = new SparseIntArray();
    private final TextView shiftChip;
    private boolean barOpen;
    private boolean keyboardOpen;

    DesktopControls(Context context, Host host) {
        super(context);
        this.host = host;

        inputSink = new InputSink(context);
        addView(inputSink, new LayoutParams(1, 1, Gravity.TOP | Gravity.START));

        // Minimal top-center notch pull-down tab (same ergonomic design as iDroid MacControls)
        FrameLayout handleZone = new FrameLayout(context);
        FrameLayout notch = new FrameLayout(context);
        GradientDrawable notchBg = new GradientDrawable();
        notchBg.setColor(0xD8000000);
        float r = dp(7);
        notchBg.setCornerRadii(new float[]{0, 0, 0, 0, r, r, r, r});
        notch.setBackground(notchBg);

        View grabber = new View(context);
        grabber.setBackground(pill(0x99FFFFFF, dp(2)));
        notch.addView(grabber, new LayoutParams(dp(28), dp(3), Gravity.CENTER));
        handleZone.addView(notch, new LayoutParams(dp(64), dp(10), Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        handleZone.setClickable(true);
        handleZone.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            setBarOpen(true);
        });
        handleZone.setOnTouchListener(new OnTouchListener() {
            private float downY;
            private boolean opened;
            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY = ev.getRawY();
                        opened = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (!opened && ev.getRawY() - downY >= dp(14)) {
                            opened = true;
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                            setBarOpen(true);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!opened) v.performClick();
                        return true;
                    default:
                        return true;
                }
            }
        });
        topHandle = handleZone;
        addView(topHandle, new LayoutParams(dp(112), dp(26), Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        // Floating scrollable control pill bar
        HorizontalScrollView scroll = new HorizontalScrollView(context) {
            private float downX, downY;
            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = ev.getRawX();
                        downY = ev.getRawY();
                        break;
                    case MotionEvent.ACTION_MOVE:
                        float dx = Math.abs(ev.getRawX() - downX);
                        float dy = ev.getRawY() - downY;
                        if (dy <= -dp(18) && Math.abs(dy) > dx) {
                            setBarOpen(false);
                            return true;
                        }
                        break;
                    default:
                        break;
                }
                return super.onInterceptTouchEvent(ev);
            }
        };
        scroll.setHorizontalScrollBarEnabled(false);

        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(5), dp(8), dp(5));
        bar.setBackground(pillWithStroke(0xEB121014, 0x33FFFFFF, dp(18)));

        bar.addView(chip("收起", v -> setBarOpen(false)));
        modeChip = chip("直触", v -> {
            host.onToggleTrackpad();
            refreshChips();
        });
        bar.addView(modeChip);

        keyboardChip = chip("键盘", v -> setKeyboardOpen(!keyboardOpen));
        bar.addView(keyboardChip);

        bar.addView(chip("粘贴", v -> host.onPasteClipboard()));
        bar.addView(chip("终端", v -> {
            host.onOpenTerminal();
            setBarOpen(false);
        }));
        bar.addView(chip("分辨率", v -> host.onPickResolution()));
        bar.addView(chip("性能", v -> {
            host.onTogglePerformance();
            setBarOpen(false);
        }));

        audioChip = chip("声音", v -> {
            host.onToggleAudio();
            refreshChips();
        });
        bar.addView(audioChip);

        TextView end = chip("结束", v -> {
            setBarOpen(false);
            host.onEndSession();
        });
        end.setTextColor(0xFFFFC3B9);
        end.setBackground(pill(0x55A92C24, dp(12)));
        bar.addView(end);

        bar.addView(chip("Esc", v -> tapKey(X11KeyMap.XK_ESCAPE)));
        bar.addView(chip("Tab", v -> tapKey(X11KeyMap.XK_TAB)));
        bar.addView(modifierChip("Ctrl", X11KeyMap.XK_CONTROL_L));
        bar.addView(modifierChip("Alt", X11KeyMap.XK_ALT_L));
        bar.addView(modifierChip("Super", X11KeyMap.XK_SUPER_L));
        shiftChip = momentaryShift();
        bar.addView(shiftChip);
        bar.addView(chip("Caps", v -> tapPhysicalKey(KeyEvent.KEYCODE_CAPS_LOCK)));
        bar.addView(chip("←", v -> tapKey(X11KeyMap.XK_LEFT)));
        bar.addView(chip("↑", v -> tapKey(X11KeyMap.XK_UP)));
        bar.addView(chip("↓", v -> tapKey(X11KeyMap.XK_DOWN)));
        bar.addView(chip("→", v -> tapKey(X11KeyMap.XK_RIGHT)));
        bar.addView(chip("Del", v -> tapKey(X11KeyMap.XK_DELETE)));
        bar.addView(chip("菜单", v -> host.onOpenMenu()));

        scroll.addView(bar);
        keyBar = scroll;
        keyBar.setVisibility(GONE);

        LayoutParams barLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        barLp.topMargin = dp(8);
        barLp.leftMargin = dp(12);
        barLp.rightMargin = dp(12);
        addView(keyBar, barLp);

        refreshChips();
    }

    void refreshChips() {
        modeChip.setText(host.isTrackpadMode() ? "触控板" : "直触");
        setChipHighlighted(modeChip, host.isTrackpadMode());
        setChipHighlighted(keyboardChip, keyboardOpen);
        audioChip.setText(host.isAudioMuted() ? "已静音" : "声音");
        setChipHighlighted(audioChip, !host.isAudioMuted());
    }

    void setBarOpen(boolean open) {
        barOpen = open;
        keyBar.setVisibility(open ? VISIBLE : GONE);
        topHandle.setVisibility(open ? GONE : VISIBLE);
        if (!open) {
            releaseAllLatched();
        }
    }

    boolean isBarOpen() {
        return barOpen;
    }

    void setKeyboardOpen(boolean open) {
        keyboardOpen = open;
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (open) {
            inputSink.requestFocus();
            if (imm != null) imm.showSoftInput(inputSink, InputMethodManager.SHOW_FORCED);
        } else {
            if (imm != null) imm.hideSoftInputFromWindow(inputSink.getWindowToken(), 0);
        }
        refreshChips();
    }

    boolean handlePhysicalKey(KeyEvent event) {
        int key = event.getKeyCode();
        int action = event.getAction();
        if (action == KeyEvent.ACTION_UP) {
            return releaseKey(key, event.isCanceled());
        }
        if (action != KeyEvent.ACTION_DOWN) return false;
        if (heldCodes.get(key) != 0) return true; // Mutter owns auto-repeat.
        if (heldSyms.get(key) != 0) return true;
        int code = EvdevKeyMap.fromAndroid(key);
        boolean softText = (event.getFlags() & KeyEvent.FLAG_SOFT_KEYBOARD) != 0
                && event.isPrintingKey() && !hasShift() && (event.isShiftPressed() || event.isCapsLockOn());
        if (code != 0 && !softText && host.onKeyCode(code, true, false)) {
            heldCodes.put(key, code);
            return true;
        }
        int sym = X11KeyMap.fromKeyEvent(event);
        if (sym == 0) return false;
        heldSyms.put(key, sym);
        host.onKeySym(sym, true);
        return true;
    }

    private boolean hasShift() {
        return heldCodes.get(KeyEvent.KEYCODE_SHIFT_LEFT) != 0
                || heldCodes.get(KeyEvent.KEYCODE_SHIFT_RIGHT) != 0;
    }

    private boolean releaseKey(int key, boolean canceled) {
        int code = heldCodes.get(key);
        if (code != 0) {
            heldCodes.delete(key);
            host.onKeyCode(code, false, canceled);
            return true;
        }
        int sym = heldSyms.get(key);
        if (sym == 0) return false;
        heldSyms.delete(key);
        host.onKeySym(sym, false);
        return true;
    }

    void releasePressedKeys() {
        while (heldCodes.size() != 0) releaseKey(heldCodes.keyAt(0), true);
        while (heldSyms.size() != 0) releaseKey(heldSyms.keyAt(0), true);
        releaseAllLatched();
        shiftChip.setPressed(false);
        setChipHighlighted(shiftChip, false);
    }

    private void tapPhysicalKey(int key) {
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        if (heldCodes.get(key) != 0 || heldSyms.get(key) != 0) return;
        handlePhysicalKey(new KeyEvent(KeyEvent.ACTION_DOWN, key));
        releaseKey(key, false);
        releaseAllLatched();
    }

    private TextView momentaryShift() {
        int key = KeyEvent.KEYCODE_SHIFT_LEFT;
        TextView tv = chip("Shift", v -> tapPhysicalKey(key));
        tv.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (heldCodes.get(key) != 0 || heldSyms.get(key) != 0) return true;
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    handlePhysicalKey(new KeyEvent(KeyEvent.ACTION_DOWN, key));
                    tv.setPressed(true);
                    setChipHighlighted(tv, true);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (!tv.isPressed()) return true;
                    tv.setPressed(false);
                    releaseKey(key, event.getActionMasked() == MotionEvent.ACTION_CANCEL);
                    setChipHighlighted(tv, false);
                    break;
            }
            return true;
        });
        return tv;
    }

    private void tapKey(int keySym) {
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        host.onKeySym(keySym, true);
        host.onKeySym(keySym, false);
        releaseAllLatched();
    }

    private void releaseAllLatched() {
        for (int i = 0; i < latched.size(); i++) {
            int keySym = latched.keyAt(i);
            TextView tv = latched.valueAt(i);
            host.onKeySym(keySym, false);
            setChipHighlighted(tv, false);
        }
        latched.clear();
    }

    private TextView chip(String label, OnClickListener listener) {
        TextView tv = new TextView(getContext());
        tv.setText(label);
        tv.setTextColor(0xFFF5F5F7);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setPadding(dp(11), dp(7), dp(11), dp(7));
        tv.setBackground(pill(0x22FFFFFF, dp(12)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(listener);
        return tv;
    }

    private TextView modifierChip(String label, int keySym) {
        TextView tv = chip(label, null);
        tv.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            if (latched.get(keySym) != null) {
                latched.remove(keySym);
                host.onKeySym(keySym, false);
                setChipHighlighted(tv, false);
            } else {
                latched.put(keySym, tv);
                host.onKeySym(keySym, true);
                setChipHighlighted(tv, true);
            }
        });
        return tv;
    }

    private void setChipHighlighted(TextView tv, boolean on) {
        tv.setBackground(pill(on ? 0xFFE95420 : 0x22FFFFFF, dp(12)));
        tv.setTextColor(on ? Color.WHITE : 0xFFF5F5F7);
    }

    private GradientDrawable pill(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    private GradientDrawable pillWithStroke(int fill, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setStroke(dp(1), stroke);
        d.setCornerRadius(radius);
        return d;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** Invisible IME input receiver translating soft keyboard commits into X11 keys / text. */
    private final class InputSink extends View {
        InputSink(Context context) {
            super(context);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return true;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
            return new BaseInputConnection(this, false) {
                @Override
                public boolean commitText(CharSequence text, int newCursorPosition) {
                    if (text != null && text.length() > 0) {
                        host.onCommitText(text.toString());
                        releaseAllLatched();
                    }
                    return true;
                }

                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    for (int i = 0; i < beforeLength; i++) {
                        host.onKeySym(X11KeyMap.XK_BACKSPACE, true);
                        host.onKeySym(X11KeyMap.XK_BACKSPACE, false);
                    }
                    return true;
                }

                @Override
                public boolean sendKeyEvent(KeyEvent event) {
                    if (handlePhysicalKey(event)) return true;
                    return super.sendKeyEvent(event);
                }
            };
        }
    }
}
