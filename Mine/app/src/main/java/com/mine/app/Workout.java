package com.mine.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;

import org.json.JSONObject;

/**
 * Live workout notification, kept minimal: the current exercise and a progress bar, or "Rest" with the
 * countdown while resting. It is an ongoing notification that asks to be promoted to a Live Update, so
 * Samsung's Now Bar (One UI 8) and Android 16's status bar chip show the exercise or the rest countdown.
 */
final class Workout {
    private static final String CHANNEL = "mine_workout";
    private static final int NID = 7800;
    private static final Handler H = new Handler(Looper.getMainLooper());
    private static Runnable ticker;

    private Workout() { }

    /** json from the page: {ex, restEnd, step, steps, ...}; empty clears it. */
    static void update(Context c, String json) {
        if (ticker != null) H.removeCallbacks(ticker);
        ticker = null;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        JSONObject o;
        try {
            o = json == null || json.isEmpty() ? null : new JSONObject(json);
        } catch (Exception e) {
            o = null;
        }
        if (o == null) {
            nm.cancel(NID);
            return;
        }
        post(c, o, false);
        if (o.optLong("restEnd") > System.currentTimeMillis()) {
            // tick the rest countdown once a second (the Now Bar shows it), then switch back to the exercise
            final JSONObject cur = o;
            ticker = new Runnable() {
                @Override
                public void run() {
                    long left = cur.optLong("restEnd") - System.currentTimeMillis();
                    if (left <= 20) {
                        ticker = null;
                        try {
                            JSONObject done = new JSONObject(cur.toString());
                            done.put("restEnd", 0);
                            post(c, done, true);
                        } catch (Exception ignored) { }
                        return;
                    }
                    post(c, cur, false);
                    H.postDelayed(this, ((left - 1) % 1000) + 1); // the moment the shown second changes
                }
            };
            long left = o.optLong("restEnd") - System.currentTimeMillis();
            H.postDelayed(ticker, ((left - 1) % 1000) + 1);
        }
    }

    private static void channel(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) != null) return;
        // default importance so it shows in the status bar and Now Bar, but silent
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Workout in progress", NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("Current exercise and your rest timer");
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    /** 0:45, 1:30 */
    private static String mmss(long ms) {
        long s = Math.max(0, (ms + 999) / 1000);
        return (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60);
    }

    private static void post(Context c, JSONObject o, boolean restJustEnded) {
        channel(c);
        long now = System.currentTimeMillis();
        long restEnd = o.optLong("restEnd");
        boolean resting = restEnd > now;
        String ex = o.optString("ex", "Workout");

        String title, chip;
        if (resting) {
            String left = mmss(restEnd - now);
            title = "Rest  " + left;
            chip = left;
        } else {
            title = ex;
            chip = ex.length() > 12 ? ex.substring(0, 11) + "…" : ex;
        }

        PendingIntent open = PendingIntent.getActivity(c, 7801,
                new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setColor(Theme.accent(c))
                .setContentTitle(title)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(resting ? Notification.CATEGORY_STOPWATCH : "workout")
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .setShowWhen(false);
        if (resting) b.setContentText("Up next: " + ex);
        int steps = o.optInt("steps"), step = o.optInt("step");
        if (steps > 0) b.setProgress(steps, Math.min(step, steps), false);

        // Android 16 Live Updates (Samsung Now Bar on One UI 8): ask for promotion, with a short chip text
        Bundle x = new Bundle();
        x.putBoolean("android.requestPromotedOngoing", true);
        x.putString("android.shortCriticalText", chip);
        b.addExtras(x);

        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(NID, b.build());
        if (restJustEnded) buzz(c);
    }

    private static void buzz(Context c) {
        try {
            Vibrator v = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null) v.vibrate(VibrationEffect.createWaveform(new long[]{0, 300, 150, 300}, -1));
        } catch (Exception ignored) { }
    }
}
