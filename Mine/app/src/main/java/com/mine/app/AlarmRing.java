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
import android.media.AudioManager;
import android.media.VolumeProvider;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Runs only while an alarm rings. Pressing a side button (volume up/down or power) dismisses
 * every ringing alarm, without opening the notification.
 */
public class AlarmRing extends Service {
    private static final int[] STREAMS = {AudioManager.STREAM_ALARM, AudioManager.STREAM_RING,
            AudioManager.STREAM_MUSIC, AudioManager.STREAM_NOTIFICATION};
    private static final long MAX_RING = 10 * 60 * 1000L; // same as the notification's timeout
    private static AlarmRing live;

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
    static void ring(Context c, int nid, Notification n) {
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
                if (AlarmActivity.showing() || on < limit) dismissAll();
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
                    dismissAll();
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
