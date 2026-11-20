package changeimpact;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.Edit;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevSort;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.util.io.DisabledOutputStream;

/**
 * Pilot evaluation at file level. For each historical commit, each changed application file (the seed) is treated
 * as "the change", and each approach predicts the other files changed in the commit.
 *
 * To avoid data leakage, everything is computed on the commit's parent: co-change uses the history up to the
 * parent, and the call graph is built from the parent's source, with the changed methods taken from the old side
 * of the diff. Otherwise the graph could find calls that the commit itself added.
 *
 * Usage: &lt;repository&gt; &lt;classpath-file&gt; &lt;end-ref&gt; [max-commits] [output-csv]
 */
public class Evaluation {

    private static final int MAX_FILES_PER_COMMIT = 30;
    private static final int MIN_SUPPORT = 2;
    private static final int[] KS = {5, 10};
    private static final List<String> RANKED = List.of("co-change", "tiered", "depth-first", "tiered-bidir");

    /** A seed and its changed lines on the parent side of the diff. */
    record Query(String seed, Set<Integer> oldLines) {}

    record Sample(ObjectId commit, ObjectId parent, List<DiffEntry> javaEntries, List<Query> queries) {}

    private final Repository repo;
    private final String[] classpath;
    private final GroundTruth groundTruth = new CommitGroundTruth();
    private final Map<String, List<double[]>> results = new LinkedHashMap<>();

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: <repository> <classpath-file> <end-ref> [max-commits] [output-csv]");
            System.exit(1);
            return;
        }
        File repoDir = new File(args[0]).getAbsoluteFile();
        String[] classpath = Files.readString(Path.of(args[1])).trim().split(File.pathSeparator);
        int maxCommits = args.length > 3 ? Integer.parseInt(args[3]) : 100;
        Path csv = Path.of(args.length > 4 ? args[4] : "evaluation.csv");

        try (Repository repo = GitDiff.open(repoDir)) {
            ObjectId end = repo.resolve(args[2]);
            if (end == null) {
                System.err.println("Reference '" + args[2] + "' not found.");
                System.exit(1);
                return;
            }
            new Evaluation(repo, classpath).run(end, maxCommits, csv);
        }
    }

    Evaluation(Repository repo, String[] classpath) {
        this.repo = repo;
        this.classpath = classpath;
    }

    void run(ObjectId end, int maxCommits, Path csv) throws IOException {
        List<Sample> samples = selectSamples(end, maxCommits);
        int queries = samples.stream().mapToInt(s -> s.queries().size()).sum();
        System.out.println("Commits: " + samples.size() + ", queries (seeds): " + queries);

        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(csv))) {
            out.println("commit,seed,seed_methods,new_files_excluded,category,approach,predicted,truth,"
                    + "precision,recall,f1,p_at_5,p_at_10,r_at_5,r_at_10");
            int i = 0;
            for (Sample sample : samples) {
                System.out.println("[" + (++i) + "/" + samples.size() + "] " + sample.commit().abbreviate(8).name());
                evaluate(sample, out);
                out.flush();
            }
        }
        printSummary();
        System.out.println("\nPer-query results: " + csv.toAbsolutePath());
    }

    /**
     * Most recent commits reachable from 'end' (children first) without merges, with 2 to MAX_FILES_PER_COMMIT
     * .java files and at least one modified application file (a seed must exist at the parent).
     */
    private List<Sample> selectSamples(ObjectId end, int maxCommits) throws IOException {
        List<Sample> samples = new ArrayList<>();
        try (RevWalk walk = new RevWalk(repo);
             DiffFormatter df = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            walk.sort(RevSort.TOPO);
            walk.markStart(walk.parseCommit(end));
            df.setRepository(repo);
            df.setDetectRenames(true);

            RevCommit commit;
            while (samples.size() < maxCommits && (commit = walk.next()) != null) {
                if (commit.getParentCount() != 1) {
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
                if (javaEntries.size() < 2 || javaEntries.size() > MAX_FILES_PER_COMMIT) {
                    continue;
                }
                List<Query> queries = new ArrayList<>();
                for (DiffEntry entry : javaEntries) {
                    if (entry.getChangeType() == DiffEntry.ChangeType.MODIFY && FileComparison.isApplication(entry.getOldPath())) {
                        queries.add(new Query(entry.getOldPath(), oldLines(df, entry)));
                    }
                }
                if (!queries.isEmpty()) {
                    samples.add(new Sample(commit.copy(), parent.copy(), javaEntries, queries));
                }
            }
        }
        return samples;
    }

    /** Changed lines on the parent side (1-based); a pure insertion marks the line where it happened. */
    private static Set<Integer> oldLines(DiffFormatter df, DiffEntry entry) throws IOException {
        Set<Integer> lines = new TreeSet<>();
        for (Edit edit : df.toFileHeader(entry).toEditList()) {
            int begin = edit.getBeginA() + 1;
            int end = Math.max(edit.getEndA(), begin);
            for (int l = begin; l <= end; l++) {
                lines.add(l);
            }
        }
        return lines;
    }

    private void evaluate(Sample sample, PrintWriter out) throws IOException {
        Path source = extractSources(repo, sample.parent());
        try {
            CallGraph graph = new CallGraph(source.toFile(), classpath);
            CoChange coChange = new CoChange(repo, sample.parent(), new FileExtractor(), MAX_FILES_PER_COMMIT);
            Set<String> existing = GitDiff.javaFilesAt(repo, sample.parent());
            long newFiles = sample.javaEntries().stream()
                    .filter(e -> e.getChangeType() == DiffEntry.ChangeType.ADD || e.getChangeType() == DiffEntry.ChangeType.COPY)
                    .count();

            for (Query query : sample.queries()) {
                Set<String> methods = graph.methodsAt(source.resolve(query.seed()), query.oldLines());
                Set<String> truth = groundTruth.truth(sample.javaEntries(), query.seed());
                Map<String, List<String>> predictions = predictions(query.seed(), graph, methods, coChange, existing);

                record Category(String name, Predicate<String> filter) {}
                for (Category category : List.of(new Category("application", FileComparison::isApplication), new Category("test", FileComparison::isTest))) {
                    Set<String> categoryTruth = filter(truth, category.filter());
                    if (categoryTruth.isEmpty()) {
                        continue; // nothing to predict in this category: the query does not count for it
                    }
                    for (Map.Entry<String, List<String>> p : predictions.entrySet()) {
                        List<String> predicted = new ArrayList<>(filter(p.getValue(), category.filter()));
                        double[] m = metrics(p.getKey(), predicted, categoryTruth);
                        results.computeIfAbsent(category.name() + " | " + p.getKey(), k -> new ArrayList<>()).add(m);
                        out.println(String.join(",", sample.commit().abbreviate(8).name(), query.seed(),
                                String.valueOf(methods.size()), String.valueOf(newFiles), category.name(), p.getKey(),
                                String.valueOf(predicted.size()), String.valueOf(categoryTruth.size()),
                                csv(m[0]), csv(m[1]), csv(m[2]), csv(m[3]), csv(m[4]), csv(m[5]), csv(m[6])));
                    }
                }
            }
        } finally {
            deleteRecursively(source);
        }
    }

    /** Approach -> predicted files. Ranked approaches keep their order; sets are sorted by name. */
    private static Map<String, List<String>> predictions(String seed, CallGraph graph, Set<String> methods, CoChange coChange, Set<String> existing) {
        Set<String> graphFiles = new TreeSet<>(FileComparison.graphFiles(graph, methods));
        graphFiles.remove(seed);

        List<String> coChanged = new ArrayList<>();
        for (CoChange.Result r : coChange.coChanged(seed, MIN_SUPPORT)) {
            if (!r.entity().equals(seed) && existing.contains(r.entity())) {
                coChanged.add(r.entity());
            }
        }

        Set<String> union = new TreeSet<>(graphFiles);
        union.addAll(coChanged);
        Set<String> intersection = new TreeSet<>(graphFiles);
        intersection.retainAll(coChanged);

        List<ImpactReport.ImpactedFile> candidates = ImpactReport.candidates(seed, graph, methods, coChange.coChanged(seed, MIN_SUPPORT), existing, MIN_SUPPORT);

        Map<String, List<String>> predictions = new LinkedHashMap<>();
        predictions.put("graph", new ArrayList<>(graphFiles));
        predictions.put("co-change", coChanged);
        predictions.put("union", new ArrayList<>(union));
        predictions.put("intersection", new ArrayList<>(intersection));
        predictions.put("tiered", paths(new TieredRanking().rank(candidates)));
        predictions.put("depth-first", paths(new DepthFirstRanking().rank(candidates)));
        List<ImpactReport.ImpactedFile> bidirCandidates = ImpactReport.candidates(seed, graph, methods,
                coChange.coChanged(seed, MIN_SUPPORT), existing, MIN_SUPPORT, 1);
        predictions.put("tiered-bidir", paths(new TieredRanking().rank(bidirCandidates)));

        // Graph in both directions: callers (what may be affected) plus callees up to depth d (what the change
        // uses, which co-change showed to change together often). "bidir-d-inter" requires co-change agreement.
        for (int d = 1; d <= 2; d++) {
            Set<String> calleeFiles = calleeFiles(graph, methods, d);
            calleeFiles.remove(seed);
            Set<String> bidir = new TreeSet<>(graphFiles);
            bidir.addAll(calleeFiles);
            Set<String> bidirInter = new TreeSet<>(bidir);
            bidirInter.retainAll(coChanged);
            predictions.put("callees-" + d, new ArrayList<>(calleeFiles));
            predictions.put("bidir-" + d, new ArrayList<>(bidir));
            predictions.put("bidir-" + d + "-inter", new ArrayList<>(bidirInter));
        }

        // Trivial baseline: every other file that exists. Gives the recall any approach gets by "predicting
        // everything" and the precision of guessing, so the other numbers can be judged against the project size.
        Set<String> all = new TreeSet<>(existing);
        all.remove(seed);
        predictions.put("all-files", new ArrayList<>(all));
        return predictions;
    }

    /** Files declaring the callees (up to maxDepth levels) of the changed methods. */
    private static Set<String> calleeFiles(CallGraph graph, Set<String> methods, int maxDepth) {
        Set<String> files = new TreeSet<>();
        for (String m : methods) {
            for (String callee : graph.transitiveCallees(m, maxDepth).keySet()) {
                String file = graph.fileOf(callee);
                if (file != null) {
                    files.add(file);
                }
            }
        }
        return files;
    }

    /** precision, recall, f1, P@5, P@10, R@5, R@10 (the @k values only for ranked approaches). */
    private static double[] metrics(String approach, List<String> predicted, Set<String> truth) {
        double precision = Metrics.precision(predicted, truth);
        double recall = Metrics.recall(predicted, truth);
        double[] m = {precision, recall, Metrics.f1(precision, recall), Double.NaN, Double.NaN, Double.NaN, Double.NaN};
        if (RANKED.contains(approach)) {
            for (int i = 0; i < KS.length; i++) {
                m[3 + i] = Metrics.precisionAtK(predicted, truth, KS[i]);
                m[5 + i] = Metrics.recallAtK(predicted, truth, KS[i]);
            }
        }
        return m;
    }

    private void printSummary() {
        String[] names = {"P", "R", "F1", "P@5", "P@10", "R@5", "R@10"};
        System.out.printf("%n%-28s %7s", "category | approach", "queries");
        for (String n : names) {
            System.out.printf(" %6s", n);
        }
        System.out.printf(" %7s%n", "empty");
        results.forEach((key, rows) -> {
            System.out.printf("%-28s %7d", key, rows.size());
            for (int i = 0; i < names.length; i++) {
                int col = i;
                double mean = rows.stream().mapToDouble(r -> r[col]).filter(v -> !Double.isNaN(v)).average()
                        .orElse(Double.NaN);
                System.out.printf(Locale.ROOT, " %6s", Double.isNaN(mean) ? "-" : String.format(Locale.ROOT, "%.3f", mean));
            }
            // Empty prediction = precision undefined (convention in Metrics)
            long empty = rows.stream().filter(r -> Double.isNaN(r[0])).count();
            System.out.printf(Locale.ROOT, " %6.0f%%%n", 100.0 * empty / rows.size());
        });
        System.out.println("Means ignore undefined values (NaN); 'empty' = queries where the approach predicted nothing.");
    }

    /** Writes the parent's .java files under src/ (main and test code, in either layout) to a temporary directory. */
    static Path extractSources(Repository repo, ObjectId commit) throws IOException {
        Path dir = Files.createTempDirectory("change-impact-eval").toRealPath();
        try (RevWalk walk = new RevWalk(repo);
             TreeWalk tree = new TreeWalk(repo)) {
            tree.addTree(walk.parseCommit(commit).getTree());
            tree.setRecursive(true);
            while (tree.next()) {
                String path = tree.getPathString();
                // src/main/java and src/test/java, or the older src/java and src/test
                if (!path.endsWith(".java") || !path.startsWith("src/")) {
                    continue;
                }
                Path target = dir.resolve(path);
                Files.createDirectories(target.getParent());
                try (OutputStream os = Files.newOutputStream(target)) {
                    repo.open(tree.getObjectId(0)).copyTo(os);
                }
            }
        }
        return dir;
    }

    static void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }

    private static Set<String> filter(Iterable<String> files, Predicate<String> keep) {
        Set<String> result = new LinkedHashSet<>();
        for (String f : files) {
            if (keep.test(f)) {
                result.add(f);
            }
        }
        return result;
    }

    private static List<String> paths(List<ImpactReport.ImpactedFile> files) {
        return files.stream().map(ImpactReport.ImpactedFile::path).toList();
    }

    private static String csv(double v) {
        return Double.isNaN(v) ? "" : String.format(Locale.ROOT, "%.4f", v);
    }
}
