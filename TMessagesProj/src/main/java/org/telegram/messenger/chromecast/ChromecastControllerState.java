package org.telegram.messenger.chromecast;

import androidx.annotation.Nullable;

import java.io.File;

class ChromecastControllerState {
    private ChromecastMediaVariations media;

    public void setMedia(ChromecastMediaVariations m) {
        media = m;
    }

    public String setCoverFile(File file) {
        return "";
    }

    @Nullable
    public ChromecastMediaVariations getMedia() {
        return media;
    }
}
