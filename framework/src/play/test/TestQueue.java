package play.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PF-264: the test classes of one run of Gradle's test task, shared by the run's JVMs, so that a
 * JVM takes the next waiting class as soon as it frees, whichever JVM Gradle dealt it to. Gradle
 * deals the classes in turn, and each JVM runs its share only once the deal is over, so a JVM
 * that drew short classes used to sit idle while another worked through long ones.
 *
 * <p>
 * The directory, which the play1 plugin names in {@code -Dplay.test.queue} and empties before
 * each run, holds:
 * <ul>
 * <li>{@code run/jvms/<pid>}, a JVM of the run, written before Play starts in it, and
 * {@code <pid>.published} once its classes are in {@code run/classes};</li>
 * <li>{@code run/classes/<file>}, a class a JVM was dealt: its name, then the unique ids of the
 * tests JUnit selected in it, one per line, moved into place whole;</li>
 * <li>{@code run/claimed/<file>}, created by the JVM that runs the class: the file system's
 * atomic create decides between JVMs that claim it at once;</li>
 * <li>{@code run/done/<file>}, the class's name and its time in milliseconds, which the plugin
 * merges into {@code durations} before the next run.</li>
 * </ul>
 * A JVM takes the waiting class that took longest in the runs before, and a class with no time
 * yet before any of those, in name order. It stops when no class waits and every other JVM of
 * the run that is still alive has published its own.
 */
final class TestQueue {

    /** The system property, or JUnit configuration parameter, that names the directory. */
    static final String DIR = "play.test.queue";

    private static final long POLL_MS = 20;

    /** A class of the run: its name, its tests' unique ids, and the name of its files. */
    record Entry(String className, List<String> tests, String file) {
    }

    private final Path classes;
    private final Path claimed;
    private final Path done;
    private final Path jvms;
    private final long self;
    private final Map<String, Long> durations;
    private final Map<String, Entry> published = new HashMap<>();
    private final Set<String> ended = new HashSet<>();

    TestQueue(Path dir, long self) {
        Path run = dir.resolve("run");
        this.classes = run.resolve("classes");
        this.claimed = run.resolve("claimed");
        this.done = run.resolve("done");
        this.jvms = run.resolve("jvms");
        this.self = self;
        this.durations = readDurations(dir.resolve("durations"));
    }

    /** PlayTestSession's call, before Play starts: joins the run when the plugin named a queue. */
    static void joinRun() {
        String dir = System.getProperty(DIR);
        if (dir != null && !dir.isBlank()) {
            new TestQueue(Path.of(dir), ProcessHandle.current().pid()).join();
        }
    }

    /**
     * Counts this JVM in the run, so that a JVM that runs out of classes waits for this one's
     * instead of ending. Before Play starts in it is long before any JVM of the run can have run
     * out.
     */
    void join() {
        try {
            Files.createDirectories(jvms);
            Files.writeString(jvms.resolve(String.valueOf(self)), "");
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot join the test queue in " + jvms, e);
        }
    }

    /** Offers this JVM's classes to every JVM of the run, each with the ids of its tests. */
    void publish(Map<String, List<String>> testsByClass) {
        try {
            Files.createDirectories(classes);
            Files.createDirectories(jvms);
            for (Map.Entry<String, List<String>> each : testsByClass.entrySet()) {
                String file = fileName(each.getKey());
                Path partial = classes.resolve("." + file);
                List<String> lines = new ArrayList<>();
                lines.add(each.getKey());
                lines.addAll(each.getValue());
                Files.write(partial, lines, StandardCharsets.UTF_8);
                Files.move(partial, classes.resolve(file), StandardCopyOption.ATOMIC_MOVE);
            }
            Files.writeString(jvms.resolve(self + ".published"), "");
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot publish this JVM's test classes in " + classes, e);
        }
    }

