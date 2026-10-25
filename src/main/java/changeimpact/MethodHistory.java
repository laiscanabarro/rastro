package changeimpact;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevSort;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.util.io.DisabledOutputStream;

import changeimpact.ChangedMethods.MethodSpan;
import spoon.Launcher;
import spoon.reflect.CtModel;
import spoon.reflect.cu.SourcePosition;
import spoon.reflect.declaration.CtConstructor;
import spoon.reflect.declaration.CtExecutable;
import spoon.reflect.declaration.CtMethod;
import spoon.reflect.visitor.filter.TypeFilter;

/**
 * Changed methods of each commit, mined once and kept in an incremental cache file (one line per commit:
 * "sha&lt;TAB&gt;key&lt;TAB&gt;key..."). Commits already in the cache are not parsed again, so the first run over a
 * long history is slow and later runs only process new commits.
 *
 * Only the changed .java files of each commit are parsed (before and after versions), without the rest of the
 * project, which is why keys are normalized (MethodKeys).
 *
 * The commits covered follow the same filter as CoChange (no merges, 1 to maxFilesPerCommit .java files), so
 * every commit CoChange asks about is in the cache.
 */
public class MethodHistory {

    private final Map<String, Set<String>> changedByCommit = new HashMap<>();
    private final Path cacheFile;
    private int parseFailures;

    private MethodHistory(Path cacheFile) {
        this.cacheFile = cacheFile;
    }

    /** Loads the cache and processes the commits reachable from 'end' that are not in it yet (at most maxNew). */
    public static MethodHistory load(Repository repo, ObjectId end, int maxFilesPerCommit, Path cacheFile, int maxNew) throws IOException {
        MethodHistory history = new MethodHistory(cacheFile);
        history.read();
        history.update(repo, end, maxFilesPerCommit, maxNew);
        return history;
    }

    public Set<String> changedMethods(ObjectId commit) {
        Set<String> methods = changedByCommit.get(commit.name());
        if (methods == null) {
            throw new IllegalStateException("Commit " + commit.name() + " is not in the method cache " + cacheFile);
        }
        return methods;
    }

    private void read() throws IOException {
        if (!Files.exists(cacheFile)) {
            return;
        }
        for (String line : Files.readAllLines(cacheFile)) {
            String[] parts = line.split("\t");
            Set<String> methods = new TreeSet<>(List.of(parts).subList(1, parts.length));
            changedByCommit.put(parts[0], methods);
        }
    }

