package com.mine.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.VolumeProvider;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Runs only while an alarm rings. Pressing a side button (volume up/down or power) dismisses
 * every ringing alarm, without opening the notification.
 *
 * The sound and vibration are played here on the alarm stream (not by the notification), so they come
 * through when the phone is on silent or vibrate. An alarm nobody answers within a minute snoozes for an hour.
 * Leaving the alarm screen without answering (swiping home) silences it and leaves a quiet notification;
 * if that isn't answered within 5 minutes, it snoozes for an hour too.
 */
public class AlarmRing extends Service {
    private static final int[] STREAMS = {AudioManager.STREAM_ALARM, AudioManager.STREAM_RING,
            AudioManager.STREAM_MUSIC, AudioManager.STREAM_NOTIFICATION};
    private static final long MAX_RING = 10 * 60 * 1000L; // same as the notification's timeout
    private static AlarmRing live;
    private static final long AUTO_SNOOZE_AFTER = 60 * 1000L;
    private static final int AUTO_SNOOZE_MIN = 60;
    private static final long QUIET_FOR = 5 * 60 * 1000L;
    private static final Set<Integer> loud = new LinkedHashSet<>(); // alarms making sound right now
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<Integer, Runnable> autos = new HashMap<>(); // ringing alarm → its auto-snooze
    private static MediaPlayer player;
    private static Vibrator vib;

    private final Set<Integer> ringing = new LinkedHashSet<>();
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable timeout = this::quit;
    private int fgId;
    private int[] vols;
    private long screenOnAt;
    private MediaSession session;
    private BroadcastReceiver screenOff;
    private ContentObserver volObs;

