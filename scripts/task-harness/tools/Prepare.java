import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Builds the source tree the task harness compiles, from app/src, never by
 * re-typing the code under test:
 * <ul>
 * <li>COPIES TaskManager, TaskRunnable and every task in manager/tasks,
 *     TaskRepository, TaskEvent, SingleLiveEvent, Download, ServiceActions,
 *     IntentActions, Keys, NotificationID, ItemLists, ProgressThrottle,
 *     MediaTags;</li>
 * <li>SPLICES Utils.isFileWriteable, UrlParser.parseFilePath (+ NAME_COUNTER)
 *     and FileUriHelper.baseNameOf / shortenAtWord (+ what they call)
 *     verbatim into small classes: the real Utils, UrlParser and
 *     FileUriHelper drag in half the app;</li>
 * <li>applies the named MUTATIONS (teeth checks), each by an anchor that
 *     must match exactly the expected number of times, or the build fails;</li>
 * <li>generates R with an id for every R.type.name the copies use.</li>
 * </ul>
 * The AudioExtractor AudioEncodeTask drives is the harness's own (stub/,
 * com.solarized.firedown.hls), scripted by FakeExtractor.
 * usage: java tools/Prepare.java &lt;repo-root&gt; &lt;out-src&gt; [--mutate=a,b]
 */
public class Prepare {

