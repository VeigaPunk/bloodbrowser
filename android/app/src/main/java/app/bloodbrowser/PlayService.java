package app.bloodbrowser;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import java.util.Objects;

/**
 * Keeps the app running while a Chromium tab plays, and gives the lock screen and headphones
 * its buttons. It knows one tab, the last that began.
 */
public final class PlayService extends Service {
    private static final int ID = 1;
    private static final long AWAKE_FOR = 4 * 3600_000L, AWAKE_REFRESH = 3600_000L;
    private static WebTab tab;
    private static PlayService running;

    private MediaSession session;
    private PowerManager.WakeLock awake;
    private long awakeAt;
    private boolean shown, shownOn;
    private String shownTitle, shownHost;

    static void playing(App app, WebTab t) {
        if (tab == t && running != null && running.awake.isHeld()) {
            running.show();
            return;
        }
        if (tab != null && tab != t && tab.isPlaying()) return;
        tab = t;
        try {
            app.startForegroundService(new Intent(app, PlayService.class));
        } catch (IllegalStateException e) {
            // Android allows it only from the front; the next look tries again.
        }
    }

    static void paused(App app, WebTab t) {
        if (tab == t && running != null) running.show();
    }

    static void quiet(App app, WebTab t) {
        if (tab != t) return;
        tab = null;
        if (running != null) running.end();
    }

    static boolean isOn() {
        return running != null && tab != null;
    }

    @Override
    public void onCreate() {
        running = this;
        awake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "blood:play");
        awake.setReferenceCounted(false);
        session = new MediaSession(this, "blood");
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                if (tab != null) tab.hold(false);
            }

            @Override
            public void onPause() {
                if (tab != null) tab.hold(true);
            }

            @Override
            public void onStop() {
                halt();
            }
        });
        session.setActive(true);
    }

    @Override
    public int onStartCommand(Intent i, int flags, int start) {
        // Android wants the notification even if there's nothing left to show it for.
        startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        String action = i == null ? null : i.getAction();
        if (tab == null) end();
        else if ("toggle".equals(action)) tab.hold(tab.isPlaying());
        else if ("stop".equals(action)) halt();
        else show();
        return START_NOT_STICKY;
    }

    private void halt() {
        WebTab t = tab;
        tab = null;
        if (t != null) t.stopPlaying();
        end();
    }

    private void end() {
        awake.release();
        shown = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        running = null;
    }

    private void show() {
        if (tab == null) return;
        boolean on = tab.isPlaying();
        String title = tab.tab.title(), host = MainActivity.host(tab.tab.url());
        boolean same = shown && on == shownOn && Objects.equals(title, shownTitle) && Objects.equals(host, shownHost);
        shown = true;
        shownOn = on;
        shownTitle = title;
        shownHost = host;
        if (on) {
            // Refresh the timed lock well before it runs out, rather than on every look.
            long now = SystemClock.elapsedRealtime();
            if (!awake.isHeld() || now - awakeAt >= AWAKE_REFRESH) {
                awake.acquire(AWAKE_FOR);
                awakeAt = now;
            }
        } else if (awake.isHeld()) {
            awake.release();
        }
        if (same) return;
        session.setMetadata(new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, host).build());
        session.setPlaybackState(new PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP)
                .setState(on ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, on ? 1 : 0).build());
        getSystemService(NotificationManager.class).notify(ID, notification());
    }

    private Notification notification() {
        boolean on = tab != null && tab.isPlaying();
        return new Notification.Builder(this, App.WORKING).setSmallIcon(R.drawable.ic_drop).setContentTitle(tab == null ? getString(R.string.app_name) : tab.tab.title())
                .setContentText(tab == null ? "" : MainActivity.host(tab.tab.url())).setOngoing(on).setShowWhen(false).setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .addAction(action(on ? R.drawable.ic_pause : R.drawable.ic_play, on ? "Pause" : "Play", "toggle"))
                .addAction(action(R.drawable.ic_stop, "Stop", "stop"))
                .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1)).build();
    }

    private Notification.Action action(int icon, String title, String what) {
        return new Notification.Action.Builder(Icon.createWithResource(this, icon), title,
                PendingIntent.getService(this, what.hashCode(), new Intent(this, PlayService.class).setAction(what), PendingIntent.FLAG_IMMUTABLE)).build();
    }

    @Override
    public void onDestroy() {
        awake.release();
        session.release();
        if (running == this) running = null;
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }
}