    private void update(Repository repo, ObjectId end, int maxFilesPerCommit, int maxNew) throws IOException {
        Files.createDirectories(cacheFile.toAbsolutePath().getParent());
        int processed = 0;
        long start = System.currentTimeMillis();
        try (RevWalk walk = new RevWalk(repo);
             DiffFormatter df = new DiffFormatter(DisabledOutputStream.INSTANCE);
             BufferedWriter out = Files.newBufferedWriter(cacheFile, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            walk.sort(RevSort.TOPO);
            walk.markStart(walk.parseCommit(end));
            df.setRepository(repo);
            df.setDetectRenames(true);

            RevCommit commit;
            while (processed < maxNew && (commit = walk.next()) != null) {
                if (commit.getParentCount() != 1 || changedByCommit.containsKey(commit.name())) {
                    continue;
                }
                RevCommit parent = commit.getParent(0);
                walk.parseHeaders(parent);
                List<DiffEntry> javaEntries = new ArrayList<>();
                for (DiffEntry entry : df.scan(parent.getTree(), commit.getTree())) {
                    if (entry.getOldPath().endsWith(".java") || entry.getNewPath().endsWith(".java")) {
                        javaEntries.add(entry);
                    }
                }
                if (javaEntries.isEmpty() || javaEntries.size() > maxFilesPerCommit) {
                    continue;
                }

                Set<String> methods = extract(repo, df, javaEntries);
                changedByCommit.put(commit.name(), methods);
                out.write(commit.name() + (methods.isEmpty() ? "" : "\t" + String.join("\t", methods)));
                out.newLine();
                out.flush(); // every line is a finished commit, so an interrupted run loses nothing
                if (++processed % 100 == 0) {
                    System.out.printf(Locale.ROOT, "  %d new commits (%.1f s/commit)%n", processed, (System.currentTimeMillis() - start) / 1000.0 / processed);
                }
            }
        }
        if (processed > 0) {
            System.out.printf(Locale.ROOT, "Method cache: %d new commits in %.0f s, %d in total, %d parse failures%n",
                    processed, (System.currentTimeMillis() - start) / 1000.0, changedByCommit.size(), parseFailures);
        }
    }

    /** Writes both versions of the changed files to a temporary directory, parses them and compares. */
    private Set<String> extract(Repository repo, DiffFormatter df, List<DiffEntry> javaEntries) throws IOException {
        Path dir = Files.createTempDirectory("change-impact-methods");
        try {
            Path beforeDir = Files.createDirectories(dir.resolve("before"));
            Path afterDir = Files.createDirectories(dir.resolve("after"));
            for (DiffEntry entry : javaEntries) {
                if (entry.getChangeType() != DiffEntry.ChangeType.ADD) {
                    write(repo, entry.getOldId().toObjectId(), beforeDir.resolve(entry.getOldPath()));
                }
                if (entry.getChangeType() != DiffEntry.ChangeType.DELETE) {
                    write(repo, entry.getNewId().toObjectId(), afterDir.resolve(entry.getNewPath()));
                }
            }
            Map<String, List<MethodSpan>> before = spans(beforeDir);
            Map<String, List<MethodSpan>> after = spans(afterDir);

            Set<String> methods = new TreeSet<>();
            for (DiffEntry entry : javaEntries) {
                methods.addAll(ChangedMethods.changed(
                        before.getOrDefault(entry.getOldPath(), List.of()),
                        after.getOrDefault(entry.getNewPath(), List.of()),
                        df.toFileHeader(entry).toEditList()));
            }
            return methods;
        } finally {
            deleteRecursively(dir);
        }
    }

    /** Relative path -> methods and constructors declared in it, with their line ranges. */
    private Map<String, List<MethodSpan>> spans(Path root) {
        Map<String, List<MethodSpan>> result = new HashMap<>();
        if (isEmpty(root)) {
            return result;
        }
        Launcher launcher = new Launcher();
        launcher.addInputResource(root.toString());
        launcher.getEnvironment().setNoClasspath(true);
        launcher.getEnvironment().setComplianceLevel(17);
        launcher.getEnvironment().setCommentEnabled(false);
        launcher.getEnvironment().setIgnoreSyntaxErrors(true);
        CtModel model;
        try {
            model = launcher.buildModel();
        } catch (RuntimeException e) {
            parseFailures++;
            return result;
        }
        for (CtExecutable<?> ex : model.getElements(new TypeFilter<CtExecutable<?>>(CtExecutable.class))) {
            if (!(ex instanceof CtMethod<?>) && !(ex instanceof CtConstructor<?>)) {
                continue; // lambdas and anonymous executables are CtExecutable too
            }
            SourcePosition p = ex.getPosition();
            if (!p.isValidPosition() || p.getFile() == null) {
                continue;
            }
            String key;
            try {
                key = CallGraph.key(ex.getReference());
            } catch (RuntimeException e) {
                // A method recovered from a syntax error may lack its type (getReference throws); skip just it
                parseFailures++;
                continue;
            }
            String path = root.toAbsolutePath().relativize(p.getFile().toPath().toAbsolutePath()).toString().replace('\\', '/');
            result.computeIfAbsent(path, k -> new ArrayList<>()).add(new MethodSpan(key, p.getLine(), p.getEndLine()));
        }
        return result;
    }

    private static void write(Repository repo, ObjectId blob, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        Files.write(target, repo.open(blob).getBytes());
    }

    private static boolean isEmpty(Path dir) {
        try (Stream<Path> files = Files.list(dir)) {
            return files.findAny().isEmpty();
        } catch (IOException e) {
            return true;
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }

    /**
     * Builds/updates the cache and, for each given method key, prints its top method-level co-changes.
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("Usage: <repository> <end-ref> <cache-file> <max-new-commits> [method-key...]");
            System.exit(1);
            return;
        }
        try (Repository repo = GitDiff.open(new File(args[0]).getAbsoluteFile())) {
            ObjectId end = repo.resolve(args[1]);
            if (end == null) {
                System.err.println("Reference '" + args[1] + "' not found.");
                System.exit(1);
                return;
            }
            MethodHistory history = load(repo, end, 30, Path.of(args[2]), Integer.parseInt(args[3]));
            if (args.length == 4) {
                return;
            }
            CoChange coChange = new CoChange(repo, end, new MethodExtractor(history), 30);
            for (int i = 4; i < args.length; i++) {
                String key = MethodKeys.normalize(args[i]);
                List<CoChange.Result> results = coChange.coChanged(key, 2);
                System.out.println("\n* " + key + " (changed in " + coChange.commits(key) + " commits)");
                for (CoChange.Result r : results.subList(0, Math.min(10, results.size()))) {
                    System.out.printf(Locale.ROOT, "    %.2f  %3d  %s%n", r.confidence(), r.support(), r.entity());
                }
            }
        }
    }
}
