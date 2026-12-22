package org.telegram.messenger;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class CopyCodeReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        SharedConfig.loadConfig();
        if (TelegramMediaSession.isPasscodeLockedStatic()) {
            return;
        }
        String text = intent.getStringExtra("text");
        if (text != null) {
            AndroidUtilities.addToClipboard(text);
        }
    }

}
