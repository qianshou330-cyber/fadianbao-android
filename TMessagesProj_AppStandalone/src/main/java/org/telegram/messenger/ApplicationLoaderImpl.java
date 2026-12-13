package org.telegram.messenger;

import android.app.Activity;
import android.content.Context;
import android.view.ViewGroup;
import android.widget.Toast;

import org.json.JSONObject;
import org.telegram.messenger.web.BuildConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.UpdateAppAlertDialog;
import org.telegram.ui.Components.UpdateLayout;
import org.telegram.ui.IUpdateLayout;

public class ApplicationLoaderImpl extends ApplicationLoader {
    @Override
    protected String onGetApplicationId() {
        return BuildConfig.APPLICATION_ID;
    }

    @Override
    protected boolean isStandalone() {
        return true;
    }

    @Override
    protected void startAppCenterInternal(Activity context) {

    }

    @Override
    protected void checkForUpdatesInternal() {

    }

    protected void appCenterLogInternal(Throwable e) {

    }

    protected void logDualCameraInternal(boolean success, boolean vendor) {

    }

    @Override
    public boolean checkApkInstallPermissions(final Context context) {
        // FaDianBao v4.0.12: In-app APK installation removed for commercial store/AV compliance.
        return false;
    }

    @Override
    public boolean openApkInstall(Activity activity, TLRPC.Document document) {
        // FaDianBao v4.0.12: Direct APK installation disabled; guide users to official website in browser.
        if (activity != null) {
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    Toast.makeText(activity, "出于安全合规要求，请前往官网下载页面获取安装包", Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            });
        }
        return false;
    }

    @Override
    public boolean showUpdateAppPopup(Context context, TLRPC.TL_help_appUpdate update, int account) {
        try {
            (new UpdateAppAlertDialog(context, update, account)).show();
        } catch (Exception e) {
            FileLog.e(e);
        }
        return true;
    }

    @Override
    public IUpdateLayout takeUpdateLayout(Activity activity, ViewGroup sideMenuContainer) {
        return new UpdateLayout(activity, sideMenuContainer);
    }

    @Override
    public TLRPC.Update parseTLUpdate(int constructor) {
        return super.parseTLUpdate(constructor);
    }

    @Override
    public void processUpdate(int currentAccount, TLRPC.Update update) {
        // FaDianBao: SmsJobs permanently removed
    }

    @Override
    public void addItemOptions(ItemOptions itemOptions) {
        // FaDianBao: SmsJobs permanently removed
    }

    @Override
    public boolean checkRequestPermissionResult(int requestCode, String[] permissions, int[] grantResults) {
        return super.checkRequestPermissionResult(requestCode, permissions, grantResults);
    }

    @Override
    public boolean onSuggestionFill(String suggestion, CharSequence[] output, boolean[] closeable) {
        return super.onSuggestionFill(suggestion, output, closeable);
    }

    @Override
    public boolean onSuggestionClick(String suggestion) {
        return false;
    }

    @Override
    public boolean consumePush(int account, JSONObject json) {
        return false;
    }

    @Override
    public boolean onPause() {
        super.onPause();
        return false;
    }

    @Override
    public void onResume() {
        super.onResume();
    }

    @Override
    public BaseFragment openSettings(int n) {
        return null;
    }
}
