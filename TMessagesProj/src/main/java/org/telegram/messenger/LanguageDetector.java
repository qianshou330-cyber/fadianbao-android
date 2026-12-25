package org.telegram.messenger;

import android.text.TextUtils;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * FaDianBao: Zero-Google lightweight deterministic script & Latin language detector
 * (replaces com.google.mlkit:language-id). Detects non-Latin scripts directly and
 * identifies English plus 14 non-English Latin languages (fr, es, de, it, pt, nl,
 * id, tr, tl, vi, pl, cs, ro, sv) by exact ISO-639-1 code using offline diacritic
 * and lexical scoring so whole-chat auto-translation works reliably offline.
 */
public class LanguageDetector {
    public interface StringCallback {
        void run(String str);
    }
    public interface ExceptionCallback {
        void run(Exception e);
    }

    private static final String[] LATIN_LANGS = {
            "fr", "es", "de", "it", "pt", "nl", "id", "tr", "tl", "vi", "pl", "cs", "ro", "sv"
    };
    private static final int IDX_FR = 0;
    private static final int IDX_ES = 1;
    private static final int IDX_DE = 2;
    private static final int IDX_IT = 3;
    private static final int IDX_PT = 4;
    private static final int IDX_NL = 5;
    private static final int IDX_ID = 6;
    private static final int IDX_TR = 7;
    private static final int IDX_TL = 8;
    private static final int IDX_VI = 9;
    private static final int IDX_PL = 10;
    private static final int IDX_CS = 11;
    private static final int IDX_RO = 12;
    private static final int IDX_SV = 13;

