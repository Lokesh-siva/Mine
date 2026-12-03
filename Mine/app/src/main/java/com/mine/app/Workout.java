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
 * Live workout notification: the current exercise, the next one and the rest countdown.
 * It is an ongoing notification that asks to be promoted to a Live Update, which Samsung's
 * Now Bar (One UI 8) and Android 16's status bar chip show.
 */
final class Workout {
    private static final String CHANNEL = "mine_workout";
    private static final int NID = 7800;
    private static final Handler H = new Handler(Looper.getMainLooper());
    private static Runnable restDone;

    private Workout() { }

    /** json from the page: {title, ex, detail, next, restEnd, timerEnd, started, step, steps}; empty clears it. */
    static void update(Context c, String json) {
        if (restDone != null) H.removeCallbacks(restDone);
        restDone = null;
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
        long restEnd = o.optLong("restEnd");
        long left = restEnd - System.currentTimeMillis();
        if (left > 0) {
            // when the rest ends, switch to the exercise even if the app is in the background
            final JSONObject done;
            try {
                done = new JSONObject(o.toString());
                done.put("restEnd", 0);
            } catch (Exception e) {
                return;
            }
            restDone = () -> {
                restDone = null;
                post(c, done, true);
            };
            H.postDelayed(restDone, left);
        }
    }

    private static void channel(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) != null) return;
        // default importance so it shows in the status bar and Now Bar, but silent
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Workout in progress", NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("Current exercise, what's next and your rest timer");
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private static void post(Context c, JSONObject o, boolean restJustEnded) {
        channel(c);
        long now = System.currentTimeMillis();
        long restEnd = o.optLong("restEnd"), timerEnd = o.optLong("timerEnd"), started = o.optLong("started", now);
        boolean resting = restEnd > now;
        String ex = o.optString("ex", "Workout"), next = o.optString("next", ""), detail = o.optString("detail", "");
        String workout = o.optString("title", "Workout");

        String title, text, chip;
        if (resting) {
            title = "Rest";
            text = "Up next: " + ex + (detail.isEmpty() ? "" : " · " + detail);
            chip = "Rest";
        } else {
            title = ex;
            text = detail + (next.isEmpty() ? "" : (detail.isEmpty() ? "" : " · ") + "Next: " + next);
            chip = ex.length() > 12 ? ex.substring(0, 11) + "…" : ex;
        }
        StringBuilder big = new StringBuilder(text);
        if (resting && !next.isEmpty()) big.append("\nAfter that: ").append(next);
        big.append("\n").append(workout);

        PendingIntent open = PendingIntent.getActivity(c, 7801,
                new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setColor(Theme.accent(c))
                .setContentTitle(title)
                .setContentText(text)
                .setSubText(workout)
                .setStyle(new Notification.BigTextStyle().bigText(big.toString()))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory("workout")
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .setShowWhen(true)
                .setUsesChronometer(true);
        if (resting) {
            b.setWhen(restEnd).setChronometerCountDown(true); // rest countdown
        } else if (timerEnd > now) {
            b.setWhen(timerEnd).setChronometerCountDown(true); // timed exercise countdown
        } else {
            b.setWhen(started); // time since the workout started
        }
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
