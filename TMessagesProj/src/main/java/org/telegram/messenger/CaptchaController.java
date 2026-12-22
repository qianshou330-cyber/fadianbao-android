package org.telegram.messenger;

import org.telegram.tgnet.ConnectionsManager;

/**
 * FaDianBao: Google reCAPTCHA SDK purged; returns unsupported token cleanly without crashing.
 */
public class CaptchaController {

    public static void request(int currentAccount, int requestToken, int generation, String action, String key_id) {
        FileLog.d("CaptchaController: reCAPTCHA unavailable in zero-Google build");
        ConnectionsManager.native_receivedCaptchaResult(currentAccount, requestToken, generation, "RECAPTCHA_FAILED_UNSUPPORTED");
    }
}