    // Unambiguously English words (weight +3; excludes cross-language false friends)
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
            "account", "settings", "privacy", "security", "phone", "number", "password", "update", "version", "download",
            "are", "for", "was", "will", "can", "all", "let", "meet", "meeting",
            "send", "check", "review", "lives", "near", "noon", "bought", "wall", "hold", "hit",
            "nice", "red", "cert", "expired", "logs"
    )));

    // Short / mildly cross-lingual common English words (weight +1 so they support English without overpowering foreign sentences)
    private static final Set<String> EN_SHORT_WORDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "my", "is", "so", "at", "by", "to", "in", "of", "on", "we", "he", "me",
            "up", "if", "or", "as", "be", "do", "am", "an", "it", "hat"
    )));

    // Common English loanwords frequently written with diacritics in everyday English text
    private static final Set<String> EN_LOANWORDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "cafe", "cafes", "naive", "resume", "resumes", "fiance", "fiancee", "facade", "facades",
            "cliche", "cliches", "decor", "protege", "jalapeno", "entree", "creme", "souffle", "uber"
    )));

    // Cross-language neutral / common English words that must never score as non-English markers
    private static final Set<String> ENGLISH_COLLISION_EXCLUSIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "to", "on", "in", "no", "or", "at", "by", "as", "be", "do", "go", "me", "my", "so", "up", "us",
            "he", "if", "it", "of", "is", "an", "am", "ten", "man", "men", "met", "can", "are", "was", "had",
            "has", "her", "him", "his", "she", "one", "all", "day", "may", "out", "now", "way", "who", "how",
            "get", "set", "let", "put", "run", "see", "say", "try", "ask", "old", "new", "big", "end", "far",
            "off", "own", "too", "two", "use", "yes", "yet", "over", "come", "comment", "plus", "per", "son",
            "sin", "ban", "care", "cat", "con", "del", "den", "die", "era", "fur", "gut", "mal", "non", "pod",
            "pour", "pro", "rat", "sub", "sur", "take", "tau", "ted", "tin", "ton", "tot", "van", "vet",
            "ca", "bra", "tack", "door", "heel", "bent", "dig", "till", "sore", "dove", "mate", "bile", "var"
    )));

    // Per-language distinctive folded-ASCII word dictionaries.
    // Words are stored in diacritic-folded lowercase ASCII so both accented and unaccented chat text match.
    private static final Map<String, int[]> WORD_LANG_WEIGHTS;
    private static final Set<String> STRONG_SINGLE_WORDS;

    private static void registerWords(Map<String, int[]> map, int langIdx, int weight, String... words) {
        for (String w : words) {
            if (EN_STOPWORDS.contains(w) || ENGLISH_COLLISION_EXCLUSIONS.contains(w)) {
                continue;
            }
            int[] arr = map.get(w);
            if (arr == null) {
                arr = new int[LATIN_LANGS.length];
                map.put(w, arr);
            }
            if (weight > arr[langIdx]) {
                arr[langIdx] = weight;
            }
        }
    }

    static {
        Map<String, int[]> m = new HashMap<>(1024);

        // French (fr)
        registerWords(m, IDX_FR, 4,
                "bonjour", "bonsoir", "merci", "beaucoup", "salut", "voila", "aujourd", "aujourdhui",
                "maintenant", "pourquoi", "vraiment", "veuillez", "francais", "francaise", "peut",
                "quelqu", "quelque", "quelques", "comment", "ca", "bientot", "desole", "excusez");
        registerWords(m, IDX_FR, 2,
                "avec", "pour", "dans", "vous", "nous", "suis", "cette", "mais", "aussi", "tres",
                "bien", "comme", "toujours", "jamais", "quand", "oui", "demain", "hier", "etre",
                "faire", "aller", "venir", "savoir", "vouloir", "pouvoir", "parce", "chez", "quel",
                "quelle", "quels", "quelles", "depuis", "alors", "donc", "rien", "tout", "tous",
                "toute", "toutes", "aucun", "chaque", "plusieurs", "je", "sais", "pas", "quoi",
                "les", "des", "une", "est", "sont", "mais", "sur", "sous", "sans", "apres", "avant",
                "ici", "moi", "toi", "lui", "elle", "elles", "ils", "notre", "votre", "leur", "leurs",
                "mon", "ton", "son", "mes", "tes", "ses", "encore", "deja", "trop", "peu", "plus",
                "moins", "tres", "bon", "bonne", "soir", "matin", "nuit", "semaine", "temps", "travail",
                "besoin", "envie", "pense", "crois", "veux", "peux", "dois", "faut", "fait", "dit");

        // Spanish (es)
        registerWords(m, IDX_ES, 4,
                "hola", "gracias", "buenos", "buenas", "muchas", "adios", "espanol", "manana",
                "tambien", "entonces", "despues", "todavia", "quiza", "quizas", "hablar", "necesito",
                "podemos", "estamos", "quiero", "tengo", "puedo", "porque", "quien", "quienes", "ustedes");
        registerWords(m, IDX_ES, 2,
                "como", "estas", "esta", "estoy", "estan", "pero", "cuando", "donde", "siempre",
                "nunca", "ahora", "ayer", "mucho", "mucha", "muchos", "poco", "bueno", "buena",
                "tienes", "tiene", "tenemos", "puedes", "puede", "quieres", "quiere", "hacer", "hace",
                "estaba", "eres", "somos", "ellos", "ellas", "nosotros", "aqui", "alli", "antes",
                "hasta", "desde", "sobre", "hacia", "segun", "mientras", "aunque", "que", "pasa",
                "amigo", "amiga", "los", "las", "una", "unos", "unas", "del", "por", "para", "con",
                "sin", "muy", "mas", "menos", "bien", "mal", "hoy", "noche", "tarde", "dias", "hola",
                "claro", "vale", "favor", "perdon", "disculpa", "vamos", "viene", "sabes", "creo");

        // German (de)
        registerWords(m, IDX_DE, 4,
                "hallo", "danke", "bitte", "guten", "tschuss", "tschues", "moin", "ich", "nicht",
                "deutsch", "vielleicht", "naturlich", "eigentlich", "zwischen", "warum", "wieso",
                "gestern", "heute", "morgen", "jetzt", "schon", "wieder", "wirklich", "zusammen",
                "sprechen", "verstehe", "brauche", "mochte", "konnen", "mussen", "wollen", "haben");
        registerWords(m, IDX_DE, 2,
                "auch", "aber", "oder", "weil", "wenn", "dass", "sehr", "noch", "immer", "hier",
                "dort", "mich", "dich", "sich", "euch", "mein", "meine", "dein", "deine", "sein",
                "seine", "unser", "unsere", "habe", "hast", "wird", "werden", "wurde", "kann",
                "kannst", "muss", "musst", "willst", "soll", "sollen", "geht", "gehen", "komme",
                "kommen", "macht", "machen", "wissen", "weiss", "gerne", "unter", "uber", "ueber",
                "durch", "gegen", "ohne", "woher", "wohin", "das", "der", "die", "ist", "sind",
                "ein", "eine", "einen", "einem", "einer", "nach", "hause", "und", "mit", "von",
                "fur", "fuer", "auf", "aus", "bei", "bis", "zum", "zur", "wie", "was", "wer",
                "wir", "ihr", "sie", "mir", "dir", "ihm", "uns", "gut", "alles", "nichts", "etwas");

        // Italian (it)
        registerWords(m, IDX_IT, 4,
                "ciao", "grazie", "buongiorno", "buonasera", "buonanotte", "arrivederci", "italiano",
                "perche", "questo", "questa", "questi", "queste", "quello", "quella", "adesso",
                "stasera", "domani", "essere", "andare", "venire", "vedere", "sapere", "quindi",
                "oppure", "mentre", "senza", "voglio", "faccio", "siamo", "siete", "prego", "scusa");
        registerWords(m, IDX_IT, 2,
                "sono", "anche", "quando", "dove", "molto", "molta", "molti", "tutto", "tutta",
                "tutti", "tutte", "sempre", "ancora", "oggi", "ieri", "bene", "posso", "puoi",
                "vuoi", "devo", "devi", "fatto", "detto", "avere", "allora", "dopo", "che", "cosa",
                "fai", "stai", "gli", "del", "della", "delle", "degli", "nella", "nelle", "sul",
                "sulla", "con", "per", "tra", "fra", "non", "piu", "meno", "qui", "qua", "cosi",
                "come", "chi", "cui", "mio", "mia", "tuo", "tua", "suo", "sua", "nostro", "vostro",
                "bello", "bella", "buono", "buona", "giorno", "sera", "notte", "tempo", "lavoro");

        // Portuguese (pt)
        registerWords(m, IDX_PT, 4,
                "obrigado", "obrigada", "parabens", "portugues", "voce", "voces", "nao", "estou",
                "estao", "tambem", "amanha", "ontem", "hoje", "entao", "porem", "enquanto", "embora",
                "ninguem", "alguem", "fazendo", "beleza", "tchau", "desculpa", "desculpe", "preciso",
                "podemos", "tenho", "temos", "muito", "muita", "muitos", "muitas", "melhor");
        registerWords(m, IDX_PT, 2,
                "sempre", "agora", "tudo", "todos", "todas", "nada", "onde", "quando", "quem", "qual",
                "quais", "pior", "posso", "pode", "quero", "quer", "fazer", "sobre", "depois", "antes",
                "ainda", "talvez", "claro", "sei", "ele", "ela", "eles", "elas", "foi", "bom", "boa",
                "dia", "noite", "tarde", "ola", "oi", "sim", "mas", "com", "sem", "para", "por", "pelo",
                "pela", "dos", "das", "nos", "nas", "uma", "uns", "umas", "esse", "essa", "este", "esta",
                "isso", "isto", "aqui", "ali", "bem", "mal", "mais", "menos", "seu", "sua", "meu", "minha",
                "nosso", "nossa", "como", "porque", "estava", "vamos", "vai", "vou", "tem", "tinha");

        // Dutch (nl)
        registerWords(m, IDX_NL, 4,
                "goedemorgen", "goedemiddag", "goedenavond", "bedankt", "alsjeblieft", "alstublieft",
                "groetjes", "nederlands", "misschien", "vandaag", "gisteren", "wanneer", "waarom",
                "terwijl", "iemand", "niemand", "alleen", "altijd", "nooit", "graag", "lekker", "doei",
                "hebben", "heeft", "worden", "wordt", "deze", "welke", "omdat", "zonder", "tussen");
        registerWords(m, IDX_NL, 2,
                "niet", "maar", "voor", "naar", "zijn", "waar", "morgen", "goed", "veel", "weinig",
                "alles", "niets", "onder", "boven", "achter", "gaat", "jou", "jij", "ook", "het",
                "een", "van", "dat", "dit", "die", "met", "op", "aan", "uit", "bij", "tot", "over",
                "door", "hoe", "wat", "wie", "ik", "wij", "jullie", "zij", "mijn", "jouw", "onze",
                "heel", "erg", "nog", "wel", "al", "nu", "hier", "daar", "kan", "kunnen", "moet",
                "moeten", "wil", "willen", "ben", "bent", "was", "waren", "gaan", "komen", "zien",
                "zeggen", "doen", "dag", "avond", "nacht", "fijn", "prima", "hoi", "hallo");

        // Indonesian / Malay (id)
        registerWords(m, IDX_ID, 4,
                "selamat", "terima", "kasih", "silakan", "silahkan", "bagaimana", "mengapa", "kenapa",
                "dimana", "kapan", "sekarang", "kemarin", "besok", "tidak", "sudah", "belum", "sedang",
                "sangat", "sekali", "banyak", "sedikit", "tolong", "karena", "tetapi", "adalah",
                "dengan", "untuk", "mereka", "kabar", "khabar", "indonesia", "bisa", "harus", "boleh");
        registerWords(m, IDX_ID, 2,
                "saya", "kamu", "anda", "kami", "kita", "yang", "dari", "pada", "akan", "masih",
                "juga", "tapi", "kalau", "jika", "siapa", "semua", "hanya", "cuma", "ingin", "maaf",
                "pagi", "siang", "sore", "malam", "apa", "hari", "mahu", "mau", "makan", "minum",
                "tidur", "kerja", "rumah", "jalan", "teman", "baik", "bagus", "benar", "salah",
                "ini", "itu", "ada", "jadi", "lagi", "saja", "aja", "sudah", "udah", "belum", "dong",
                "yuk", "halo", "hai", "nanti", "tadi", "baru", "lama", "besar", "kecil", "mau", "pergi");

        // Turkish (tr)
        registerWords(m, IDX_TR, 4,
                "merhaba", "gunaydin", "tesekkur", "tesekkurler", "gorusuruz", "nasilsin", "iyiyim",
                "lutfen", "turkce", "istiyorum", "biliyorum", "geliyorum", "gidiyorum", "yapalim",
                "cunku", "herkes", "kimse", "hicbir", "birsey", "nerede", "neden", "nicin", "simdi",
                "bugun", "yarin", "hayir", "tamam", "hosca", "guzel", "olmaz", "degil", "selam");
        registerWords(m, IDX_TR, 2,
                "evet", "nasil", "cok", "biraz", "nezaman", "kadar", "sonra", "once", "icin", "gibi",
                "ama", "fakat", "eger", "belki", "olur", "ben", "sen", "biz", "siz", "onlar", "bu",
                "su", "bir", "ve", "ile", "var", "yok", "iyi", "kotu", "ne", "kim", "nereden", "nereye",
                "zaman", "gun", "aksam", "gece", "sabah", "arkadas", "evde", "burada", "orada",
                "seni", "beni", "bana", "sana", "bize", "size", "daha", "en", "hep", "hic", "bile");

        // Tagalog / Filipino (tl)
        registerWords(m, IDX_TL, 4,
                "kumusta", "kamusta", "salamat", "magandang", "paalam", "hindi", "ngayon", "kahapon",
                "bukas", "bakit", "paano", "kailan", "talaga", "marami", "konti", "lahat", "meron",
                "mayroon", "pwede", "puwede", "kailangan", "mabuti", "tagalog", "filipino", "naman",
                "umaga", "hapon", "gabi", "ingat", "sige", "walang", "anuman", "pasensya");
        registerWords(m, IDX_TL, 2,
                "ako", "ikaw", "siya", "tayo", "kami", "kayo", "sila", "dito", "doon", "diyan", "saan",
                "sino", "ano", "sobra", "wala", "gusto", "ayaw", "dapat", "ang", "mga", "ng", "sa",
                "na", "pa", "po", "opo", "oo", "ba", "din", "rin", "lang", "lamang", "kaya", "kasi",
                "pero", "kung", "kapag", "habang", "dahil", "para", "natin", "namin", "niyo", "nila",
                "ko", "mo", "niya", "akin", "iyo", "kaniya", "bahay", "trabaho", "kaibigan", "araw",
                "oras", "tulong", "mahal", "kita", "tara", "kain", "tulog", "uwi", "punta", "bili");

        // Vietnamese (vi)
        registerWords(m, IDX_VI, 4,
                "xinloi", "camon", "khong", "duoc", "nhung", "nhieu", "nguoi", "chung", "chao",
                "tieng", "viet", "muon", "phai", "nghe", "khoe", "chua", "biet", "dang", "cung",
                "hom", "ngay", "nhau", "viec", "thay", "chuc", "ngon", "buon", "troi", "luon");
        registerWords(m, IDX_VI, 2,
                "minh", "xin", "noi", "lam", "xem", "choi", "vui", "nay", "mai", "qua", "roi", "nua",
                "nha", "nhe", "dau", "ban", "toi", "anh", "chi", "em", "ong", "ba", "co", "chu", "cua",
                "va", "voi", "cho", "tai", "sao", "khi", "nao", "gio", "day", "kia", "rat", "lam",
                "qua", "di", "den", "ve", "an", "uong", "ngu", "hoc", "doc", "viet", "gui", "nhan",
                "tin", "nhanh", "cham", "tot", "dep", "xau", "moi", "cu", "lon", "nho", "het", "mot",
                "hai", "cam", "on", "loi", "chao", "buoi", "sang", "chieu", "toi", "dem", "thich");

        // Polish (pl)
        registerWords(m, IDX_PL, 4,
                "czesc", "dziekuje", "dzieki", "przepraszam", "dobranoc", "bardzo", "dobrze", "dzisiaj",
                "wczoraj", "jutro", "zawsze", "nigdy", "czasem", "naprawde", "dlaczego", "kiedy",
                "gdzie", "ktory", "ktora", "ktore", "wszystko", "wszyscy", "poniewaz", "jezeli",
                "prosze", "polski", "hejka", "narka", "spoko", "pewnie", "witam", "dzien", "dobry");
        registerWords(m, IDX_PL, 2,
                "tak", "nie", "tutaj", "tam", "teraz", "moze", "chyba", "nikt", "ktos", "albo",
                "jesli", "jasne", "jest", "jestem", "jestes", "jestesmy", "sa", "byl", "byla", "bylo",
                "bedzie", "mam", "masz", "mamy", "moge", "mozesz", "chce", "chcesz", "musze", "wiem",
                "wiesz", "sie", "to", "ten", "ta", "te", "czy", "jak", "co", "kto", "dla", "bez",
                "przez", "przed", "nad", "pod", "ale", "tylko", "juz", "jeszcze", "tutaj", "tez",
                "mnie", "cie", "ciebie", "nas", "was", "ich", "moj", "moja", "twoj", "twoja", "dzis");

        // Czech (cs)
        registerWords(m, IDX_CS, 4,
                "ahoj", "dekuji", "diky", "prosim", "promin", "dobry", "dobra", "dobre", "dnes",
                "dneska", "vcera", "zitra", "nevim", "nejde", "protoze", "ktery", "ktera", "ktere",
                "vsechno", "vsichni", "nikdo", "nekdo", "mozna", "urcite", "opravdu", "proc", "kdyz",
                "cesky", "jsem", "jsme", "jste", "jsou", "cau", "nazdar", "nashledanou");
        registerWords(m, IDX_CS, 2,
                "jak", "kde", "kdy", "kdo", "co", "ano", "ne", "tady", "tam", "ted", "vse", "nic",
                "moc", "velmi", "hodne", "malo", "vzdy", "nikdy", "casto", "jeste", "uz", "jen",
                "jenom", "ale", "nebo", "ani", "tak", "taky", "take", "pak", "potom", "pred", "bez",
                "pro", "pres", "mezi", "pod", "nad", "mam", "mas", "mame", "mate", "muzu", "muzes",
                "chci", "chces", "musim", "vim", "vis", "byl", "byla", "bylo", "bude", "den", "vecer",
                "noc", "rano", "prace", "doma", "cas", "dobrou", "pohoda", "skvele", "jasne");

        // Romanian (ro)
        registerWords(m, IDX_RO, 4,
                "buna", "multumesc", "mersi", "salut", "ziua", "seara", "noapte", "romana", "romania",
                "pentru", "despre", "foarte", "acum", "astazi", "maine", "ieri", "mereu", "niciodata",
                "poate", "sigur", "vreau", "poti", "putem", "trebuie", "stiu", "stii", "inteleg",
                "scuze", "scuzati", "rog", "placere", "revedere", "faci", "faceti", "bine", "sunt");
        registerWords(m, IDX_RO, 2,
                "azi", "unde", "cand", "cum", "cine", "care", "este", "sunt", "suntem", "sunteti",
                "era", "fost", "fi", "am", "ai", "are", "avem", "aveti", "au", "da", "nu", "dar",
                "sau", "ori", "daca", "cand", "cat", "cei", "cel", "cea", "cele", "un", "una", "unei",
                "unui", "din", "prin", "sub", "peste", "fara", "dupa", "inainte", "aici", "acolo",
                "tot", "toate", "toti", "nimic", "nimeni", "cineva", "ceva", "mult", "multa", "multi",
                "putin", "mai", "prea", "deja", "inca", "doar", "numai", "chiar", "eu", "tu", "el",
                "ea", "noi", "voi", "ei", "ele", "meu", "mea", "tau", "ta", "nostru", "vostru", "ce");

        // Swedish (sv)
        registerWords(m, IDX_SV, 4,
                "hej", "hejsan", "tja", "tack", "snalla", "ursakta", "forlat", "svenska", "varfor",
                "kanske", "verkligen", "alltid", "aldrig", "idag", "imorgon", "igar", "nagot", "nagon",
                "ingen", "inget", "allting", "eftersom", "mellan", "utan", "ocksa", "mycket", "valdigt",
                "kommer", "behover", "forstar", "pratar", "bra", "jattebra", "trevligt", "godmorgon");
        registerWords(m, IDX_SV, 2,
                "hur", "jag", "inte", "och", "att", "det", "som", "har", "hade", "kan", "kunde", "ska",
                "skulle", "vill", "ville", "maste", "vet", "visste", "gor", "gjorde", "ar", "var",
                "vara", "bli", "blir", "blev", "du", "han", "hon", "vi", "ni", "de", "dem", "mig",
                "dig", "oss", "er", "min", "mitt", "mina", "din", "ditt", "dina", "var", "vart", "vara",
                "den", "ett", "en", "pa", "av", "med", "till", "fran", "om", "men", "eller", "nar",
                "var", "vad", "vem", "vilken", "vilket", "vilka", "har", "dar", "nu", "da", "sa",
                "bara", "redan", "fortfarande", "lite", "manga", "alla", "dag", "kvall", "natt", "morgon");

        WORD_LANG_WEIGHTS = Collections.unmodifiableMap(m);

        Set<String> strong = new HashSet<>();
        for (Map.Entry<String, int[]> e : m.entrySet()) {
            int max = 0;
            int langsWithStrong = 0;
            for (int w : e.getValue()) {
                if (w >= 4) {
                    langsWithStrong++;
                    if (w > max) max = w;
                }
            }
            if (max >= 4 && langsWithStrong == 1) {
                strong.add(e.getKey());
            }
        }
        STRONG_SINGLE_WORDS = Collections.unmodifiableSet(strong);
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

    private static boolean hasCombiningMark(String text) {
        final int len = text.length();
        for (int i = 0; i < len; ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if ((cp >= 0x0300 && cp <= 0x036F) || Character.getType(cp) == Character.NON_SPACING_MARK) {
                return true;
            }
        }
        return false;
    }

    public static String detectScriptLanguage(String text) {
        if (TextUtils.isEmpty(text)) {
            return "und";
        }
        if (hasCombiningMark(text)) {
            text = Normalizer.normalize(text, Normalizer.Form.NFC);
        }
        int cjkHan = 0;
        int kana = 0;
        int hangul = 0;
        int latinAscii = 0;
        int latinDiacritic = 0;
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
            } else if ((cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z')) {
                latinAscii++;
            } else if (isLatinDiacriticCodePoint(cp)) {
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
            return classifyLatinText(text);
        }
        return "und";
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    private static boolean isLatinDiacriticCodePoint(int cp) {
        return (cp >= 0x00C0 && cp <= 0x024F) || (cp >= 0x1E00 && cp <= 0x1EFF);
    }

    private static boolean isLatinWordChar(char c) {
        return isAsciiLetter(c) || isLatinDiacriticCodePoint(c) || (c >= 0x0300 && c <= 0x036F);
    }

    private static void scoreDiacriticChar(char c, int[] scores) {
        // Vietnamese extended block (ạ ả ấ ầ ẩ ẫ ậ ắ ằ ẳ ẵ ặ ẹ ... ỹ)
        if (c >= 0x1EA0 && c <= 0x1EF9) {
            scores[IDX_VI] += 7;
            return;
        }
        switch (c) {
            // Vietnamese-exclusive base letters
            case 'đ': case 'Đ': case 'ơ': case 'Ơ': case 'ư': case 'Ư':
                scores[IDX_VI] += 7;
                break;
            case 'ă': case 'Ă':
                scores[IDX_RO] += 4;
                scores[IDX_VI] += 4;
                break;
            // Turkish-specific
            case 'ğ': case 'Ğ': case 'ı': case 'İ':
                scores[IDX_TR] += 7;
                break;
            case 'ş': case 'Ş':
                scores[IDX_TR] += 5;
                scores[IDX_RO] += 3;
                break;
            // Romanian-specific
            case 'ș': case 'Ș': case 'ț': case 'Ț': case 'ţ': case 'Ţ':
                scores[IDX_RO] += 7;
                break;
            case 'î': case 'Î':
                scores[IDX_RO] += 3;
                scores[IDX_FR] += 2;
                break;
            // Polish-specific
            case 'ł': case 'Ł': case 'ą': case 'Ą': case 'ę': case 'Ę':
            case 'ń': case 'Ń': case 'ś': case 'Ś': case 'ź': case 'Ź':
            case 'ż': case 'Ż': case 'ć': case 'Ć':
                scores[IDX_PL] += 7;
                break;
            // Czech-specific
            case 'ř': case 'Ř': case 'ě': case 'Ě': case 'ů': case 'Ů':
            case 'č': case 'Č': case 'š': case 'Š': case 'ž': case 'Ž':
            case 'ď': case 'Ď': case 'ť': case 'Ť': case 'ň': case 'Ň':
                scores[IDX_CS] += 7;
                break;
            case 'ý': case 'Ý':
                scores[IDX_CS] += 4;
                break;
            // Swedish-specific
            case 'å': case 'Å':
                scores[IDX_SV] += 7;
                break;
            // German-specific
            case 'ß': case 'ẞ':
                scores[IDX_DE] += 8;
                break;
            case 'ä': case 'Ä': case 'ö': case 'Ö':
                scores[IDX_DE] += 2;
                scores[IDX_SV] += 2;
                if (c == 'ö' || c == 'Ö') {
                    scores[IDX_TR] += 2;
                }
                break;
            case 'ü': case 'Ü':
                scores[IDX_DE] += 3;
                scores[IDX_TR] += 2;
                scores[IDX_ES] += 1;
                break;
            // Spanish-specific
            case 'ñ': case 'Ñ':
                scores[IDX_ES] += 7;
                break;
            // Portuguese-specific
            case 'ã': case 'Ã': case 'õ': case 'Õ':
                scores[IDX_PT] += 7;
                break;
            // French / Portuguese / Turkish cedilla
            case 'ç': case 'Ç':
                scores[IDX_FR] += 3;
                scores[IDX_PT] += 3;
                scores[IDX_TR] += 2;
                break;
            case 'œ': case 'Œ':
                scores[IDX_FR] += 6;
                break;
            // Shared Romance / Slavic / Vietnamese accents
            case 'é': case 'É':
                scores[IDX_FR] += 2;
                scores[IDX_ES] += 1;
                scores[IDX_PT] += 1;
                scores[IDX_CS] += 1;
                break;
            case 'è': case 'È': case 'à': case 'À': case 'ù': case 'Ù':
                scores[IDX_FR] += 2;
                scores[IDX_IT] += 2;
                break;
            case 'ì': case 'Ì': case 'ò': case 'Ò':
                scores[IDX_IT] += 3;
                break;
            case 'ê': case 'Ê': case 'â': case 'Â': case 'ô': case 'Ô':
                scores[IDX_FR] += 2;
                scores[IDX_PT] += 2;
                if (c == 'â' || c == 'Â') {
                    scores[IDX_RO] += 2;
                }
                break;
            case 'á': case 'Á': case 'í': case 'Í': case 'ó': case 'Ó': case 'ú': case 'Ú':
                scores[IDX_ES] += 1;
                scores[IDX_PT] += 1;
                scores[IDX_CS] += 1;
                if (c == 'ó' || c == 'Ó') {
                    scores[IDX_PL] += 1;
                }
                break;
            case 'ë': case 'Ë': case 'ï': case 'Ï':
                scores[IDX_NL] += 2;
                scores[IDX_FR] += 2;
                break;
            default:
                break;
        }
    }

    private static String foldLatinWordToAscii(String text, int start, int end) {
        StringBuilder sb = new StringBuilder(end - start);
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c >= 0x0300 && c <= 0x036F) {
                continue;
            }
            if (c >= 'A' && c <= 'Z') {
                sb.append((char) (c + 32));
                continue;
            }
            if (c >= 'a' && c <= 'z') {
                sb.append(c);
                continue;
            }
            switch (c) {
                case 'á': case 'à': case 'â': case 'ä': case 'ã': case 'å': case 'ă': case 'ą':
                case 'Á': case 'À': case 'Â': case 'Ä': case 'Ã': case 'Å': case 'Ă': case 'Ą':
                    sb.append('a'); break;
                case 'ç': case 'ć': case 'č': case 'Ç': case 'Ć': case 'Č':
                    sb.append('c'); break;
                case 'ď': case 'đ': case 'Ď': case 'Đ':
                    sb.append('d'); break;
                case 'é': case 'è': case 'ê': case 'ë': case 'ę': case 'ě':
                case 'É': case 'È': case 'Ê': case 'Ë': case 'Ę': case 'Ě':
                    sb.append('e'); break;
                case 'ğ': case 'Ğ':
                    sb.append('g'); break;
                case 'í': case 'ì': case 'î': case 'ï': case 'ı': case 'İ':
                case 'Í': case 'Ì': case 'Î': case 'Ï':
                    sb.append('i'); break;
                case 'ł': case 'Ł':
                    sb.append('l'); break;
                case 'ñ': case 'ń': case 'ň': case 'Ñ': case 'Ń': case 'Ň':
                    sb.append('n'); break;
                case 'ó': case 'ò': case 'ô': case 'ö': case 'õ': case 'ơ':
                case 'Ó': case 'Ò': case 'Ô': case 'Ö': case 'Õ': case 'Ơ':
                    sb.append('o'); break;
                case 'œ': case 'Œ':
                    sb.append("oe"); break;
                case 'ř': case 'Ř':
                    sb.append('r'); break;
                case 'ś': case 'š': case 'ş': case 'ș':
                case 'Ś': case 'Š': case 'Ş': case 'Ș':
                    sb.append('s'); break;
                case 'ß': case 'ẞ':
                    sb.append("ss"); break;
                case 'ť': case 'ţ': case 'ț': case 'Ť': case 'Ţ': case 'Ț':
                    sb.append('t'); break;
                case 'ú': case 'ù': case 'û': case 'ü': case 'ů': case 'ư':
                case 'Ú': case 'Ù': case 'Û': case 'Ü': case 'Ů': case 'Ư':
                    sb.append('u'); break;
                case 'ý': case 'ÿ': case 'Ý': case 'Ÿ':
                    sb.append('y'); break;
                case 'ź': case 'ż': case 'ž': case 'Ź': case 'Ż': case 'Ž':
                    sb.append('z'); break;
                default:
                    if (c >= 0x1EA0 && c <= 0x1EB7) {
                        sb.append('a');
                    } else if (c >= 0x1EB8 && c <= 0x1EC7) {
                        sb.append('e');
                    } else if (c >= 0x1EC8 && c <= 0x1ECB) {
                        sb.append('i');
                    } else if (c >= 0x1ECC && c <= 0x1EE3) {
                        sb.append('o');
                    } else if (c >= 0x1EE4 && c <= 0x1EF1) {
                        sb.append('u');
                    } else if (c >= 0x1EF2 && c <= 0x1EF9) {
                        sb.append('y');
                    }
                    break;
            }
        }
        return sb.toString();
    }

    private static String classifyLatinText(String text) {
        if (hasCombiningMark(text)) {
            text = Normalizer.normalize(text, Normalizer.Form.NFC);
        }
        final int[] langScores = new int[LATIN_LANGS.length];
        final int[] loanwordScores = new int[LATIN_LANGS.length];
        final int[] lexicalHits = new int[LATIN_LANGS.length];
        final int len = text.length();
        int wordCount = 0;
        int latinLetters = 0;
        int nonLoanwordDiacritics = 0;
        int loanwordDiacritics = 0;
        boolean hasSpanishPunct = false;
        int enScore = 0;
        int strongSingleHits = 0;
        int totalLexicalNonEnHits = 0;

        int i = 0;
        while (i < len) {
            // Skip http:// and https:// URLs completely before counting diacritics or Spanish punctuation
            if ((text.regionMatches(true, i, "http://", 0, 7) || text.regionMatches(true, i, "https://", 0, 8))
                    && (i == 0 || !isLatinWordChar(text.charAt(i - 1)))) {
                while (i < len && !Character.isWhitespace(text.charAt(i))) {
                    i++;
                }
                continue;
            }
            char c = text.charAt(i);
            // Skip @mentions / email domains and whitespace/bracket-delimited /paths or /commands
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
            if (c == 0x00BF || c == 0x00A1) { // ¿ ¡ outside URLs/@handles
                hasSpanishPunct = true;
                i++;
                continue;
            }
            if (!isLatinWordChar(c)) {
                i++;
                continue;
            }
            int start = i;
            while (i < len && isLatinWordChar(text.charAt(i))) {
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
            wordCount++;
            String word = foldLatinWordToAscii(text, start, end);
            boolean isLoanword = EN_LOANWORDS.contains(word);
            int tokenDiacritics = 0;
            for (int k = start; k < end; k++) {
                char ch = text.charAt(k);
                if (isAsciiLetter(ch)) {
                    latinLetters++;
                } else if (isLatinDiacriticCodePoint(ch)) {
                    latinLetters++;
                    tokenDiacritics++;
                    if (isLoanword) {
                        scoreDiacriticChar(ch, loanwordScores);
                    } else {
                        scoreDiacriticChar(ch, langScores);
                    }
                }
            }
            if (tokenDiacritics > 0) {
                if (isLoanword) {
                    loanwordDiacritics += tokenDiacritics;
                } else {
                    nonLoanwordDiacritics += tokenDiacritics;
                }
            }
            // Keep French "ça" working via its cedilla while ASCII "ca" stays excluded
            if (end - start == 2 && (text.charAt(start) == 'ç' || text.charAt(start) == 'Ç')
                    && (text.charAt(start + 1) == 'a' || text.charAt(start + 1) == 'A')) {
                langScores[IDX_FR] += 4;
                lexicalHits[IDX_FR]++;
                totalLexicalNonEnHits++;
                strongSingleHits++;
                continue;
            }
            int wordLen = word.length();
            if (wordLen < 2 || wordLen > 18) {
                continue;
            }
            if (EN_STOPWORDS.contains(word)) {
                enScore += 3;
            } else if (EN_SHORT_WORDS.contains(word)) {
                enScore += 1;
            } else {
                int[] weights = WORD_LANG_WEIGHTS.get(word);
                if (weights != null) {
                    boolean matchedAny = false;
                    for (int l = 0; l < LATIN_LANGS.length; l++) {
                        if (weights[l] > 0) {
                            langScores[l] += weights[l];
                            lexicalHits[l]++;
                            matchedAny = true;
                        }
                    }
                    if (matchedAny) {
                        totalLexicalNonEnHits++;
                        if (STRONG_SINGLE_WORDS.contains(word)) {
                            strongSingleHits++;
                        }
                    }
                }
            }
        }

        if (wordCount == 0 || latinLetters < 2) {
            return "und";
        }
        if (hasSpanishPunct) {
            langScores[IDX_ES] += 8;
        }

        // If diacritics occurred ONLY inside recognized English loanwords in an otherwise English text, return "en"
        if (!hasSpanishPunct && nonLoanwordDiacritics == 0 && loanwordDiacritics > 0
                && enScore >= 3 && totalLexicalNonEnHits == 0) {
            return "en";
        }
        // Otherwise fold loanword diacritic scores into langScores so genuine foreign text ("Je bois un café") scores accurately
        if (loanwordDiacritics > 0) {
            for (int l = 0; l < LATIN_LANGS.length; l++) {
                langScores[l] += loanwordScores[l];
            }
        }
        final int totalDiacritics = nonLoanwordDiacritics + loanwordDiacritics;

        int bestIdx = -1;
        int bestScore = 0;
        for (int l = 0; l < LATIN_LANGS.length; l++) {
            if (langScores[l] > bestScore
                    || (langScores[l] == bestScore && bestIdx >= 0 && lexicalHits[l] > lexicalHits[bestIdx])) {
                bestScore = langScores[l];
                bestIdx = l;
            }
        }

        if (totalDiacritics >= 2 || hasSpanishPunct) {
            if (!hasSpanishPunct && enScore >= 9 && totalLexicalNonEnHits == 0 && nonLoanwordDiacritics * 10 <= latinLetters) {
                return "en";
            }
            return bestIdx >= 0 ? LATIN_LANGS[bestIdx] : "und";
        }
        if (totalDiacritics == 1) {
            if (enScore >= 6 && totalLexicalNonEnHits == 0) {
                return "en";
            }
            return bestIdx >= 0 ? LATIN_LANGS[bestIdx] : "und";
        }
        // Pure ASCII Latin text
        if (bestIdx >= 0) {
            if (strongSingleHits >= 1 && enScore == 0 && wordCount <= 8) {
                return LATIN_LANGS[bestIdx];
            }
            if (bestScore >= 4 && bestScore > enScore && (lexicalHits[bestIdx] >= 2 || strongSingleHits >= 1)) {
                return LATIN_LANGS[bestIdx];
            }
        }
        return "en";
    }
}
