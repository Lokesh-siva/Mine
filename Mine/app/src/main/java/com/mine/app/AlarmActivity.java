package com.mine.app;

import android.app.Activity;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Minimal alarm screen: the time, what it is for, three snooze times, dismiss and (for tasks and habits) completed. */
public class AlarmActivity extends Activity {
    private static final int BG = Color.parseColor("#0A0F0C");
    private static final int INK = Color.parseColor("#E8F1EB");
    private static final int MUTED = Color.parseColor("#7D9085");
    private static final int LINE = Color.parseColor("#33433A");
    private int accent = Theme.DEFAULT_ACCENT;

    private JSONObject alarm;
    private int nid;
    private static final java.util.Set<AlarmActivity> open = new java.util.HashSet<>();
    private static int resumed;

    /** A side button dismissed the alarm: close any alarm screen. */
    static void closeAll() {
        for (AlarmActivity a : new java.util.ArrayList<>(open)) a.finish();
    }

    /** That alarm snoozed itself: close its screen. */
    static void close(int nid) {
        for (AlarmActivity a : new java.util.ArrayList<>(open)) if (a.nid == nid) a.finish();
    }

    static boolean showing() {
        return resumed > 0;
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed++;
    }

    @Override
    protected void onPause() {
        resumed = Math.max(0, resumed - 1);
        super.onPause();
    }

    /** Swiped home (or switched away) without answering: go quiet, keep the notification, snooze later. */
    @Override
    protected void onStop() {
        super.onStop();
        // the power button turns the screen off: AlarmRing dismisses the alarm for that, so leave it alone here
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        boolean screenOn = pm == null || pm.isInteractive();
        if (alarm != null && screenOn && !isFinishing() && !isChangingConfigurations()) {
            AlarmRing.leave(this, nid, alarm.toString());
            finish();
        }
    }

    @Override
    protected void onDestroy() {
        open.remove(this);
        super.onDestroy();
    }

    /** Volume buttons (and the camera key) dismiss the alarm. */
    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_CAMERA) {
            if (alarm != null) {
                cancelNotification();
                finish();
            }
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        accent = Theme.accent(this);
        open.add(this);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        try {
            alarm = new JSONObject(getIntent().getStringExtra("json"));
        } catch (Exception e) {
            finish();
            return;
        }
        nid = alarm.optString("key", "").hashCode();
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        build(km == null || !km.isKeyguardLocked());
    }

    /** While the phone is locked, only the time shows; what the alarm is for appears after unlocking. */
    private void build(boolean details) {
        String kind = alarm.optString("kind", "task");
        boolean doneKind = "task".equals(kind) || "habit".equals(kind);

        // everything sits in one column in the middle of the screen
        LinearLayout screen = new LinearLayout(this);
        screen.setGravity(Gravity.CENTER);
        screen.setBackgroundColor(BG);
        screen.setPadding(dp(28), dp(24), dp(28), dp(24));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int w = Math.min(getResources().getDisplayMetrics().widthPixels - dp(56), dp(360));
        screen.addView(root, new LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.WRAP_CONTENT));

        String time = new SimpleDateFormat("h:mm", Locale.getDefault())
                .format(new Date(alarm.optLong("at", System.currentTimeMillis())));
        String ampm = new SimpleDateFormat("a", Locale.getDefault())
                .format(new Date(alarm.optLong("at", System.currentTimeMillis()))).toUpperCase(Locale.getDefault());
        TextView ap = text(ampm, 13, accent, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        ap.setLetterSpacing(0.3f);
        root.addView(ap);
        TextView tm = text(time, 84, INK, Typeface.create("sans-serif-thin", Typeface.NORMAL));
        tm.setIncludeFontPadding(false);
        root.addView(tm);

        // thin accent line between the time and what it's for
        View rule = new View(this);
        rule.setBackgroundColor(accent);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(dp(28), dp(2));
        rlp.setMargins(0, dp(18), 0, dp(18));
        root.addView(rule, rlp);

        TextView title = text(details ? alarm.optString("title", "Reminder") : "Reminder", 22, INK,
                Typeface.create("sans-serif", Typeface.NORMAL));
        title.setMaxLines(3);
        root.addView(title);
        String body = details ? alarm.optString("body", "") : "";
        if (!body.isEmpty()) {
            TextView sub = text(body, 14, MUTED, Typeface.DEFAULT);
            sub.setPadding(0, dp(6), 0, 0);
            root.addView(sub);
        }
        if (!details) {
            TextView show = text("Unlock to see details", 14, MUTED, Typeface.DEFAULT);
            show.setPadding(dp(12), dp(10), dp(12), dp(6));
            show.setOnClickListener(v -> {
                KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
                if (km == null) { build(true); return; }
                km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                    @Override
                    public void onDismissSucceeded() {
                        build(true);
                    }
                });
            });
            root.addView(show);
        }

        // snooze: soft green pills, right under the details
        TextView snoozeLabel = text("SNOOZE", 11, MUTED, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        snoozeLabel.setLetterSpacing(0.3f);
        snoozeLabel.setPadding(0, dp(44), 0, dp(10));
        root.addView(snoozeLabel);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        for (int min : AlarmReceiver.SNOOZE_MIN) {
            String label = min >= 60 ? (min / 60) + " hr" : min + " min";
            row.addView(button(label, STYLE_TINT, v -> {
                cancelNotification();
                AlarmScheduler.snooze(this, alarm, min);
                finish();
            }));
        }
        root.addView(row, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // Dismiss, with Completed beside it for tasks and habits
        LinearLayout last = new LinearLayout(this);
        last.setOrientation(LinearLayout.HORIZONTAL);
        last.setGravity(Gravity.CENTER);
        last.setPadding(0, dp(12), 0, 0);
        last.addView(button("Dismiss", STYLE_OUTLINE, v -> {
            cancelNotification();
            finish();
        }));
        if (details && doneKind) {
            last.addView(button("task".equals(kind) ? "Completed" : "Checked in", STYLE_FILL, v -> {
                cancelNotification();
                startActivity(AlarmReceiver.doneIntent(this, alarm.optString("key", ""), alarm.toString()));
                finish();
            }));
        }
        root.addView(last, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        setContentView(screen);
    }

    private void cancelNotification() {
        AlarmRing.done(this, nid);
    }

    private TextView text(String s, int sp, int color, Typeface tf) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(tf);
        return t;
    }

    private static final int STYLE_TINT = 0, STYLE_OUTLINE = 1, STYLE_FILL = 2;

    /** Equal-width rounded button: green tint (snooze), outline (dismiss) or solid green (completed). */
    private Button button(String label, int style, View.OnClickListener l) {
        int fg = style == STYLE_FILL ? Theme.ink(accent) : style == STYLE_TINT ? accent : INK;
        Button b = baseButton(label, 15, fg, l);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(26));
        if (style == STYLE_FILL) bg.setColor(accent);
        else if (style == STYLE_TINT) {
            bg.setColor((accent & 0x00FFFFFF) | 0x1F000000);
            bg.setStroke(dp(1), (accent & 0x00FFFFFF) | 0x40000000);
        } else {
            bg.setColor(Color.TRANSPARENT);
            bg.setStroke(dp(1), LINE);
        }
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        lp.setMargins(dp(5), 0, dp(5), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private Button baseButton(String label, int sp, int color, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        b.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        b.setTextColor(color);
        b.setStateListAnimator(null);
        b.setOnClickListener(l);
        return b;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }
}
