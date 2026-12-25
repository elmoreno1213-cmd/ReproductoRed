package com.hyperv.djremoto;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.media.VolumeProvider;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MediaControlService extends Service {
    static final String ACTION_START = "com.hyperv.djremoto.action.START_MEDIA_CONTROLS";
    static final String EXTRA_SERVER_URL = "serverUrl";
    static final String PREFERENCES = "media_control_service";
    static final String PLAYBACK_SOURCE = "playback_source";
    static final String SOURCE_AUTO = "auto";
    static final String SOURCE_LOCAL = "local";
    static final String SOURCE_PC = "pc";

    static final String ACTION_TOGGLE = "com.hyperv.djremoto.action.TOGGLE";
    static final String ACTION_PLAY = "com.hyperv.djremoto.action.PLAY";
    static final String ACTION_PAUSE = "com.hyperv.djremoto.action.PAUSE";
    static final String ACTION_PREVIOUS = "com.hyperv.djremoto.action.PREVIOUS";
    static final String ACTION_NEXT = "com.hyperv.djremoto.action.NEXT";
    static final String ACTION_VOLUME_DOWN = "com.hyperv.djremoto.action.VOLUME_DOWN";
    static final String ACTION_VOLUME_UP = "com.hyperv.djremoto.action.VOLUME_UP";
    private static final String CHANNEL_ID = "dj_remote_controls";
    private static final String TAG = "DJRemoteControls";
    private static final int NOTIFICATION_ID = 8766;
    private static final int MAX_FAILURES = 5;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService poller = Executors.newSingleThreadExecutor();
    private final ExecutorService commands = Executors.newSingleThreadExecutor();
    private final AtomicBoolean polling = new AtomicBoolean();
    private volatile String serverUrl;
    private volatile String verifiedUrl;
    private String notificationSignature = "";
    private long notifiedAt;
    private boolean destroyed;
    private volatile boolean playingNow;
    private volatile JSONObject currentState;
    private MediaSession mediaSession;
    private VolumeProvider volumeProvider;
    private int failedPolls;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            if (serverUrl != null && polling.compareAndSet(false, true)) {
                poller.execute(() -> {
                    try {
                        JSONObject state = request("/api/state", null);
                        failedPolls = 0;
                        currentState = state;
                        handler.post(() -> updateMediaNotification(state));
                    } catch (Exception exception) {
                        Log.w(TAG, "No se pudo actualizar el control multimedia remoto.", exception);
                        if (++failedPolls >= MAX_FAILURES)
                            handler.post(MediaControlService.this::stopForConnectionLoss);
                    } finally {
                        polling.set(false);
                    }
                });
            }
            handler.postDelayed(this, playingNow ? 2000 : 4000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        ServerClient.initialize(this);
        createNotificationChannel();
        mediaSession = new MediaSession(this, TAG);
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                Log.i(TAG, "La sesión multimedia recibió Reproducir.");
                setPlayback(true);
            }

            @Override
            public void onPause() {
                Log.i(TAG, "La sesión multimedia recibió Pausar.");
                setPlayback(false);
            }

            @Override
            public void onSkipToPrevious() {
                Log.i(TAG, "La sesión multimedia recibió Anterior.");
                sendCommand("previous", null);
            }

            @Override
            public void onSkipToNext() {
                Log.i(TAG, "La sesión multimedia recibió Siguiente.");
                sendCommand("next", null);
            }

            @Override
            public void onSeekTo(long position) {
                try {
                    sendCommand("seek", new JSONObject().put(
                            "positionSeconds", position / 1000.0));
                } catch (org.json.JSONException exception) {
                    Log.e(TAG, "No se pudo preparar el salto de posición.", exception);
                }
            }
        });
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS |
                MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        Intent mediaButtonIntent = new Intent(Intent.ACTION_MEDIA_BUTTON)
                .setComponent(new ComponentName(this, MediaControlReceiver.class));
        int mediaButtonFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31)
            mediaButtonFlags |= PendingIntent.FLAG_MUTABLE;
        mediaSession.setMediaButtonReceiver(
                PendingIntent.getBroadcast(this, 6, mediaButtonIntent, mediaButtonFlags));
        volumeProvider = new VolumeProvider(
                VolumeProvider.VOLUME_CONTROL_ABSOLUTE, 100, 0) {
            @Override
            public void onAdjustVolume(int direction) {
                if (direction != 0) {
                    Log.i(TAG, "Botón de volumen remoto: " + direction);
                    adjustSystemVolume(direction > 0 ? 5 : -5);
                }
            }

            @Override
            public void onSetVolumeTo(int volume) {
                Log.i(TAG, "Volumen remoto solicitado: " + volume);
                setSystemVolume(Math.max(0, Math.min(100, volume)));
            }
        };
        mediaSession.setPlaybackToRemote(volumeProvider);
        mediaSession.setActive(true);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_START.equals(intent.getAction())) {
            serverUrl = intent.getStringExtra(EXTRA_SERVER_URL);
            if (serverUrl != null)
                getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
                        .putString(EXTRA_SERVER_URL, serverUrl).apply();
        } else if (serverUrl == null) {
            serverUrl = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
                    .getString(EXTRA_SERVER_URL, null);
        }

        if (serverUrl == null || ServerClient.token(this).isEmpty()) {
            // A service started in the foreground must show its notification before stopping.
            startInForeground();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        startInForeground();
        notificationSignature = "";
        if (intent != null) {
            if (ACTION_TOGGLE.equals(intent.getAction()))
                sendCommand("toggle", null);
            else if (ACTION_PLAY.equals(intent.getAction()))
                setPlayback(true);
            else if (ACTION_PAUSE.equals(intent.getAction()))
                setPlayback(false);
            else if (ACTION_PREVIOUS.equals(intent.getAction()))
                sendCommand("previous", null);
            else if (ACTION_NEXT.equals(intent.getAction()))
                sendCommand("next", null);
            else if (ACTION_VOLUME_DOWN.equals(intent.getAction()))
                adjustSystemVolume(-5);
            else if (ACTION_VOLUME_UP.equals(intent.getAction()))
                adjustSystemVolume(5);
        }
        handler.removeCallbacks(refresh);
        handler.post(refresh);
        return START_STICKY;
    }

    private void startInForeground() {
        Notification notification = buildNotification(currentState);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26)
            return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Controles de DJ Remoto", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Controles persistentes para el audio del PC.");
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    private void updateMediaNotification(JSONObject state) {
        if (destroyed)
            return;
        currentState = state;
        boolean pcMedia = usesPcPlayback(state);
        JSONObject session = pcMedia ? state.optJSONObject("pcMedia") : null;
        String title = pcMedia
                ? session.optString("title", "")
                : getLocalTrackTitle(state);
        String artist = pcMedia
                ? session.optString("artist", "")
                : "Biblioteca de DJ Remoto";
        String source = pcMedia ? session.optString("source", "") : "Audio del PC";
        boolean playing = pcMedia
                ? session.optBoolean("playing", false)
                : state.optBoolean("playing", false);
        double position = pcMedia
                ? session.optDouble("positionSeconds", 0)
                : state.optDouble("positionSeconds", 0);
        double duration = pcMedia
                ? session.optDouble("durationSeconds", 0)
                : state.optDouble("durationSeconds", 0);
        boolean canSeek = pcMedia
                ? session.optBoolean("canSeek", false)
                : duration > 0;

        JSONObject systemVolume = state.optJSONObject("systemVolume");
        if (volumeProvider != null && systemVolume != null &&
                systemVolume.optBoolean("available", false)) {
            volumeProvider.setCurrentVolume((int) Math.round(Math.max(0, Math.min(100,
                    systemVolume.optDouble("volumePercent", 0)))));
        }
        playingNow = playing;
        // Rebuilding metadata and the notification on every poll wastes battery; refresh on changes.
        String signature = title + '|' + artist + '|' + source + '|' + playing + '|' + duration;
        boolean changed = !signature.equals(notificationSignature);
        if (changed) {
            notificationSignature = signature;
            mediaSession.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE,
                            title.isEmpty() ? "DJ Remoto" : title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST,
                            artist.isEmpty() ? source : artist + " · " + source)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, (long) (duration * 1000))
                    .build());
        }
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE |
                PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT |
                PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        if (canSeek)
            actions |= PlaybackState.ACTION_SEEK_TO;
        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        (long) (position * 1000), playing ? 1f : 0f)
                .build());

        long now = System.currentTimeMillis();
        if (changed || now - notifiedAt > 10000) {
            notifiedAt = now;
            getSystemService(NotificationManager.class)
                    .notify(NOTIFICATION_ID, buildNotification(state));
        }
    }

    private Notification buildNotification(JSONObject state) {
        boolean pcMedia = usesPcPlayback(state);
        JSONObject session = pcMedia && state != null ? state.optJSONObject("pcMedia") : null;
        boolean playing = pcMedia
                ? session.optBoolean("playing", false)
                : state != null && state.optBoolean("playing", false);
        String title = pcMedia
                ? session.optString("title", "Audio del PC")
                : getLocalTrackTitle(state);
        if (title.isEmpty())
            title = "DJ Remoto conectado";
        String source = pcMedia ? session.optString("source", "Audio del PC")
                : "Cola de DJ Remoto";

        Intent openApp = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, openApp, pendingIntentFlags());

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_notification_dj)
                .setContentTitle(title)
                .setContentText(source)
                .setContentIntent(contentIntent)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setShowWhen(false)
                .addAction(android.R.drawable.ic_media_previous, "Anterior",
                        serviceAction(ACTION_PREVIOUS, 1))
                .addAction(playing ? android.R.drawable.ic_media_pause :
                                android.R.drawable.ic_media_play,
                        playing ? "Pausar" : "Reproducir", serviceAction(ACTION_TOGGLE, 2))
                .addAction(android.R.drawable.ic_media_next, "Siguiente",
                        serviceAction(ACTION_NEXT, 3))
                .addAction(R.drawable.ic_volume_down, "Volumen -",
                        serviceAction(ACTION_VOLUME_DOWN, 4))
                .addAction(R.drawable.ic_volume_up, "Volumen +",
                        serviceAction(ACTION_VOLUME_UP, 5))
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(mediaSession.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));
        return builder.build();
    }

    private PendingIntent serviceAction(String action, int requestCode) {
        Intent intent = new Intent(this, MediaControlReceiver.class).setAction(action);
        return PendingIntent.getBroadcast(this, requestCode, intent, pendingIntentFlags());
    }

    private int pendingIntentFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT |
                (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
    }

    private void setPlayback(boolean play) {
        if (serverUrl == null)
            return;
        commands.execute(() -> {
            try {
                JSONObject state = request("/api/state", null);
                currentState = state;
                boolean pcMedia = usesPcPlayback(state);
                JSONObject session = state.optJSONObject("pcMedia");
                boolean currentlyPlaying = pcMedia && session != null
                        ? session.optBoolean("playing", false)
                        : state.optBoolean("playing", false);
                if (play != currentlyPlaying) {
                    String path = pcMedia ? "/api/system/toggle" : "/api/toggle";
                    state = request(path, new JSONObject());
                    currentState = state;
                }
                JSONObject updated = state;
                handler.post(() -> updateMediaNotification(updated));
            } catch (Exception exception) {
                Log.w(TAG, "No se pudo cambiar la reproducción desde los controles multimedia.",
                        exception);
            }
        });
    }

    private void sendCommand(String action, JSONObject body) {
        if (serverUrl == null)
            return;
        commands.execute(() -> {
            try {
                currentState = request("/api/state", null);
                boolean pcMedia = usesPcPlayback(currentState);
                String path;
                if (pcMedia) {
                    path = "/api/system/" + action;
                } else {
                    path = "/api/" + action;
                }
                JSONObject response = request(path,
                        body == null ? new JSONObject() : body);
                currentState = response;
                handler.post(() -> updateMediaNotification(response));
            } catch (Exception exception) {
                Log.w(TAG, "No se pudo ejecutar el control remoto: " + action, exception);
            }
        });
    }

    private void adjustSystemVolume(double amount) {
        commands.execute(() -> {
            try {
                JSONObject body = new JSONObject().put("deltaPercent", amount);
                JSONObject response = request("/api/system/volume/adjust", body);
                updateFromCommand(response);
            } catch (Exception exception) {
                Log.w(TAG, "No se pudo cambiar el volumen del PC desde la notificación.", exception);
            }
        });
    }

    private void setSystemVolume(double volumePercent) {
        commands.execute(() -> {
            try {
                JSONObject body = new JSONObject().put("volumePercent", volumePercent);
                JSONObject response = request("/api/system/volume", body);
                updateFromCommand(response);
            } catch (Exception exception) {
                Log.w(TAG, "No se pudo fijar el volumen del PC desde Android.", exception);
            }
        });
    }

    private void updateFromCommand(JSONObject state) {
        currentState = state;
        handler.post(() -> updateMediaNotification(state));
    }

    private JSONObject request(String path, JSONObject body) throws Exception {
        String base = serverUrl;
        String token = ServerClient.token(this);
        if (!base.equals(verifiedUrl)) {
            ServerClient.verify(base, token);
            verifiedUrl = base;
        }
        HttpURLConnection connection = null;
        try {
            connection = ServerClient.open(base, path, token);
            connection.setConnectTimeout(4000);
            connection.setReadTimeout(5000);
            connection.setRequestMethod(body == null ? "GET" : "POST");
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            return ServerClient.readJson(connection);
        } catch (IOException exception) {
            verifiedUrl = null;
            throw exception;
        } finally {
            if (connection != null)
                connection.disconnect();
        }
    }

    private boolean isPcMediaActive(JSONObject state) {
        JSONObject media = state == null ? null : state.optJSONObject("pcMedia");
        return media != null && media.optBoolean("available", false);
    }

    private boolean usesPcPlayback(JSONObject state) {
        if (!isPcMediaActive(state))
            return false;
        String source = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
                .getString(PLAYBACK_SOURCE, SOURCE_AUTO);
        if (SOURCE_PC.equals(source))
            return true;
        if (SOURCE_LOCAL.equals(source))
            return false;
        JSONObject media = state.optJSONObject("pcMedia");
        return media.optBoolean("playing", false) ||
                !state.optBoolean("playing", false);
    }

    private String getLocalTrackTitle(JSONObject state) {
        if (state == null)
            return "";
        JSONArray tracks = state.optJSONArray("tracks");
        int index = state.optInt("currentIndex", -1);
        if (tracks == null || index < 0 || index >= tracks.length())
            return "";
        JSONObject track = tracks.optJSONObject(index);
        return track == null ? "" : track.optString("name", "");
    }

    private void stopForConnectionLoss() {
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        handler.removeCallbacksAndMessages(null);
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
        }
        poller.shutdownNow();
        commands.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
