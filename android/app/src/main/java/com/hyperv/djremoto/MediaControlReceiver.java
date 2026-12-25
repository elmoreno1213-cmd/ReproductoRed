package com.hyperv.djremoto;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Parcelable;
import android.util.Log;
import android.view.KeyEvent;

public final class MediaControlReceiver extends BroadcastReceiver {
    private static final String TAG = "DJRemoteControls";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_MEDIA_BUTTON.equals(action)) {
            KeyEvent event = getKeyEvent(intent);
            if (event == null || event.getAction() != KeyEvent.ACTION_DOWN)
                return;
            action = actionFor(event.getKeyCode());
            if (action == null)
                return;
        } else if (action == null ||
                !action.startsWith("com.hyperv.djremoto.action.")) {
            return;
        }

        Log.i(TAG, "Botón multimedia recibido: " + action);
        Intent service = new Intent(context, MediaControlService.class).setAction(action);
        if (Build.VERSION.SDK_INT >= 26)
            context.startForegroundService(service);
        else
            context.startService(service);
    }

    private static KeyEvent getKeyEvent(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33)
            return intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class);
        @SuppressWarnings("deprecation")
        Parcelable event = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        return event instanceof KeyEvent ? (KeyEvent) event : null;
    }

    private static String actionFor(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                return MediaControlService.ACTION_PLAY;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                return MediaControlService.ACTION_PAUSE;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                return MediaControlService.ACTION_TOGGLE;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                return MediaControlService.ACTION_NEXT;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                return MediaControlService.ACTION_PREVIOUS;
            default:
                return null;
        }
    }
}
