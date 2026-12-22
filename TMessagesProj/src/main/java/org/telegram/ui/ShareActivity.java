/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FdbConfig;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.FlagSecureReason;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.TelegramMediaSession;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.ShareAlert;

public class ShareActivity extends Activity {

    private Dialog visibleDialog;
    private FlagSecureReason flagSecureReason;
    private FlagSecureReason dialogFlagSecureReason;

    private boolean shouldEnforceFlagSecure() {
        int acc = UserConfig.isValidAccount(UserConfig.selectedAccount) ? UserConfig.selectedAccount : 0;
        return !AndroidUtilities.allowScreenCapture() || FdbConfig.getInstance(acc).isGlobalProtectContent();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ApplicationLoader.postInitApplication();
        AndroidUtilities.checkDisplaySize(this, getResources().getConfiguration());
        AndroidUtilities.setPreferredMaxRefreshRate(getWindow());
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setTheme(R.style.Theme_TMessages_Transparent);
        super.onCreate(savedInstanceState);
        if (TelegramMediaSession.isPasscodeLockedStatic()) {
            finish();
            return;
        }
        if (getWindow() != null) {
            flagSecureReason = new FlagSecureReason(getWindow(), this::shouldEnforceFlagSecure);
            flagSecureReason.attach();
            flagSecureReason.invalidate();
        }
        setContentView(new View(this), new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        Intent intent = getIntent();
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction()) || intent.getData() == null) {
            finish();
            return;
        }
        Uri data = intent.getData();
        String scheme = data.getScheme();
        String url = data.toString();
        String hash = data.getQueryParameter("hash");
        if (!"tgb".equals(scheme) || !url.toLowerCase().startsWith("tgb://share_game_score") || TextUtils.isEmpty(hash)) {
            finish();
            return;
        }

        SharedPreferences sharedPreferences = ApplicationLoader.applicationContext.getSharedPreferences("botshare", Activity.MODE_PRIVATE);
        String message = sharedPreferences.getString(hash + "_m", null);
        if (TextUtils.isEmpty(message)) {
            finish();
            return;
        }
        SerializedData serializedData = new SerializedData(Utilities.hexToBytes(message));
        TLRPC.Message mess = TLRPC.Message.TLdeserialize(serializedData, serializedData.readInt32(false), false);
        if (mess == null) {
            finish();
            return;
        }
        mess.readAttachPath(serializedData, 0);
        serializedData.cleanup();
        String link = sharedPreferences.getString(hash + "_link", null);
        MessageObject messageObject = new MessageObject(UserConfig.selectedAccount, mess, false, true);
        messageObject.messageOwner.with_my_score = true;

        try {
            visibleDialog = ShareAlert.createShareAlert(this, messageObject, null, false, link, false);
            visibleDialog.setCanceledOnTouchOutside(true);
            visibleDialog.setOnDismissListener(dialog -> {
                if (dialogFlagSecureReason != null) {
                    dialogFlagSecureReason.detach();
                    dialogFlagSecureReason = null;
                }
                if (!isFinishing()) {
                    finish();
                }
                visibleDialog = null;
            });
            if (visibleDialog.getWindow() != null) {
                dialogFlagSecureReason = new FlagSecureReason(visibleDialog.getWindow(), this::shouldEnforceFlagSecure);
                dialogFlagSecureReason.attach();
                dialogFlagSecureReason.invalidate();
            }
            visibleDialog.show();
        } catch (Exception e) {
            FileLog.e(e);
            finish();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (TelegramMediaSession.isPasscodeLockedStatic()) {
            finish();
            return;
        }
        if (flagSecureReason != null) {
            flagSecureReason.invalidate();
        }
        if (dialogFlagSecureReason != null) {
            dialogFlagSecureReason.invalidate();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        try {
            if (visibleDialog != null && visibleDialog.isShowing()) {
                visibleDialog.dismiss();
                visibleDialog = null;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    @Override
    protected void onDestroy() {
        if (dialogFlagSecureReason != null) {
            dialogFlagSecureReason.detach();
            dialogFlagSecureReason = null;
        }
        if (flagSecureReason != null) {
            flagSecureReason.detach();
            flagSecureReason = null;
        }
        super.onDestroy();
    }
}
