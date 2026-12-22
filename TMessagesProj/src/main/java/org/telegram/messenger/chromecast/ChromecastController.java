package org.telegram.messenger.chromecast;

import java.io.File;
import java.util.Objects;

/**
 * Pure-Java no-op stub (Google Cast SDK removed in standalone build).
 */
public class ChromecastController {

    private ChromecastController() {
    }

    public boolean isCasting() {
        return false;
    }

    public void setCurrentMediaAndCastIfNeeded(ChromecastMediaVariations newMedia) {
    }

    public String setCover(File file) {
        return "";
    }

    public boolean isPlaying(ChromecastMediaVariations media) {
        return false;
    }

    public static boolean eq(ChromecastMediaVariations a, ChromecastMediaVariations b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        if (a.getVariationsCount() != b.getVariationsCount()) return false;
        for (int i = 0; i < a.getVariationsCount(); ++i) {
            if (!eq(a.getVariation(i), b.getVariation(i))) {
                return false;
            }
        }
        return true;
    }

    public static boolean eq(ChromecastMedia a, ChromecastMedia b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        return (
            Objects.equals(a.mimeType, b.mimeType) &&
            Objects.equals(a.title, b.title) &&
            Objects.equals(a.subtitle, b.subtitle) &&
            Objects.equals(a.internalUri, b.internalUri) &&
            Objects.equals(a.externalPath, b.externalPath) &&
            a.width == b.width &&
            a.height == b.height
        );
    }

    private static volatile ChromecastController Instance = null;

    public static ChromecastController getInstance() {
        ChromecastController localInstance = Instance;
        if (localInstance == null) {
            synchronized (ChromecastController.class) {
                localInstance = Instance;
                if (localInstance == null) {
                    Instance = localInstance = new ChromecastController();
                }
            }
        }
        return localInstance;
    }
}
