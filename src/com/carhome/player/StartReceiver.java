package com.carhome.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Wakes the music service when the unit boots or a USB drive is mounted. */
public class StartReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_MEDIA_MOUNTED.equals(action)) {
            MusicService.start(context, MusicService.ACTION_MOUNTED);
        } else {
            MusicService.start(context, MusicService.ACTION_FORCE_RESUME);
        }
    }
}
