package org.telegram.messenger;

import android.text.TextUtils;

/**
 * FaDianBao: Zero-Google lightweight deterministic script/language detector
 * (replaces com.google.mlkit:language-id). Falls back to "und" so server-side
 * translation API auto-detects cleanly with zero silent crashes.
 */
public class LanguageDetector {
    public interface StringCallback {
        void run(String str);
    }
    public interface ExceptionCallback {
        void run(Exception e);
    }

    public static boolean hasSupport() {
        return true;
    }

    public static void detectLanguage(String text, StringCallback onSuccess, ExceptionCallback onFail) {
        detectLanguage(text, onSuccess, onFail, false);
    }

    public static void detectLanguage(String text, StringCallback onSuccess, ExceptionCallback onFail, boolean initializeFirst) {
        try {
            final String detected = detectScriptLanguage(text);
            if (onSuccess != null) {
                onSuccess.run(detected);
            }
        } catch (Exception e) {
            if (onFail != null) {
                onFail.run(e);
            }
            FileLog.e(e);
        } catch (Throwable t) {
            if (onFail != null) {
                onFail.run(null);
            }
            FileLog.e(t, false);
        }
    }

    private static String detectScriptLanguage(String text) {
        if (TextUtils.isEmpty(text)) {
            return "und";
        }
        int cjkHan = 0;
        int kana = 0;
        int hangul = 0;
        int latin = 0;
        int cyrillic = 0;
        int arabic = 0;
        int hebrew = 0;
        int greek = 0;
        int thai = 0;
        int devanagari = 0;
        int khmer = 0;
        int totalLetters = 0;

        final int len = text.length();
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isLetter(cp)) {
                continue;
            }
            totalLetters++;
            Character.UnicodeBlock block = Character.UnicodeBlock.of(cp);
            if (block == Character.UnicodeBlock.HIRAGANA || block == Character.UnicodeBlock.KATAKANA
                    || block == Character.UnicodeBlock.KATAKANA_PHONETIC_EXTENSIONS) {
                kana++;
            } else if (block == Character.UnicodeBlock.HANGUL_SYLLABLES || block == Character.UnicodeBlock.HANGUL_JAMO
                    || block == Character.UnicodeBlock.HANGUL_COMPATIBILITY_JAMO) {
                hangul++;
            } else if (block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                    || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                    || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B
                    || block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS) {
                cjkHan++;
            } else if (block == Character.UnicodeBlock.CYRILLIC || block == Character.UnicodeBlock.CYRILLIC_SUPPLEMENTARY) {
                cyrillic++;
            } else if (block == Character.UnicodeBlock.ARABIC || block == Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_A
                    || block == Character.UnicodeBlock.ARABIC_PRESENTATION_FORMS_B) {
                arabic++;
            } else if (block == Character.UnicodeBlock.HEBREW) {
                hebrew++;
            } else if (block == Character.UnicodeBlock.GREEK || block == Character.UnicodeBlock.GREEK_EXTENDED) {
                greek++;
            } else if (block == Character.UnicodeBlock.THAI) {
                thai++;
            } else if (block == Character.UnicodeBlock.DEVANAGARI) {
                devanagari++;
            } else if (block == Character.UnicodeBlock.KHMER || block == Character.UnicodeBlock.KHMER_SYMBOLS) {
                khmer++;
            } else if ((cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z')
                    || block == Character.UnicodeBlock.LATIN_1_SUPPLEMENT
                    || block == Character.UnicodeBlock.LATIN_EXTENDED_A
                    || block == Character.UnicodeBlock.LATIN_EXTENDED_B) {
                latin++;
            }
        }

        if (totalLetters == 0) {
            return "und";
        }
        // Japanese uses Kana + Han; Korean uses Hangul
        if (kana >= 2 || (kana > 0 && kana + cjkHan >= totalLetters / 2)) {
            return "ja";
        }
        if (hangul >= 2 && hangul >= totalLetters / 3) {
            return "ko";
        }
        if (cjkHan >= 1 && cjkHan >= totalLetters / 3) {
            return "zh";
        }
        if (cyrillic >= 2 && cyrillic * 2 >= totalLetters) {
            return "ru";
        }
        if (arabic >= 2 && arabic * 2 >= totalLetters) {
            return "ar";
        }
        if (hebrew >= 2 && hebrew * 2 >= totalLetters) {
            return "he";
        }
        if (greek >= 2 && greek * 2 >= totalLetters) {
            return "el";
        }
        if (thai >= 2 && thai * 2 >= totalLetters) {
            return "th";
        }
        if (devanagari >= 2 && devanagari * 2 >= totalLetters) {
            return "hi";
        }
        if (khmer >= 2 && khmer * 2 >= totalLetters) {
            return "km";
        }
        if (latin >= 2 && latin * 2 >= totalLetters) {
            return "en";
        }
        return "und";
    }
}
