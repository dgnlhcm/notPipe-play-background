package io.github.gohoski.notpipe;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import io.github.gohoski.notpipe.api.Manager;
import io.github.gohoski.notpipe.data.VideoInfo;

/**
 * Background audio playback: keeps playing with the screen off and exposes
 * previous / play-pause / next / stop controls in the notification shade and on the lock screen.
 * Requires Android 5.0+ (MediaSession and MediaStyle notifications); see {@link #isSupported()}.
 * Audio-only streams are used when a backend provides them, otherwise the regular 360p stream is
 * played without rendering the video.
 */
public class PlaybackService extends Service {
    private static final String PREFIX = "io.github.gohoski.notpipe.audio.";
    public static final String ACTION_START = PREFIX + "START";
    public static final String ACTION_TOGGLE = PREFIX + "TOGGLE";
    public static final String ACTION_NEXT = PREFIX + "NEXT";
    public static final String ACTION_PREV = PREFIX + "PREV";
    public static final String ACTION_STOP = PREFIX + "STOP";

    public static final String EXTRA_IDS = "ids";
    public static final String EXTRA_TITLES = "titles";
    public static final String EXTRA_CHANNELS = "channels";
    public static final String EXTRA_POSITION = "position";

    private static final int NOTIFICATION_ID = 4242;
    private static final int NETWORK_TIMEOUT = 20000;
    private static final int PREV_RESTART_THRESHOLD = 3000;
    private static final int MAX_QUEUE = 60;
    private static final long PAUSED_STOP_DELAY = 15L * 60L * 1000L;

    // ID of the video the service is playing or has loaded; null when the service is not running
    private static volatile String activeVideoId = null;

    private final List<String> ids = new ArrayList<String>();
    private final List<String> titles = new ArrayList<String>();
    private final List<String> channels = new ArrayList<String>();
    private final List<Integer> history = new ArrayList<Integer>();
    private int index = 0;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaPlayer player;
    private MediaSession session;
    private WifiManager.WifiLock wifiLock;
    private AudioManager audioManager;

    private int generation = 0;
    private boolean prepared = false;
    private boolean playWhenReady = true;
    private boolean buffering = false;
    private boolean ducked = false;
    private boolean pausedByFocusLoss = false;
    private boolean triedVideoFallback = false;
    private boolean noisyRegistered = false;
    private boolean extending = false;
    private boolean foreground = false;

