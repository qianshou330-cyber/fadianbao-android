package org.telegram.messenger;

import android.text.TextUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * FaDianBao: Zero-Google lightweight deterministic script/language detector
 * (replaces com.google.mlkit:language-id). Falls back to "und" for non-English
 * Latin languages so server-side translation auto-detects cleanly and displays
 * the translate button while keeping plain English detected as "en".
 */
public class LanguageDetector {
    public interface StringCallback {
        void run(String str);
    }
    public interface ExceptionCallback {
        void run(Exception e);
    }

    // Unambiguously English words (excludes cross-language false friends like a, in, is, no, on, to, as, so, me, my, do, an, or, at, he, am, be, by, if, of, are, come, over, will, for, all, can, had, was, her, one, it, i, comment)
    private static final Set<String> EN_STOPWORDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "the", "and", "that", "have", "with", "this", "from", "they", "would", "there",
            "their", "what", "about", "which", "when", "make", "like", "time", "just", "know",
            "take", "people", "into", "year", "your", "good", "some", "could", "them", "other",
            "than", "then", "now", "look", "only", "its", "think", "also",
            "back", "after", "use", "two", "how", "our", "work", "first", "well", "way",
            "even", "new", "want", "because", "any", "these", "give", "day", "most", "you",
            "not", "but", "were", "said", "each", "she",
            "been", "more", "who", "did", "has", "out", "get", "see", "him",
            "his", "very", "here", "should", "must", "need", "where", "why", "much", "before",
            "through", "still", "find", "right", "too", "does", "doesn", "don", "didn", "won",
            "isn", "aren", "wasn", "weren", "haven", "hasn", "hadn", "wouldn", "couldn", "shouldn",
            "please", "thanks", "thank", "hello", "sorry", "welcome", "today", "tomorrow", "yesterday", "already",
            "always", "never", "really", "actually", "maybe", "probably", "something", "anything", "nothing", "everything",
            "someone", "anyone", "everyone", "without", "between", "under", "again", "while", "during", "against",
            "myself", "yourself", "himself", "herself", "itself", "ourselves", "themselves", "another", "around",
            "both", "every", "few", "little", "many", "might", "own", "same", "such",
            "those", "until", "upon", "being", "having", "doing", "going", "getting", "making", "looking",
            "using", "working", "trying", "waiting", "sending", "message", "messages", "chat", "group", "channel",
            "account", "settings", "privacy", "security", "phone", "number", "password", "update", "version", "download"
    )));

    // Strictly unambiguous single-word non-English greetings / markers
    private static final Set<String> STRONG_NON_EN_SINGLE = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "bonjour", "bonsoir", "merci", "beaucoup", "salut", "voila",
            "hola", "gracias", "buenos", "buenas", "muchas", "adios",
            "hallo", "danke", "bitte", "guten", "tschuss", "tschues", "moin", "ich",
            "ciao", "grazie", "buongiorno", "buonasera", "buonanotte", "arrivederci",
            "obrigado", "obrigada", "parabens",
            "selamat", "terima", "kasih", "silakan", "silahkan",
            "goedemorgen", "goedemiddag", "goedenavond", "bedankt", "alsjeblieft", "alstublieft", "groetjes",
            "merhaba", "gunaydin", "tesekkur", "tesekkurler", "gorusuruz",
            "kumusta", "kamusta", "salamat", "magandang", "paalam",
            "czesc", "dziekuje", "dzieki", "przepraszam", "dobranoc",
            "xinloi", "camon", "khong", "nhieu",
            "ahoj", "hej"
    )));

    // Strictly non-English ASCII markers (includes STRONG_NON_EN_SINGLE; excludes verified English/tech collisions)
    private static final Set<String> NON_EN_MARKERS;
    static {
        HashSet<String> s = new HashSet<>(STRONG_NON_EN_SINGLE);
        s.addAll(Arrays.asList(
                // French
                "avec", "pour", "dans", "vous", "nous", "suis", "cette", "mais", "aussi", "tres",
                "bien", "comme", "toujours", "jamais", "quand", "pourquoi", "oui", "aujourd", "demain", "maintenant",
                "vraiment", "peut", "etre", "faire", "aller", "venir", "savoir", "vouloir", "pouvoir", "parce",
                "chez", "quel", "quelle", "quels", "quelles", "depuis", "entre", "alors",
                "donc", "rien", "tout", "tous", "toute", "toutes", "aucun", "chaque", "plusieurs", "beaucoup",
                "je", "sais", "pas", "quoi",
                // Spanish
                "como", "estas", "esta", "estoy", "estamos", "estan", "pero", "porque", "cuando", "donde",
                "quien", "quienes", "tambien", "siempre", "nunca", "ahora", "manana", "ayer", "mucho", "mucha",
                "muchos", "poco", "bueno", "buena", "tengo", "tienes", "tiene", "tenemos", "puedo", "puedes",
                "puede", "quiero", "quieres", "quiere", "hacer", "hace", "estaba", "eres", "somos", "ellos",
                "ellas", "nosotros", "ustedes", "aqui", "alli", "entonces", "despues", "antes", "hasta", "desde",
                "sobre", "entre", "hacia", "segun", "mientras", "aunque", "todavia", "quiza", "quizas",
                "que", "pasa", "amigo",
                // German
                "nicht", "auch", "aber", "oder", "weil", "wenn", "dass", "sehr", "noch", "schon",
                "immer", "wieder", "heute", "morgen", "gestern", "jetzt", "hier", "dort", "mich", "dich",
                "sich", "euch", "mein", "meine", "dein", "deine", "sein", "seine", "unser", "unsere",
                "haben", "habe", "hast", "wird", "werden", "wurde", "kann", "kannst", "konnen", "muss",
                "musst", "mussen", "willst", "wollen", "soll", "sollen", "geht", "gehen", "komme",
                "kommen", "macht", "machen", "wissen", "weiss", "bitte", "gerne", "vielleicht", "naturlich", "eigentlich",
                "zwischen", "unter", "ueber", "durch", "gegen", "ohne", "warum", "wieso", "woher", "wohin",
                "das", "ist", "ein", "ich", "nach", "hause",
                // Italian
                "sono", "siamo", "siete", "questo", "questa", "questi", "queste", "quello", "quella", "anche",
                "perche", "quando", "dove", "molto", "molta", "molti", "tutto", "tutta", "tutti", "tutte",
                "sempre", "ancora", "adesso", "oggi", "domani", "ieri", "bene", "posso", "puoi",
                "voglio", "vuoi", "devo", "devi", "faccio", "fatto", "detto", "essere", "avere", "andare",
                "venire", "vedere", "sapere", "allora", "quindi", "oppure", "mentre", "senza", "dopo",
                "che", "cosa", "fai", "stasera", "stai",
                // Portuguese
                "voce", "voces", "estou", "estao", "muito", "muita", "muitos", "tambem", "sempre", "agora",
                "amanha", "ontem", "hoje", "tudo", "todos", "todas", "nada", "alguem", "ninguem", "onde",
                "quando", "quem", "qual", "quais", "melhor", "pior", "tenho", "temos", "posso", "pode",
                "quero", "quer", "fazer", "fazendo", "sobre", "entre", "depois", "antes", "ainda",
                "entao", "porem", "enquanto", "embora", "talvez", "claro", "beleza", "tchau",
                "nao", "sei", "ele", "foi",
                // Indonesian / Malay
                "tidak", "bisa", "saya", "kamu", "anda", "kami", "kita", "mereka", "yang", "dengan",
                "untuk", "dari", "pada", "akan", "sudah", "belum", "sedang", "masih", "juga", "tetapi",
                "tapi", "karena", "kalau", "jika", "bagaimana", "kenapa", "mengapa", "dimana", "kapan", "siapa",
                "sangat", "sekali", "banyak", "sedikit", "semua", "hanya", "cuma", "harus", "boleh", "ingin",
                "tolong", "maaf", "pagi", "siang", "malam", "besok", "kemarin", "sekarang",
                "apa", "khabar", "hari", "mahu", "makan",
                // Dutch
                "niet", "maar", "voor", "naar", "zijn", "hebben", "heeft", "worden", "wordt", "deze",
                "waar", "wanneer", "waarom", "welke", "alleen", "altijd", "nooit", "misschien", "vandaag", "morgen",
                "gisteren", "goed", "veel", "weinig", "alles", "niets", "iemand", "niemand", "omdat",
                "terwijl", "zonder", "tussen", "onder", "boven", "achter", "graag", "lekker", "doei",
                "gaat", "jou", "jij", "ook",
                // Turkish
                "evet", "hayir", "nasil", "nasilsin", "iyiyim", "tamam", "lutfen", "cok", "biraz", "simdi",
                "yarin", "bugun", "neden", "nicin", "nerede", "nezaman", "kadar", "sonra", "icin",
                "gibi", "ama", "fakat", "cunku", "eger", "belki", "herkes", "kimse", "hicbir", "birsey",
                "istiyorum", "biliyorum", "geliyorum", "gidiyorum", "yapalim", "olur", "olmaz", "guzel", "hosca",
                // Tagalog
                "hindi", "ako", "ikaw", "siya", "tayo", "kami", "kayo", "sila", "dito",
                "doon", "diyan", "ngayon", "bukas", "kahapon", "bakit", "paano", "saan", "kailan", "sino",
                "ano", "talaga", "sobra", "marami", "konti", "lahat", "wala", "meron", "mayroon", "pwede",
                "puwede", "gusto", "ayaw", "kailangan", "dapat", "naman", "sige", "ingat", "mabuti",
                // Vietnamese ASCII
                "khong", "duoc", "nhung", "cung", "nhieu", "ngay", "nhau", "nguoi", "chung", "minh",
                "chao", "xin", "viec", "biet", "muon", "phai", "thay", "nghe", "noi",
                "lam", "xem", "choi", "ngon", "khoe", "vui", "buon",
                "hom", "nay", "mai", "qua", "roi", "chua", "nua", "nha", "nhe", "dau",
                // Polish ASCII
                "bardzo", "dobrze", "tak", "nie", "tutaj", "tam", "teraz", "dzisiaj", "jutro", "wczoraj",
                "zawsze", "nigdy", "czasem", "moze", "chyba", "naprawde", "dlaczego", "kiedy", "gdzie", "ktory",
                "ktora", "ktore", "wszystko", "wszyscy", "nikt", "ktos", "albo", "poniewaz", "jesli", "jezeli",
                "prosze", "przepraszam", "witam", "hejka", "narka", "spoko", "jasne", "pewnie",
                // Czech ASCII
                "ahoj", "jak", "dnes", "nevim", "nejde",
                // Romanian ASCII
                "buna", "ziua", "faci", "azi", "stiu", "unde", "este",
                // Swedish ASCII
                "hej", "hur", "idag", "jag", "inte", "varfor"
        ));
        // Ensure zero overlap with EN_STOPWORDS
        s.removeAll(EN_STOPWORDS);
        NON_EN_MARKERS = Collections.unmodifiableSet(s);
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
        int latinAscii = 0;
        int latinDiacritic = 0;
        int combiningDiacritics = 0;
        boolean hasSpanishPunct = false;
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
            if (cp == 0x00BF || cp == 0x00A1) { // ¿ ¡
                hasSpanishPunct = true;
                continue;
            }
            if (cp >= 0x0300 && cp <= 0x036F) { // Combining Diacritical Marks (NFD accents)
                combiningDiacritics++;
                continue;
            }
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
            } else if ((cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z')) {
                latinAscii++;
            } else if ((cp >= 0x00C0 && cp <= 0x024F) || (cp >= 0x1E00 && cp <= 0x1EFF)) {
                // Latin-1 Supplement letters, Latin Extended-A/B, Latin Extended Additional (Vietnamese, etc.)
                latinDiacritic++;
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
        final int latin = latinAscii + latinDiacritic;
        if (latin >= 2 && latin * 2 >= totalLetters) {
            return classifyLatinText(text, latin, latinDiacritic + combiningDiacritics, hasSpanishPunct);
        }
        return "und";
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    private static String classifyLatinText(String text, int latinLetters, int totalDiacritics, boolean hasSpanishPunct) {
        if (hasSpanishPunct) {
            return "und";
        }
        final int len = text.length();
        int wordCount = 0;
        int enScore = 0;
        int nonEnScore = 0;
        int strongSingle = 0;

        int i = 0;
        while (i < len) {
            // Skip http:// and https:// URLs completely
            if ((text.regionMatches(true, i, "http://", 0, 7) || text.regionMatches(true, i, "https://", 0, 8))
                    && (i == 0 || !isAsciiLetter(text.charAt(i - 1)))) {
                while (i < len && !Character.isWhitespace(text.charAt(i))) {
                    i++;
                }
                continue;
            }
            char c = text.charAt(i);
            // Skip @mentions / email domains (incl. parenthesized/bracketed/markdown-wrapped)
            // and whitespace/bracket-delimited /paths or /commands (incl. underscores like @alice_merci, /usr/bin/foo_merci)
            if (c == '@') {
                while (i < len) {
                    char ch = text.charAt(i);
                    if (Character.isWhitespace(ch) || ch == ')' || ch == ']' || ch == '>') {
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (c == '/' && (i == 0 || Character.isWhitespace(text.charAt(i - 1))
                    || text.charAt(i - 1) == '(' || text.charAt(i - 1) == '[')) {
                while (i < len) {
                    char ch = text.charAt(i);
                    if (Character.isWhitespace(ch) || ch == ')' || ch == ']') {
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (!isAsciiLetter(c)) {
                i++;
                continue;
            }
            int start = i;
            while (i < len && isAsciiLetter(text.charAt(i))) {
                i++;
            }
            int end = i;
            // Skip @handles, email local-parts, /commands, and path segments
            if (start > 0 && (text.charAt(start - 1) == '@' || text.charAt(start - 1) == '/')) {
                continue;
            }
            if (end < len && (text.charAt(end) == '/' || text.charAt(end) == '@')) {
                continue;
            }
            // Skip tokens attached directly to non-ASCII diacritic letters (don't split "café" into "caf")
            if (start > 0 && Character.isLetter(text.charAt(start - 1))) {
                continue;
            }
            if (end < len && Character.isLetter(text.charAt(end))) {
                continue;
            }
            int wordLen = end - start;
            wordCount++;
            if (wordLen < 2 || wordLen > 16) {
                continue;
            }
            String word = text.substring(start, end).toLowerCase(Locale.US);
            if (EN_STOPWORDS.contains(word)) {
                enScore++;
            } else {
                if (STRONG_NON_EN_SINGLE.contains(word)) {
                    strongSingle++;
                }
                if (NON_EN_MARKERS.contains(word)) {
                    nonEnScore++;
                }
            }
        }

        if (totalDiacritics >= 2) {
            if (enScore >= 3 && nonEnScore == 0 && totalDiacritics * 15 <= latinLetters) {
                return "en";
            }
            return "und";
        }
        if (totalDiacritics == 1) {
            if (enScore >= 2 && nonEnScore == 0) {
                return "en";
            }
            return "und";
        }
        // Pure ASCII text
        if (strongSingle >= 1 && enScore == 0 && wordCount <= 8) {
            return "und";
        }
        if (nonEnScore >= 2 && nonEnScore > enScore) {
            return "und";
        }
        return "en";
    }
}