    /** Posts the ringing alarm as this service's notification, falling back to a plain notification. */
    static void ring(Context c, int nid, Notification n, String json) {
        startSound(c, nid, json);
        try {
            Intent i = new Intent(c, AlarmRing.class).putExtra("nid", nid).putExtra("n", n);
            c.startForegroundService(i);
        } catch (Exception e) {
            ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).notify(nid, n);
        }
    }

    /** The alarm was handled (dismiss, snooze, done): stop its sound. */
    static void done(Context c, int nid) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        AlarmRing s = live;
        if (s != null) s.remove(nid);
        nm.cancel(nid);
        stopSound(nid);
    }

    /** Ring this alarm (sound + vibration) until it is handled, and snooze it for an hour if nobody answers. */
    private static void startSound(Context c, int nid, String json) {
        Context app = c.getApplicationContext();
        synchronized (autos) {
            Runnable old = autos.remove(nid);
            if (old != null) MAIN.removeCallbacks(old);
            Runnable auto = () -> autoSnooze(app, nid, json);
            autos.put(nid, auto);
            loud.add(nid);
            MAIN.postDelayed(auto, AUTO_SNOOZE_AFTER);
        }
        MAIN.post(() -> {
            AudioAttributes aa = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
            if (player == null) {
                player = play(app, AlarmReceiver.tone(app), aa);
                if (player == null) player = play(app, android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_ALARM), aa);
            }
            if (vib == null) {
                try {
                    vib = (Vibrator) app.getSystemService(VIBRATOR_SERVICE);
                    if (vib != null) vib.vibrate(VibrationEffect.createWaveform(new long[]{0, 700, 500, 700, 500}, 1), aa);
                } catch (Exception ignored) { }
            }
        });
    }

    /** The alarm screen was left without an answer: stop the sound and vibration, keep the notification
     *  for 5 minutes, then snooze for an hour if it still hasn't been answered. */
    static void leave(Context c, int nid, String json) {
        Context app = c.getApplicationContext();
        synchronized (autos) {
            Runnable old = autos.remove(nid);
            if (old == null || !loud.remove(nid)) {
                if (old != null) autos.put(nid, old); // already quiet: keep its timer
                return;
            }
            MAIN.removeCallbacks(old);
            Runnable auto = () -> autoSnooze(app, nid, json);
            autos.put(nid, auto);
            MAIN.postDelayed(auto, QUIET_FOR);
        }
        silenceIfQuiet();
    }

    static boolean anyLoud() {
        synchronized (autos) {
            return !loud.isEmpty();
        }
    }

    private static MediaPlayer play(Context c, android.net.Uri uri, AudioAttributes aa) {
        if (uri == null) return null;
        MediaPlayer mp = new MediaPlayer();
        try {
            mp.setAudioAttributes(aa);
            mp.setDataSource(c, uri);
            mp.setLooping(true);
            mp.prepare();
            mp.start();
            return mp;
        } catch (Exception e) {
            mp.release();
            return null;
        }
    }

    /** This alarm was handled; when none is left ringing, go quiet. nid 0 = all of them. */
    private static void stopSound(int nid) {
        synchronized (autos) {
            if (nid == 0) {
                for (Runnable r : autos.values()) MAIN.removeCallbacks(r);
                autos.clear();
                loud.clear();
            } else {
                Runnable r = autos.remove(nid);
                if (r != null) MAIN.removeCallbacks(r);
                loud.remove(nid);
            }
        }
        silenceIfQuiet();
    }

    /** No alarm is making sound any more: stop the tone and the vibration. */
    private static void silenceIfQuiet() {
        MAIN.post(() -> {
            synchronized (autos) {
                if (!loud.isEmpty()) return;
            }
            if (player != null) {
                try { player.stop(); } catch (Exception ignored) { }
                player.release();
                player = null;
            }
            if (vib != null) {
                vib.cancel();
                vib = null;
            }
        });
    }

    /** No answer for a minute: snooze it for an hour and close its screen. */
    private static void autoSnooze(Context c, int nid, String json) {
        synchronized (autos) {
            if (autos.remove(nid) == null) return;
            autos.put(nid, () -> { }); // keep ringing state until done() below
        }
        try {
            AlarmScheduler.snooze(c, new JSONObject(json), AUTO_SNOOZE_MIN);
        } catch (Exception ignored) { }
        AlarmActivity.close(nid);
        done(c, nid);
    }

    @Override
    public int onStartCommand(Intent in, int flags, int startId) {
        Notification n = in == null ? null : in.getParcelableExtra("n");
        int nid = in == null ? 0 : in.getIntExtra("nid", 0);
        if (n == null) {
            if (ringing.isEmpty()) stopSelf();
            return START_NOT_STICKY;
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(nid, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(nid, n);
            fgId = nid;
        } catch (Exception e) {
            // not allowed to run in the foreground right now: just show the alarm as before
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(nid, n);
            if (ringing.isEmpty()) stopSelf();
            return START_NOT_STICKY;
        }
        ringing.add(nid);
        live = this;
        listen();
        h.removeCallbacks(timeout);
        h.postDelayed(timeout, MAX_RING);
        return START_NOT_STICKY;
    }

    private void listen() {
        if (screenOff != null) return;
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        vols = new int[STREAMS.length];
        for (int i = 0; i < STREAMS.length; i++) vols[i] = am.getStreamVolume(STREAMS[i]);

        // power button: the screen goes off. Ignore the screen timing out by itself.
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        screenOnAt = pm != null && pm.isInteractive() ? SystemClock.elapsedRealtime() : 0;
        screenOff = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (Intent.ACTION_SCREEN_ON.equals(i.getAction())) {
                    screenOnAt = SystemClock.elapsedRealtime();
                    return;
                }
                long on = screenOnAt > 0 ? SystemClock.elapsedRealtime() - screenOnAt : Long.MAX_VALUE;
                long limit = Settings.System.getLong(getContentResolver(), Settings.System.SCREEN_OFF_TIMEOUT, 30000L) - 1500L;
                if (anyLoud() && (AlarmActivity.showing() || on < limit)) dismissAll();
            }
        };
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, f, Context.RECEIVER_EXPORTED);
        else registerReceiver(screenOff, f);

        // volume buttons: catch the key itself (works at full or zero volume too)...
        try {
            session = new MediaSession(this, "MineAlarm");
            session.setPlaybackToRemote(new VolumeProvider(VolumeProvider.VOLUME_CONTROL_RELATIVE, 10, 5) {
                @Override
                public void onAdjustVolume(int direction) {
                    if (anyLoud()) dismissAll();
                }
            });
            session.setPlaybackState(new PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PLAYING, 0, 1f).build());
            session.setActive(true);
        } catch (Exception ignored) { }

        // ...and, in case the phone sends the key elsewhere, notice any volume change
        volObs = new ContentObserver(h) {
            @Override
            public void onChange(boolean self) {
                AudioManager a = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (!anyLoud()) return;
                for (int i = 0; i < STREAMS.length; i++) {
                    if (a.getStreamVolume(STREAMS[i]) != vols[i]) {
                        dismissAll();
                        return;
                    }
                }
            }
        };
        getContentResolver().registerContentObserver(Settings.System.CONTENT_URI, true, volObs);
    }

    /** Side button pressed: dismiss every ringing alarm and close the alarm screen. */
    private void dismissAll() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        for (int id : ringing) nm.cancel(id);
        ringing.clear();
        stopSound(0);
        AlarmActivity.closeAll();
        quit();
    }

    private void remove(int nid) {
        ringing.remove(nid);
        if (nid == fgId) stopForeground(STOP_FOREGROUND_REMOVE);
        if (ringing.isEmpty()) quit();
    }

    /** Stop listening; any notification still showing stays (it times out by itself). */
    private void quit() {
        h.removeCallbacks(timeout);
        if (screenOff != null) {
            try { unregisterReceiver(screenOff); } catch (Exception ignored) { }
            screenOff = null;
        }
        if (volObs != null) {
            getContentResolver().unregisterContentObserver(volObs);
            volObs = null;
        }
        if (session != null) {
            session.release();
            session = null;
        }
        if (ringing.isEmpty()) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(STOP_FOREGROUND_DETACH);
        ringing.clear();
        live = null;
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (live == this) quit();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
