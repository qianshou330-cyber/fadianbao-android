package org.telegram.messenger;

import android.content.Context;

import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.List;

/**
 * FaDianBao: Firebase Phone Number Verification (FPNV) purged; pure-Java no-op stub.
 */
public class FirebasePhoneNumberVerificationHelper {

    private FirebasePhoneNumberVerificationHelper() {
    }

    public static class SimInfo {
        public int slot = -1;
        public String carrierName;
        public String phoneNumber;
    }

    public static SimInfo getSimInfo(Context context, Object result) {
        return new SimInfo();
    }

    public static void getVerificationSupportInfo(Utilities.Callback<List<Object>> callback) {
        if (callback != null) {
            callback.run(Collections.emptyList());
        }
    }

    public static void loginViaFirebasePhoneNumberVerification(
        Context context,
        int currentAccount,
        @Nullable Runnable onVerifying,
        @Nullable Utilities.Callback<Exception> onError
    ) {
        if (onError != null) {
            onError.run(new UnsupportedOperationException("FPNV_UNSUPPORTED"));
        }
    }
}