    /** The next class for this JVM to run, which no other JVM will run, or null when none is left. */
    Entry next() {
        try {
            while (true) {
                // before the listing: a JVM's classes are in place before its mark is
                boolean allPublished = !othersStillToPublish();
                Set<String> taken = names(claimed);
                readPublished();
                List<Entry> waiting = new ArrayList<>();
                for (Entry entry : published.values()) {
                    if (!taken.contains(entry.file())) {
                        waiting.add(entry);
                    }
                }
                if (waiting.isEmpty()) {
                    if (allPublished) {
                        return null;
                    }
                    try {
                        Thread.sleep(POLL_MS);
                    } catch (InterruptedException e) {
                        // An interrupt a test left must not end the run here with classes
                        // still to come, which no JVM would then run: the sleep has cleared it.
                    }
                    continue;
                }
                waiting.sort(order());
                Files.createDirectories(claimed);
                for (Entry entry : waiting) {
                    try {
                        Files.createFile(claimed.resolve(entry.file()));
                        return entry;
                    } catch (FileAlreadyExistsException another) {
                        // claimed meanwhile
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the test queue in " + classes.getParent(), e);
        }
    }

    /** Records how long the class took, for the next run's order. */
    void done(Entry entry, long millis) {
        try {
            Files.createDirectories(done);
            Files.writeString(done.resolve(entry.file()), entry.className() + "\t" + millis + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot record a test class's time in " + done, e);
        }
    }

    /** Classes without a time first, in name order, then the longest first. */
    private Comparator<Entry> order() {
        return Comparator.<Entry>comparingLong(entry -> -durations.getOrDefault(entry.className(), Long.MAX_VALUE))
                .thenComparing(Entry::className);
    }

    private boolean othersStillToPublish() throws IOException {
        for (String name : names(jvms)) {
            // a JVM's own file is its pid alone: anything else is its mark, or a file no JVM wrote
            if (name.isEmpty() || !name.chars().allMatch(Character::isDigit) || name.equals(String.valueOf(self))
                    || ended.contains(name)) {
                continue;
            }
            if (Files.exists(jvms.resolve(name + ".published"))) {
                continue;
            }
            // the JVMs of a run are forked on one machine, so a pid names one of them
            boolean alive = ProcessHandle.of(Long.parseLong(name)).map(ProcessHandle::isAlive).orElse(false);
            if (alive) {
                return true;
            }
            ended.add(name);
        }
        return false;
    }

    private void readPublished() throws IOException {
        for (String file : names(classes)) {
            if (!file.startsWith(".") && !published.containsKey(file)) {
                List<String> lines = Files.readAllLines(classes.resolve(file), StandardCharsets.UTF_8);
                published.put(file, new Entry(lines.get(0), List.copyOf(lines.subList(1, lines.size())), file));
            }
        }
    }

    private static Set<String> names(Path dir) throws IOException {
        Set<String> names = new HashSet<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path entry : entries) {
                names.add(entry.getFileName().toString());
            }
        } catch (NoSuchFileException none) {
            // nothing there yet
        }
        return names;
    }

    /**
     * A class's files are named after it, with its hash, so that two names that differ only in
     * case get two files on a file system that ignores case, as macOS's and Windows' do.
     */
    static String fileName(String className) {
        return className.replaceAll("[^A-Za-z0-9._$-]", "_") + "-" + Integer.toHexString(className.hashCode());
    }

    private static Map<String, Long> readDurations(Path file) {
        Map<String, Long> durations = new HashMap<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                int tab = line.indexOf('\t');
                if (tab > 0) {
                    try {
                        durations.put(line.substring(0, tab), Long.parseLong(line.substring(tab + 1).trim()));
                    } catch (NumberFormatException ignored) {
                        // a line no run of the plugin wrote: the class keeps no time
                    }
                }
            }
        } catch (NoSuchFileException none) {
            // the first run, or the first since the queue's directory was deleted
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
        return durations;
    }
}
