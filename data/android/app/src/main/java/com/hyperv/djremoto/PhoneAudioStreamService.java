package com.hyperv.djremoto;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class PhoneAudioStreamService extends Service {
    static final String ACTION_START = "com.hyperv.djremoto.action.START_PHONE_AUDIO";
    static final String ACTION_STOP = "com.hyperv.djremoto.action.STOP_PHONE_AUDIO";
    static final String EXTRA_RESULT_CODE = "projectionResultCode";
    static final String EXTRA_PROJECTION_DATA = "projectionData";
    static final String EXTRA_SERVER_URL = "phoneAudioServerUrl";

    private static final String TAG = "DJPhoneAudio";
    private static final String CHANNEL_ID = "dj_phone_audio";
    private static final int NOTIFICATION_ID = 8767;
    private static final int SAMPLE_RATE = 48000;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile boolean stopRequested;
    private MediaProjection projection;
    private AudioRecord recorder;
    private HttpURLConnection connection;

    static volatile boolean isRunning;

    @Override
    public void onCreate() {
        super.onCreate();
        ServerClient.initialize(this);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Audio del móvil al PC", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Envía el audio multimedia del móvil al PC.");
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (ACTION_STOP.equals(intent == null ? null : intent.getAction())) {
            stopStreaming("Transmisión detenida desde la notificación.");
            return START_NOT_STICKY;
        }
        if (intent == null || Build.VERSION.SDK_INT < 29) {
            stopSelf();
            return START_NOT_STICKY;
        }

        String serverUrl = intent.getStringExtra(EXTRA_SERVER_URL);
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent projectionData = getProjectionData(intent);
        if (serverUrl == null || projectionData == null ||
                !running.compareAndSet(false, true)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        startInForeground();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notifyError("Falta conceder el permiso de audio del móvil.");
            stopStreaming(null);
            return START_NOT_STICKY;
        }
        MediaProjectionManager manager =
                getSystemService(MediaProjectionManager.class);
        projection = manager.getMediaProjection(resultCode, projectionData);
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                stopStreaming("La captura del sistema se detuvo.");
            }
        }, null);

        try {
            AudioPlaybackCaptureConfiguration capture =
                    new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build();
            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build();
            int bufferSize = Math.max(
                    AudioRecord.getMinBufferSize(
                            SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO,
                            AudioFormat.ENCODING_PCM_16BIT) * 2,
                    16384);
            recorder = new AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setAudioPlaybackCaptureConfig(capture)
                    .setBufferSizeInBytes(bufferSize)
                    .build();
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED)
                throw new IllegalStateException(
                        "Android no permitió inicializar la captura de audio.");
        } catch (Exception exception) {
            Log.w(TAG, "No se pudo iniciar la captura de audio interno.", exception);
            notifyError("La app que reproduce audio no permite capturarlo (DRM o protección del sistema).");
            stopStreaming(null);
            return START_NOT_STICKY;
        }

        isRunning = true;
        String targetUrl = serverUrl;
        worker.execute(() -> streamAudio(targetUrl));
        return START_NOT_STICKY;
    }

    private void streamAudio(String serverUrl) {
        try {
            String token = ServerClient.token(this);
            ServerClient.verify(serverUrl, token);
            connection = ServerClient.open(
                    serverUrl, "/api/audio/stream", token);
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(0);
            connection.setRequestProperty("Content-Type", "audio/l16; rate=48000; channels=2");
            connection.setDoOutput(true);
            connection.setChunkedStreamingMode(16384);

            try (OutputStream output = connection.getOutputStream()) {
                recorder.startRecording();
                byte[] buffer = new byte[16384];
                long silentSince = 0;
                while (!stopRequested) {
                    int count = recorder.read(buffer, 0, buffer.length);
                    if (count > 0) {
                        output.write(buffer, 0, count);
                        boolean hasSignal = false;
                        for (int i = 0; i < count; i++) {
                            if (buffer[i] != 0) {
                                hasSignal = true;
                                break;
                            }
                        }
                        if (hasSignal) {
                            silentSince = 0;
                        } else if (silentSince == 0) {
                            silentSince = System.currentTimeMillis();
                        } else if (System.currentTimeMillis() - silentSince > 5000) {
                            notifyError(
                                    "Android no entregó señal de audio. La app fuente puede usar DRM; "
                                            + "prueba otra reproducción.");
                            stopRequested = true;
                        }
                    } else if (count != 0) {
                        throw new IOException("Android dejó de suministrar audio: " + count);
                    } else {
                        Thread.sleep(10);
                    }
                }
                output.flush();
            }
        } catch (Exception exception) {
            if (!stopRequested) {
                Log.w(TAG, "La transmisión del audio del móvil terminó.", exception);
                notifyError("La app protegió su audio o se perdió la conexión con el PC.");
            }
        } finally {
            stopStreaming(null);
        }
    }

    private void startInForeground() {
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private Notification buildNotification() {
        Intent openApp = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent open = PendingIntent.getActivity(
                this, 10, openApp, pendingFlags());
        Intent stopIntent = new Intent(this, PhoneAudioStreamService.class)
                .setAction(ACTION_STOP);
        PendingIntent stop = PendingIntent.getService(
                this, 11, stopIntent, pendingFlags());
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_notification_dj)
                .setContentTitle("Audio del móvil")
                .setContentText("El audio permitido por Android se está enviando al PC.")
                .setContentIntent(open)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .addAction(android.R.drawable.ic_media_pause, "Detener", stop);
        return builder.build();
    }

    private int pendingFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT |
                (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
    }

    private Intent getProjectionData(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33)
            return intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent.class);
        @SuppressWarnings("deprecation")
        Intent data = intent.getParcelableExtra(EXTRA_PROJECTION_DATA);
        return data;
    }

    private void stopStreaming(String message) {
        if (!running.compareAndSet(true, false)) {
            stopSelf();
            return;
        }
        stopRequested = true;
        try {
            if (recorder != null && recorder.getState() == AudioRecord.STATE_INITIALIZED)
                recorder.stop();
        } catch (IllegalStateException ignored) { }
        if (connection != null)
            connection.disconnect();
        if (projection != null)
            projection.stop();
        if (message != null)
            Log.i(TAG, message);
        isRunning = false;
        stopForeground(true);
        stopSelf();
    }

    private void notifyError(String message) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        getSystemService(NotificationManager.class).notify(
                NOTIFICATION_ID + 1,
                builder.setSmallIcon(R.drawable.ic_notification_dj)
                        .setContentTitle("No se pudo enviar el audio")
                        .setContentText(message)
                        .setAutoCancel(true)
                        .build());
    }

    @Override
    public void onDestroy() {
        stopRequested = true;
        if (recorder != null)
            recorder.release();
        if (projection != null)
            projection.stop();
        if (connection != null)
            connection.disconnect();
        isRunning = false;
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
