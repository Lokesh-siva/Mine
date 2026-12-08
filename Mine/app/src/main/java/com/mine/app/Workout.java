package com.mine.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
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
    private static long chimed = 0; // the rest that already got its sound (the page and the ticker can both report it)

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
        post(c, o);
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
                            post(c, done);
                            chime(c, cur.optLong("restEnd"));
                        } catch (Exception ignored) { }
                        return;
                    }
                    post(c, cur);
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

    private static void post(Context c, JSONObject o) {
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
    }

    /** Rest is over: vibrate and play the usual rest beep, lowering any music while it plays. Once per rest. */
    static void chime(Context c, long restEnd) {
        synchronized (Workout.class) {
            if (restEnd != 0 && restEnd == chimed) return;
            chimed = restEnd;
        }
        Context app = c.getApplicationContext();
        buzz(app);
        new Thread(() -> beeps(app)).start();
    }

    private static void beeps(Context c) {
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        // Music playing: play over it like navigation directions (same headphones/speaker, music ducks).
        // Nothing playing: plain media sound, like the in-app beep always was.
        boolean music = am.isMusicActive();
        AudioAttributes aa = new AudioAttributes.Builder()
                .setUsage(music ? AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE : AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        AudioFocusRequest focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(aa)
                .build();
        AudioTrack t = null;
        try {
            am.requestAudioFocus(focus);
            int rate = 44100;
            short[] pcm = tones(rate);
            t = new AudioTrack.Builder()
                    .setAudioAttributes(aa)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.length * 2)
                    .build();
            t.write(pcm, 0, pcm.length);
            t.play();
            Thread.sleep(pcm.length * 1000L / rate + 200);
        } catch (Exception ignored) {
        } finally {
            if (t != null) {
                try { t.stop(); } catch (Exception ignored) { }
                t.release();
            }
            am.abandonAudioFocusRequest(focus);
        }
    }

    /** The original rest-done beep from the page (988 Hz, 160 ms each, 220 ms apart), with soft edges so it doesn't click. */
    private static short[] tones(int rate) {
        int[][] parts = {{988, 160}, {0, 60}, {988, 160}, {0, 60}, {988, 160}}; // {Hz, ms}
        int total = 0;
        for (int[] p : parts) total += rate * p[1] / 1000;
        short[] out = new short[total];
        int k = 0;
        for (int[] p : parts) {
            int n = rate * p[1] / 1000, fade = rate * 8 / 1000;
            for (int i = 0; i < n; i++, k++) {
                if (p[0] == 0) continue;
                double env = Math.min(1.0, Math.min(i, n - 1 - i) / (double) fade);
                out[k] = (short) (Math.sin(2 * Math.PI * p[0] * i / rate) * env * 0.6 * Short.MAX_VALUE);
            }
        }
        return out;
    }

    private static void buzz(Context c) {
        try {
            Vibrator v = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null) v.vibrate(VibrationEffect.createWaveform(new long[]{0, 300, 150, 300}, -1));
        } catch (Exception ignored) { }
    }
}