    private final Runnable stopWhenIdle = new Runnable() {
        @Override
        public void run() {
            shutdown();
        }
    };

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            pausePlayback();
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = new AudioManager.OnAudioFocusChangeListener() {
        @Override
        public void onAudioFocusChange(int change) {
            if (change == AudioManager.AUDIOFOCUS_LOSS) {
                pausedByFocusLoss = false;
                pausePlayback();
            } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                if (isPlaying()) {
                    pausedByFocusLoss = true;
                    pausePlayback();
                }
            } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                ducked = true;
                if (player != null) player.setVolume(0.2f, 0.2f);
            } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                if (ducked && player != null) player.setVolume(1f, 1f);
                ducked = false;
                if (pausedByFocusLoss) {
                    pausedByFocusLoss = false;
                    resumePlayback();
                }
            }
        }
    };

    /** True while the service has a queue (playing, paused or loading). */
    public static boolean isActive() {
        return activeVideoId != null;
    }

    /** True if the service is currently handling this exact video. */
    public static boolean isActiveFor(String videoId) {
        return videoId != null && videoId.equals(activeVideoId);
    }

    /** Background audio needs MediaSession and MediaStyle notifications (Android 5.0+). */
    public static boolean isSupported() {
        return NotPipe.SDK >= 21;
    }

    /**
     * Starts (or restarts) background playback of a queue.
     *
     * @param ids video IDs; the first one is played first
     * @param titles titles matching ids
     * @param channels channel names matching ids
     * @param positionMs where to start the first video (the video the user was watching)
     */
    public static void start(Context context, String[] ids, String[] titles, String[] channels, int positionMs) {
        Intent intent = new Intent(context, PlaybackService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_IDS, ids);
        intent.putExtra(EXTRA_TITLES, titles);
        intent.putExtra(EXTRA_CHANNELS, channels);
        intent.putExtra(EXTRA_POSITION, positionMs);
        context.startService(intent);
    }

    /** Stops background playback and removes the notification. */
    public static void stop(Context context) {
        Intent intent = new Intent(context, PlaybackService.class);
        context.stopService(intent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        session = new MediaSession(this, "notPipe");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                resumePlayback();
            }

            @Override
            public void onPause() {
                pausePlayback();
            }

            @Override
            public void onSkipToNext() {
                playNext(false);
            }

            @Override
            public void onSkipToPrevious() {
                playPrevious();
            }

            @Override
            public void onStop() {
                shutdown();
            }

            @Override
            public void onSeekTo(long pos) {
                if (player != null && prepared) {
                    player.seekTo((int) pos);
                    publishState();
                }
            }
        });
        session.setActive(true);
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL, "notPipe");
                wifiLock.setReferenceCounted(false);
            }
        } catch (Exception ignored) {
            wifiLock = null;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) {
            shutdown();
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (ACTION_START.equals(action)) {
            handleStart(intent);
            return START_NOT_STICKY;
        }
        if (ids.isEmpty()) {
            shutdown();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE.equals(action)) {
            if (isPlaying() || (playWhenReady && !prepared)) pausePlayback(); else resumePlayback();
        } else if (ACTION_NEXT.equals(action)) {
            playNext(false);
        } else if (ACTION_PREV.equals(action)) {
            playPrevious();
        } else if (ACTION_STOP.equals(action)) {
            shutdown();
        }
        return START_NOT_STICKY;
    }

    private void handleStart(Intent intent) {
        String[] newIds = intent.getStringArrayExtra(EXTRA_IDS);
        String[] newTitles = intent.getStringArrayExtra(EXTRA_TITLES);
        String[] newChannels = intent.getStringArrayExtra(EXTRA_CHANNELS);
        int position = intent.getIntExtra(EXTRA_POSITION, 0);
        if (newIds == null || newIds.length == 0) {
            shutdown();
            return;
        }
        ids.clear();
        titles.clear();
        channels.clear();
        history.clear();
        int count = Math.min(newIds.length, MAX_QUEUE);
        for (int i = 0; i < count; i++) {
            ids.add(newIds[i]);
            titles.add(newTitles != null && i < newTitles.length && newTitles[i] != null ? newTitles[i] : "");
            channels.add(newChannels != null && i < newChannels.length && newChannels[i] != null ? newChannels[i] : "");
        }
        index = 0;
        playWhenReady = true;
        loadCurrent(position, true);
    }

    private void loadCurrent(final int startMs, final boolean audioOnly) {
        final int gen = ++generation;
        handler.removeCallbacks(stopWhenIdle);
        releasePlayer();
        prepared = false;
        buffering = true;
        triedVideoFallback = !audioOnly;
        publishMetadata(0);
        publishState();
        enterForeground();

        final String id = ids.get(index);
        activeVideoId = id;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String url = null;
                try {
                    File cached = VideoStorage.getVideoFile(PlaybackService.this, id);
                    if (cached.exists() && cached.length() > 0) {
                        url = cached.getAbsolutePath();
                    } else {
                        url = Manager.getInstance().getAudioUrl(id, NETWORK_TIMEOUT, audioOnly);
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
                final String resolved = url;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != generation) return;
                        if (resolved == null || resolved.length() == 0) {
                            onPlaybackFailed();
                        } else {
                            startPlayer(resolved, startMs);
                        }
                    }
                });
            }
        }).start();
    }

    private void startPlayer(String url, final int startMs) {
        final int gen = generation;
        try {
            MediaPlayer mp = new MediaPlayer();
            player = mp;
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            if (url.startsWith("/")) {
                mp.setDataSource(url);
            } else {
                mp.setDataSource(this, Uri.parse(url));
            }
            mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer p) {
                    if (gen != generation || p != player) return;
                    prepared = true;
                    buffering = false;
                    if (startMs > 0) p.seekTo(startMs);
                    publishMetadata(p.getDuration());
                    if (playWhenReady) {
                        resumePlayback();
                    } else {
                        publishState();
                    }
                }
            });
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer p) {
                    if (gen != generation || p != player) return;
                    playNext(true);
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer p, int what, int extra) {
                    if (gen != generation || p != player) return true;
                    if (!triedVideoFallback) {
                        loadCurrent(prepared ? p.getCurrentPosition() : startMs, false);
                    } else {
                        onPlaybackFailed();
                    }
                    return true;
                }
            });
            mp.prepareAsync();
        } catch (Exception e) {
            e.printStackTrace();
            if (!triedVideoFallback) {
                loadCurrent(startMs, false);
            } else {
                onPlaybackFailed();
            }
        }
    }

    private void onPlaybackFailed() {
        releasePlayer();
        prepared = false;
        buffering = false;
        playWhenReady = false;
        Toast.makeText(this, R.string.audio_error, Toast.LENGTH_SHORT).show();
        publishState();
        updateNotification();
        scheduleIdleStop();
    }

    private boolean isPlaying() {
        try {
            return player != null && prepared && player.isPlaying();
        } catch (Exception e) {
            return false;
        }
    }

    private void resumePlayback() {
        playWhenReady = true;
        handler.removeCallbacks(stopWhenIdle);
        if (player == null) {
            if (!ids.isEmpty()) loadCurrent(0, true);
            return;
        }
        if (!prepared) {
            publishState();
            updateNotification();
            return;
        }
        if (audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            return;
        }
        try {
            player.start();
        } catch (Exception e) {
            e.printStackTrace();
            return;
        }
        if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        if (!noisyRegistered) {
            registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
            noisyRegistered = true;
        }
        publishState();
        updateNotification();
    }

    private void pausePlayback() {
        playWhenReady = false;
        try {
            if (player != null && prepared && player.isPlaying()) player.pause();
        } catch (Exception e) {
            e.printStackTrace();
        }
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (noisyRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (Exception ignored) {}
            noisyRegistered = false;
        }
        publishState();
        updateNotification();
        scheduleIdleStop();
    }

    private void scheduleIdleStop() {
        handler.removeCallbacks(stopWhenIdle);
        handler.postDelayed(stopWhenIdle, PAUSED_STOP_DELAY);
    }

    /**
     * Skips to the next queue item. When the queue is exhausted, it is extended with the related
     * videos of the last item (like autoplay); if there are none, playback ends.
     */
    private void playNext(boolean fromCompletion) {
        if (ids.isEmpty()) return;
        if (index + 1 < ids.size()) {
            history.add(index);
            index++;
            playWhenReady = true;
            loadCurrent(0, true);
            return;
        }
        if (extending) return;
        extending = true;
        final int gen = generation;
        final String lastId = ids.get(ids.size() - 1);
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<VideoInfo> related = null;
                try {
                    related = Manager.getInstance().getMetadata().getRelated(lastId);
                } catch (Exception e) {
                    e.printStackTrace();
                }
                final List<VideoInfo> result = related;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        extending = false;
                        if (gen != generation) return;
                        boolean added = false;
                        for (int i = 0; result != null && i < result.size() && ids.size() < MAX_QUEUE; i++) {
                            VideoInfo v = result.get(i);
                            if (v == null || v.id == null || ids.contains(v.id)) continue;
                            ids.add(v.id);
                            titles.add(v.title != null ? v.title : "");
                            channels.add(v.channel != null ? v.channel : "");
                            added = true;
                        }
                        if (added) {
                            history.add(index);
                            index++;
                            playWhenReady = true;
                            loadCurrent(0, true);
                        } else {
                            pausePlayback();
                        }
                    }
                });
            }
        }).start();
    }

    private void playPrevious() {
        if (player != null && prepared) {
            try {
                if (player.getCurrentPosition() > PREV_RESTART_THRESHOLD || history.isEmpty()) {
                    player.seekTo(0);
                    publishState();
                    return;
                }
            } catch (Exception ignored) {}
        }
        if (history.isEmpty()) return;
        index = history.remove(history.size() - 1);
        playWhenReady = true;
        loadCurrent(0, true);
    }

    private void releasePlayer() {
        if (player != null) {
            MediaPlayer old = player;
            player = null;
            try {
                old.setOnPreparedListener(null);
                old.setOnCompletionListener(null);
                old.setOnErrorListener(null);
                old.reset();
                old.release();
            } catch (Exception ignored) {}
        }
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
    }

    private void shutdown() {
        generation++;
        handler.removeCallbacks(stopWhenIdle);
        releasePlayer();
        if (noisyRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (Exception ignored) {}
            noisyRegistered = false;
        }
        try {
            audioManager.abandonAudioFocus(focusListener);
        } catch (Exception ignored) {}
        ids.clear();
        activeVideoId = null;
        stopForeground(true);
        foreground = false;
        stopSelf();
    }

    @Override
    public void onDestroy() {
        activeVideoId = null;
        generation++;
        handler.removeCallbacksAndMessages(null);
        releasePlayer();
        if (noisyRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (Exception ignored) {}
            noisyRegistered = false;
        }
        try {
            audioManager.abandonAudioFocus(focusListener);
        } catch (Exception ignored) {}
        if (session != null) {
            session.setActive(false);
            session.release();
            session = null;
        }
        super.onDestroy();
    }

    private void publishMetadata(int durationMs) {
        if (session == null || index >= ids.size()) return;
        MediaMetadata.Builder b = new MediaMetadata.Builder();
        b.putString(MediaMetadata.METADATA_KEY_TITLE, titles.get(index));
        b.putString(MediaMetadata.METADATA_KEY_ARTIST, channels.get(index));
        if (durationMs > 0) b.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs);
        session.setMetadata(b.build());
    }

    private void publishState() {
        if (session == null) return;
        int state;
        if (buffering || (player != null && !prepared)) {
            state = PlaybackState.STATE_BUFFERING;
        } else if (isPlaying()) {
            state = PlaybackState.STATE_PLAYING;
        } else {
            state = PlaybackState.STATE_PAUSED;
        }
        long position = 0;
        try {
            if (player != null && prepared) position = player.getCurrentPosition();
        } catch (Exception ignored) {}
        PlaybackState.Builder b = new PlaybackState.Builder();
        b.setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_STOP);
        b.setState(state, position, state == PlaybackState.STATE_PLAYING ? 1f : 0f);
        session.setPlaybackState(b.build());
    }

    private PendingIntent servicePendingIntent(String action, int requestCode) {
        Intent intent = new Intent(this, PlaybackService.class);
        intent.setAction(action);
        return PendingIntent.getService(this, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification buildNotification() {
        boolean showPause = isPlaying() || (playWhenReady && !prepared);
        String title = index < titles.size() ? titles.get(index) : "";
        String channel = index < channels.size() ? channels.get(index) : "";

        Intent open = new Intent(this, VideoActivity.class);
        open.putExtra("ID", index < ids.size() ? ids.get(index) : "");
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openIntent = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder b = new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.stat_sys_headset);
        b.setContentTitle(title);
        b.setContentText(channel);
        b.setContentIntent(openIntent);
        b.setOngoing(true);
        b.setShowWhen(false);
        b.setVisibility(Notification.VISIBILITY_PUBLIC);
        b.addAction(android.R.drawable.ic_media_previous, getString(R.string.audio_previous),
                servicePendingIntent(ACTION_PREV, 1));
        if (showPause) {
            b.addAction(android.R.drawable.ic_media_pause, getString(R.string.audio_pause),
                    servicePendingIntent(ACTION_TOGGLE, 2));
        } else {
            b.addAction(android.R.drawable.ic_media_play, getString(R.string.audio_play),
                    servicePendingIntent(ACTION_TOGGLE, 2));
        }
        b.addAction(android.R.drawable.ic_media_next, getString(R.string.audio_next),
                servicePendingIntent(ACTION_NEXT, 3));
        b.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.audio_stop),
                servicePendingIntent(ACTION_STOP, 4));
        Notification.MediaStyle style = new Notification.MediaStyle();
        style.setMediaSession(session.getSessionToken());
        style.setShowActionsInCompactView(0, 1, 2);
        b.setStyle(style);
        return b.build();
    }

    private void enterForeground() {
        startForeground(NOTIFICATION_ID, buildNotification());
        foreground = true;
    }

    private void updateNotification() {
        if (!foreground || ids.isEmpty()) return;
        try {
            ((android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE))
                    .notify(NOTIFICATION_ID, buildNotification());
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