    static Path app, out;

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args[0]);
        out = Paths.get(args[1]);
        Set<String> mutations = new LinkedHashSet<>();
        for (String a : Arrays.copyOfRange(args, 2, args.length)) {
            if (a.startsWith("--mutate=") && a.length() > 9) mutations.addAll(Arrays.asList(a.substring(9).split(",")));
        }
        app = root.resolve("app/src/main/java/com/solarized/firedown");

        try (Stream<Path> s = Files.list(app.resolve("manager/tasks"))) {
            for (Path p : (Iterable<Path>) s.filter(f -> f.toString().endsWith(".java")).sorted()::iterator) {
                copy("manager/tasks/" + p.getFileName());
            }
        }
        for (String f : List.of("data/repository/TaskRepository.java", "data/TaskEvent.java", "data/SingleLiveEvent.java",
                "data/Download.java", "data/DownloadProgress.java", "manager/ServiceActions.java", "IntentActions.java", "Keys.java",
                "utils/NotificationID.java", "manager/ItemLists.java",
                "manager/ProgressThrottle.java", "utils/MediaTags.java")) {
            copy(f);
        }
        spliceUtils();
        spliceUrlParser();
        spliceFileUriHelper();
        for (String m : mutations) mutate(m);
        generateR();
    }

    /* ── io ────────────────────────────────────────────────────────────── */

    static String read(String rel) throws IOException {
        return Files.readString(app.resolve(rel), StandardCharsets.UTF_8);
    }

    static Path target(String rel) {
        return out.resolve("com/solarized/firedown").resolve(rel);
    }

    static void write(String rel, String text) throws IOException {
        Path t = target(rel);
        Files.createDirectories(t.getParent());
        Files.writeString(t, text, StandardCharsets.UTF_8);
    }

    static void copy(String rel) throws IOException {
        write(rel, read(rel));
    }

    /* ── splicing ──────────────────────────────────────────────────────── */

    /** The member whose declaration matches {@code signature}, from the
     *  start of its line to its matching closing brace. */
    static String extractMethod(String src, String signature) {
        Matcher m = Pattern.compile(signature).matcher(src);
        if (!m.find()) throw new IllegalStateException("method not found: " + signature);
        int lineStart = src.lastIndexOf('\n', m.start()) + 1;
        if (m.find()) throw new IllegalStateException("method matched twice: " + signature);
        int open = src.indexOf('{', lineStart);
        int depth = 0;
        for (int i = open; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '"' || c == '\'') {
                char q = c;
                for (i++; i < src.length() && src.charAt(i) != q; i++) if (src.charAt(i) == '\\') i++;
                continue;
            }
            if (c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '/') { i = src.indexOf('\n', i); continue; }
            if (c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '*') { i = src.indexOf("*/", i) + 1; continue; }
            if (c == '{') depth++;
            if (c == '}' && --depth == 0) return src.substring(lineStart, i + 1);
        }
        throw new IllegalStateException("unbalanced braces after " + signature);
    }

    static String extractField(String src, String declaration) {
        Matcher m = Pattern.compile("(?m)^[ \\t]*" + declaration + "[^;]*;").matcher(src);
        if (!m.find()) throw new IllegalStateException("field not found: " + declaration);
        return m.group();
    }

    static void spliceUtils() throws IOException {
        String src = read("utils/Utils.java");
        String text = "package com.solarized.firedown.utils;\n\n"
                + "import android.util.Log;\n\nimport org.apache.commons.io.FilenameUtils;\n\n"
                + "import java.io.File;\nimport java.io.FileOutputStream;\nimport java.io.IOException;\n\n"
                + "/* GENERATED by scripts/task-harness/tools/Prepare.java: the methods below are\n"
                + " * spliced verbatim from app/src/main/java/com/solarized/firedown/utils/Utils.java. */\n"
                + "public class Utils {\n\n    private static final String TAG = \"Utils\";\n\n"
                + extractMethod(src, "public static boolean isFileWriteable\\(File \\w+\\)") + "\n}\n";
        write("utils/Utils.java", text);
    }

    static void spliceUrlParser() throws IOException {
        String src = read("manager/UrlParser.java");
        String text = "package com.solarized.firedown.manager;\n\n"
                + "import java.util.Random;\nimport java.util.regex.Matcher;\nimport java.util.regex.Pattern;\n\n"
                + "/* GENERATED by scripts/task-harness/tools/Prepare.java: spliced verbatim from\n"
                + " * app/src/main/java/com/solarized/firedown/manager/UrlParser.java. */\n"
                + "public class UrlParser {\n\n"
                + extractField(src, "private static final Pattern NAME_COUNTER") + "\n\n"
                + extractMethod(src, "public static String parseFilePath\\(String \\w+\\)") + "\n}\n";
        write("manager/UrlParser.java", text);
    }

    static void spliceFileUriHelper() throws IOException {
        String src = read("utils/FileUriHelper.java");
        String text = "package com.solarized.firedown.utils;\n\n"
                + "import org.apache.commons.io.FilenameUtils;\n\n"
                + "/* GENERATED by scripts/task-harness/tools/Prepare.java: spliced verbatim from\n"
                + " * app/src/main/java/com/solarized/firedown/utils/FileUriHelper.java. */\n"
                + "public class FileUriHelper {\n\n"
                + extractField(src, "private static final java\\.util\\.Set<String> NOT_SENTENCE_ENDS") + "\n\n"
                + extractMethod(src, "static boolean isFileExtension\\(String \\w+\\)") + "\n\n"
                + extractMethod(src, "public static String baseNameOf\\(String \\w+\\)") + "\n\n"
                + extractMethod(src, "public static String shortenAtWord\\(String \\w+, int \\w+\\)") + "\n\n"
                + extractMethod(src, "private static boolean isSentenceEnd\\(String \\w+, int \\w+\\)") + "\n\n"
                + extractMethod(src, "static String truncateWholeChars\\(String \\w+, int \\w+\\)") + "\n}\n";
        write("utils/FileUriHelper.java", text);
    }

    /* ── mutations ─────────────────────────────────────────────────────── */

    record Edit(String file, String regex, String replacement, int expected) {}

    static final Map<String, List<Edit>> MUTANTS = Map.of(
            // The running task back in an INSTANCE field: a second TaskManager
            // instance cannot reach the first one's task.
            "instance-runnable", List.of(
                    new Edit("manager/tasks/TaskManager.java",
                            Pattern.quote("private static volatile TaskRunnable sCurrentRunnable;"),
                            "private volatile TaskRunnable sCurrentRunnable; /* MUTANT: instance field */", 1)),
            // The old shared inputs: the running task reads the file list
            // the LATEST start carried.
            "shared-inputs", List.of(
                    new Edit("manager/tasks/TaskManager.java",
                            Pattern.quote("private static volatile Job sCurrentJob;"),
                            "private static volatile Job sCurrentJob;\n    private static volatile Job sLatestJob; /* MUTANT */", 1),
                    new Edit("manager/tasks/TaskManager.java",
                            Pattern.quote("mTaskRepository.onTaskQueued();"),
                            "mTaskRepository.onTaskQueued();\n            sLatestJob = job; /* MUTANT */", 1),
                    new Edit("manager/tasks/TaskManager.java",
                            "(public ArrayList<DownloadEntity> getQueueList\\(\\) \\{\\s*Job job = )sCurrentJob;",
                            "$1sLatestJob; /* MUTANT */", 1)),
            // AudioEncodeTask.stop() without its null check on the
            // extractor (the shipped NPE, then on the native encoder): a
            // Cancel before the extractor exists, or run()'s own stop()
            // after the task cleared the field, throws.
            "audio-stop-npe", List.of(
                    new Edit("manager/tasks/AudioEncodeTask.java",
                            "AudioExtractor extractor = mExtractor;\\s*if \\(extractor != null\\) \\{\\s*extractor\\.stop\\(\\);\\s*\\}",
                            "mExtractor.stop(); /* MUTANT: no null check */", 1)),
            // A source cut short announced as a success too: two Finished
            // events for one task (the UI acts on both).
            "cutshort-announces", List.of(
                    new Edit("manager/tasks/AudioEncodeTask.java",
                            Pattern.quote("finish(source, outFile, kind, false);"),
                            "finish(source, outFile, kind, true); /* MUTANT */", 1)),
            // The source's descriptor never closed: one fd leaked per
            // extraction (the FileInputStream built on it does not own it).
            "pfd-leak", List.of(
                    new Edit("manager/tasks/AudioEncodeTask.java",
                            "pfd\\.close\\(\\);",
                            "if (pfd == null) pfd.close(); /* MUTANT: never closed (kept compiling: the catch still needs an IOException) */", 1)),
            // The new row keeps the source's id: the video's row is replaced
            // by its audio.
            "audio-same-id", List.of(
                    new Edit("manager/tasks/AudioEncodeTask.java",
                            "audio\\.setId\\([^;]*\\);",
                            "/* MUTANT: id kept */", 1)),
            // run() resets the stop flag: a Cancel that landed before the
            // task started is thrown away.
            "reset-stop", List.of(
                    new Edit("manager/tasks/TaskRunnable.java",
                            "(public void run\\(\\) \\{)",
                            "$1\n        mIsStopped = false; /* MUTANT */", 1)),
            // Safe Folder names in the notification: the shade and the lock
            // screen show a vault file's name.
            "vault-names", List.of(
                    new Edit("manager/tasks/TaskManager.java",
                            "(private static boolean namesArePrivate\\(String action, @NonNull ArrayList<DownloadEntity> entities\\) \\{)",
                            "$1\n        if (true) return false; /* MUTANT */", 1)),
            // The browser's Cancelled (not the task's) clearing the running
            // task: a screen that comes up mid-task shows no bar.
            "cancel-clears-running", List.of(
                    new Edit("data/repository/TaskRepository.java",
                            Pattern.quote("} else if (event instanceof TaskEvent.Finished) {"),
                            "} else if (event instanceof TaskEvent.Finished || event instanceof TaskEvent.Cancelled) { /* MUTANT */", 1)),
            // The line read at every re-post: it follows an entity renamed
            // mid-task (the harness renames the running job's entity at the
            // first Progress, as a task changing the entities it was handed
            // would; the vault tasks re-point theirs).
            "live-text", List.of(
                    new Edit("manager/tasks/TaskManager.java",
                            Pattern.quote(".setContentText(job.notificationText)"),
                            ".setContentText(notificationTextFor(job.action, job.entities)) /* MUTANT */", 1)));

    static void mutate(String name) throws IOException {
        List<Edit> edits = MUTANTS.get(name);
        if (edits == null) throw new IllegalArgumentException("unknown mutation " + name + " (known: " + MUTANTS.keySet() + ")");
        for (Edit e : edits) {
            Path t = target(e.file());
            String src = Files.readString(t, StandardCharsets.UTF_8);
            Matcher m = Pattern.compile(e.regex()).matcher(src);
            int n = 0;
            while (m.find()) n++;
            if (n != e.expected()) {
                throw new IllegalStateException("mutation " + name + ": anchor /" + e.regex() + "/ matched " + n
                        + " time(s) in " + e.file() + ", expected " + e.expected() + " (the code moved; update the mutant)");
            }
            Files.writeString(t, src.replaceAll(e.regex(), e.replacement()), StandardCharsets.UTF_8);
        }
        System.err.println("mutation applied: " + name);
    }

    /* ── R ─────────────────────────────────────────────────────────────── */

    static void generateR() throws IOException {
        Pattern ref = Pattern.compile("(?<![\\w.])R\\.(\\w+)\\.(\\w+)");
        Map<String, Set<String>> ids = new TreeMap<>();
        try (Stream<Path> s = Files.walk(out)) {
            for (Path p : (Iterable<Path>) s.filter(f -> f.toString().endsWith(".java"))::iterator) {
                Matcher m = ref.matcher(Files.readString(p, StandardCharsets.UTF_8));
                while (m.find()) ids.computeIfAbsent(m.group(1), k -> new TreeSet<>()).add(m.group(2));
            }
        }
        StringBuilder sb = new StringBuilder("package com.solarized.firedown;\n\n/* GENERATED by Prepare.java: every R.type.name the copied sources use. */\npublic final class R {\n");
        int type = 1;
        for (Map.Entry<String, Set<String>> e : ids.entrySet()) {
            sb.append("    public static final class ").append(e.getKey()).append(" {\n");
            int n = 1;
            for (String name : e.getValue()) {
                sb.append("        public static final int ").append(name).append(" = 0x7f")
                        .append(String.format("%02x%04x", type, n++)).append(";\n");
            }
            sb.append("    }\n");
            type++;
        }
        sb.append("}\n");
        write("R.java", sb.toString());
    }
}
