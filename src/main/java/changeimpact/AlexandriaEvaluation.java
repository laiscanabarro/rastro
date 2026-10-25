package changeimpact;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ToDoubleFunction;

import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;

/**
 * Method-level evaluation on ALEXANDRIA, following ATHENA's protocol (Yan et al., FSE 2024) so the results can be
 * compared query by query with ATHENA's published results.
 *
 * Protocol (from ATHENA's main_multi.py): for each bug-fix commit, every changed method is a query and the other
 * changed methods of the same commit are its ground truth. Everything is computed on the parent commit. Each
 * approach scores every method of the project; the metrics (AthenaMetrics) come from the resulting ranking.
 * Three scopes, as in ATHENA: whole project, only the query's file (inner), only the other files (outer).
 *
 * One deliberate difference: ATHENA drops queries whose ground truth was not found at all ("rank != corpus_size").
 * Its rankings are dense, so it dropped none; ours are sparse, so dropping them would inflate our numbers. They are
 * kept here (RR = 1 / corpus size, AP = 0, no hit).
 *
 * Usage: &lt;alexandria.csv&gt; &lt;repo-name&gt; &lt;repository&gt; &lt;classpath-file&gt; &lt;end-ref&gt;
 *        &lt;method-cache&gt; &lt;output-csv&gt; [athena-results-dir...]
 * repo-name as in the dataset (e.g. apache/commons-compress); each athena-results-dir holds one model's
 * athena_whole.csv, athena_inner.csv and/or athena_outer.csv (a missing scope is skipped).
 */
public class AlexandriaEvaluation {

    private static final int MAX_FILES_PER_COMMIT = 30;
    private static final int MIN_SUPPORT = 2;
    private static final List<String> SCOPES = List.of("whole", "inner", "outer");
    private static final List<String> APPROACHES =
            List.of("same-file", "graph", "co-change", "tiered", "tiered+same-file");

    /** One ALEXANDRIA row: a changed method, named by file and simple method name (no parameters). */
    record Task(String filePath, String methodName) {
        String methodPath() {
            return filePath + "/" + methodName;
        }
    }

    /** A task matched to the parent's model; overloads are all methods of that file with that name. */
    record Query(Task task, List<String> overloads) {}

    /** Per-query result, kept for the summary and the pairing with ATHENA. */
    record Row(String parent, String methodPath, String scope, String approach, AthenaMetrics.Result result) {}

    private final List<Row> rows = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        if (args.length < 7) {
            System.err.println("Usage: <alexandria.csv> <repo-name> <repository> <classpath-file> <end-ref> " + "<method-cache> <output-csv> [athena-results-dir...]");
            System.exit(1);
            return;
        }
        Map<String, List<Task>> tasksByParent = readTasks(Path.of(args[0]), args[1]);
        String[] classpath = Files.readString(Path.of(args[3])).trim().split(File.pathSeparator);
        AlexandriaEvaluation evaluation = new AlexandriaEvaluation();
        try (Repository repo = GitDiff.open(new File(args[2]).getAbsoluteFile())) {
            ObjectId end = repo.resolve(args[4]);
            // maxNew = 0: the cache must already cover the history; this run only reads it
            MethodHistory history = MethodHistory.load(repo, end, MAX_FILES_PER_COMMIT, Path.of(args[5]), 0);
            evaluation.run(repo, end, history, classpath, tasksByParent, Path.of(args[6]));
        }
        evaluation.printSummary();
        for (int i = 7; i < args.length; i++) {
            evaluation.compareWithAthena(Path.of(args[i]), args[1]);
        }
    }

    void run(Repository repo, ObjectId end, MethodHistory history, String[] classpath, Map<String, List<Task>> tasksByParent, Path csv) throws IOException {
        int skipped = 0;
        int unmatched = 0;
        int i = 0;
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(csv));
             RevWalk walk = new RevWalk(repo)) {
            out.println("parent,method_path,scope,approach,rank,rr,ap,hit10,truth_found,corpus_size");
            for (Map.Entry<String, List<Task>> entry : tasksByParent.entrySet()) {
                i++;
                ObjectId parent = repo.resolve(entry.getKey());
                if (parent == null || !walk.isMergedInto(walk.parseCommit(parent), walk.parseCommit(end))) {
                    skipped++; // not in the history covered by the cache (e.g. another branch)
                    continue;
                }
                System.out.println("[" + i + "/" + tasksByParent.size() + "] " + entry.getKey().substring(0, 8));
                unmatched += evaluateCommit(repo, parent, history, classpath, entry.getKey(), entry.getValue(), out);
                out.flush();
            }
        }
        System.out.println("Commits skipped (outside the covered history): " + skipped + "; tasks not matched to a method of the parent: " + unmatched);
    }

    /** @return how many tasks could not be matched to a method in the parent's model */
    private int evaluateCommit(Repository repo, ObjectId parent, MethodHistory history, String[] classpath,
                               String parentName, List<Task> tasks, PrintWriter out) throws IOException {
        Path source = Evaluation.extractSources(repo, parent);
        try {
            CallGraph graph = new CallGraph(source.toFile(), classpath);
            CoChange coChange = new CoChange(repo, parent, new MethodExtractor(history), MAX_FILES_PER_COMMIT);

            // ATHENA's corpus is the application code only: its "repo size" equals our src/main method count
            List<String> corpus = graph.declaredKeys().stream()
                    .filter(k -> graph.fileOf(k) != null && FileComparison.isApplication(graph.fileOf(k)))
                    .toList();
            Map<String, String> fileOf = new HashMap<>();
            Map<String, List<String>> keysByFile = new HashMap<>();
            Map<String, List<String>> keysByNormalized = new HashMap<>();
            for (String key : corpus) {
                String file = graph.fileOf(key);
                fileOf.put(key, file);
                keysByFile.computeIfAbsent(file, k -> new ArrayList<>()).add(key);
                keysByNormalized.computeIfAbsent(MethodKeys.normalize(key), k -> new ArrayList<>()).add(key);
            }

            List<Query> queries = new ArrayList<>();
            int unmatched = 0;
            for (Task task : tasks) {
                List<String> overloads = new ArrayList<>();
                for (String key : keysByFile.getOrDefault(task.filePath(), List.of())) {
                    if (simpleName(key).equals(task.methodName())) {
                        overloads.add(key);
                    }
                }
                if (overloads.isEmpty()) {
                    unmatched++;
                } else {
                    queries.add(new Query(task, overloads));
                }
            }

            for (int q = 0; q < queries.size(); q++) {
                Query query = queries.get(q);
                Map<String, ToDoubleFunction<String>> approaches = scorers(query, graph, coChange, fileOf, keysByNormalized);
                Set<String> own = Set.copyOf(query.overloads());
                String queryFile = query.task().filePath();
                for (String scope : SCOPES) {
                    for (String approach : APPROACHES) {
                        ToDoubleFunction<String> score = approaches.get(approach);
                        // In scope = the corpus this ranking competes over; out of scope scores 0 (not found)
                        ToDoubleFunction<String> scoped = key -> inScope(scope, fileOf.get(key), queryFile) ? score.applyAsDouble(key) : 0;
                        double[] corpusScores = corpus.stream().filter(k -> !own.contains(k))
                                .filter(k -> inScope(scope, fileOf.get(k), queryFile))
                                .mapToDouble(scoped).toArray();
                        double[] truthScores = new double[queries.size() - 1];
                        int t = 0;
                        for (int other = 0; other < queries.size(); other++) {
                            if (other != q) {
                                // Best score among the other method's overloads (ATHENA: min distance)
                                truthScores[t++] = queries.get(other).overloads().stream().mapToDouble(scoped).max().orElse(0);
                            }
                        }
                        double[] ranks = AthenaMetrics.ranks(corpusScores, truthScores, corpus.size());
                        AthenaMetrics.Result result = AthenaMetrics.compute(ranks, corpus.size());
                        rows.add(new Row(parentName, query.task().methodPath(), scope, approach, result));
                        out.printf(Locale.ROOT, "%s,%s,%s,%s,%.0f,%.6f,%.6f,%d,%d,%d%n", parentName,
                                query.task().methodPath(), scope, approach, result.firstRank(), result.rr(),
                                result.ap(), result.hit10() ? 1 : 0, result.truthFound(), corpus.size());
                    }
                }
            }
            return unmatched;
        } finally {
            Evaluation.deleteRecursively(source);
        }
    }

    /**
     * Score of every corpus method per approach (higher = more relevant, 0 = not pointed at). The query is
     * represented by its first overload, as in ATHENA.
     */
    private static Map<String, ToDoubleFunction<String>> scorers(Query query, CallGraph graph, CoChange coChange, Map<String, String> fileOf,
                                                                 Map<String, List<String>> keysByNormalized) {
        String seed = query.overloads().get(0);

        // Graph in both directions (callers transitive, callees depth 1): 1 / depth, the closest wins
        Map<String, Double> graphScore = new HashMap<>();
        graph.transitiveCallers(seed).forEach((k, d) -> graphScore.merge(k, 1.0 / d, Math::max));
        graph.transitiveCallees(seed, 1).forEach((k, d) -> graphScore.merge(k, 1.0 / d, Math::max));

        // Method-level co-change; results are normalized keys, mapped back to the model's keys
        Map<String, Double> coScore = new HashMap<>();
        for (CoChange.Result r : coChange.coChanged(MethodKeys.normalize(seed), MIN_SUPPORT)) {
            for (String key : keysByNormalized.getOrDefault(r.entity(), List.of())) {
                coScore.merge(key, r.confidence(), Math::max);
            }
        }

        String queryFile = query.task().filePath();
        ToDoubleFunction<String> sameFile = k -> queryFile.equals(fileOf.get(k)) ? 1 : 0;
        ToDoubleFunction<String> graphOnly = k -> graphScore.getOrDefault(k, 0.0);
        ToDoubleFunction<String> coOnly = k -> coScore.getOrDefault(k, 0.0);
        // Same tiers as TieredRanking: both, then graph only (by depth), then co-change only (by confidence)
        ToDoubleFunction<String> tiered = k -> {
            double g = graphOnly.applyAsDouble(k);
            double c = coOnly.applyAsDouble(k);
            if (g > 0 && c > 0) {
                return 3 + c + g / 1000;
            }
            return g > 0 ? 2 + g : c > 0 ? 1 + c : 0;
        };
        // Same-file methods nobody else pointed at go below every tier, above the rest of the corpus
        ToDoubleFunction<String> tieredSameFile = k -> {
            double s = tiered.applyAsDouble(k);
            return s > 0 ? s : sameFile.applyAsDouble(k) * 0.5;
        };

        Map<String, ToDoubleFunction<String>> scorers = new LinkedHashMap<>();
        scorers.put("same-file", sameFile);
        scorers.put("graph", graphOnly);
        scorers.put("co-change", coOnly);
        scorers.put("tiered", tiered);
        scorers.put("tiered+same-file", tieredSameFile);
        return scorers;
    }

    private static boolean inScope(String scope, String file, String queryFile) {
        return switch (scope) {
            case "inner" -> queryFile.equals(file);
            case "outer" -> !queryFile.equals(file);
            default -> true;
        };
    }

    /** "a.b.Cls#name(int)" -> "name"; constructors "a.b.Cls#a.b.Cls(...)" or "a.Outer$Inner#..." -> class name. */
    static String simpleName(String key) {
        String name = key.substring(key.indexOf('#') + 1, key.indexOf('('));
        return name.substring(Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')) + 1);
    }

    private void printSummary() {
        System.out.printf("%n%-6s %-18s %6s %6s %6s %6s %9s%n", "scope", "approach", "n", "MRR", "MAP", "H@10", "not found");
        for (String scope : SCOPES) {
            for (String approach : APPROACHES) {
                List<AthenaMetrics.Result> rs = rows.stream()
                        .filter(r -> r.scope().equals(scope) && r.approach().equals(approach))
                        .map(Row::result).toList();
                if (rs.isEmpty()) {
                    continue;
                }
                System.out.printf(Locale.ROOT, "%-6s %-18s %6d %6.3f %6.3f %6.3f %8.0f%%%n", scope, approach,
                        rs.size(), rs.stream().mapToDouble(AthenaMetrics.Result::rr).average().orElse(0),
                        rs.stream().mapToDouble(AthenaMetrics.Result::ap).average().orElse(0),
                        rs.stream().mapToDouble(r -> r.hit10() ? 1 : 0).average().orElse(0),
                        100.0 * rs.stream().filter(r -> r.truthFound() == 0).count() / rs.size());
            }
        }
    }

    /** Pairs each of our queries with ATHENA's result for the same (parent commit, method path) and scope. */
    private void compareWithAthena(Path athenaDir, String repoName) throws IOException {
        System.out.printf("%nPaired with %s (same queries)%n%-6s %-18s %6s %15s %15s %15s%n", athenaDir, "scope",
                "approach", "n", "MRR ours/ATH", "MAP ours/ATH", "H@10 ours/ATH");
        for (String scope : SCOPES) {
            Path file = athenaDir.resolve("athena_" + scope + ".csv");
            if (!Files.exists(file)) {
                continue;
            }
            // (parent, method path) -> ATHENA rows in file order (a method path can repeat within a commit)
            Map<String, Deque<double[]>> athena = new HashMap<>();
            List<String> lines = Files.readAllLines(file);
            List<String> header = parseCsvLine(lines.get(0));
            int repo = header.indexOf("repo"), parent = header.indexOf("parent commit"),
                path = header.indexOf("method path"), rr = header.indexOf("RR"), ap = header.indexOf("AP"),
                hit = header.indexOf("hit@10");
            for (String line : lines.subList(1, lines.size())) {
                List<String> f = parseCsvLine(line);
                if (f.get(repo).equals(repoName)) {
                    athena.computeIfAbsent(f.get(parent) + "|" + f.get(path), k -> new ArrayDeque<>())
                            .add(new double[] {Double.parseDouble(f.get(rr)), Double.parseDouble(f.get(ap)),
                                               Double.parseDouble(f.get(hit))});
                }
            }
            for (String approach : APPROACHES) {
                Map<String, Deque<double[]>> available = new HashMap<>();
                athena.forEach((k, v) -> available.put(k, new ArrayDeque<>(v)));
                double[] ours = new double[3];
                double[] theirs = new double[3];
                int n = 0;
                for (Row row : rows) {
                    if (!row.scope().equals(scope) || !row.approach().equals(approach)) {
                        continue;
                    }
                    Deque<double[]> match = available.get(row.parent() + "|" + row.methodPath());
                    if (match == null || match.isEmpty()) {
                        continue;
                    }
                    double[] a = match.poll();
                    ours[0] += row.result().rr();
                    ours[1] += row.result().ap();
                    ours[2] += row.result().hit10() ? 1 : 0;
                    for (int m = 0; m < 3; m++) {
                        theirs[m] += a[m];
                    }
                    n++;
                }
                if (n > 0) {
                    System.out.printf(Locale.ROOT, "%-6s %-18s %6d    %.3f / %.3f    %.3f / %.3f    %.3f / %.3f%n",
                            scope, approach, n, ours[0] / n, theirs[0] / n, ours[1] / n, theirs[1] / n,
                            ours[2] / n, theirs[2] / n);
                }
            }
        }
    }

    /** ALEXANDRIA rows of one repository, grouped by parent commit in file order. */
    static Map<String, List<Task>> readTasks(Path csv, String repoName) throws IOException {
        Map<String, List<Task>> tasks = new LinkedHashMap<>();
        List<String> lines = Files.readAllLines(csv);
        List<String> header = parseCsvLine(lines.get(0));
        int repo = header.indexOf("repo"), parent = header.indexOf("parent_commit"),
            path = header.indexOf("file_path"), name = header.indexOf("method_name");
        for (String line : lines.subList(1, lines.size())) {
            List<String> f = parseCsvLine(line);
            if (f.get(repo).equals(repoName)) {
                tasks.computeIfAbsent(f.get(parent), k -> new ArrayList<>()).add(new Task(f.get(path), f.get(name)));
            }
        }
        return tasks;
    }

    /** Minimal CSV: commas separate fields, double quotes enclose fields that contain commas. */
    static List<String> parseCsvLine(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                if (quoted && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cur.append('"');
                    i++;
                } else {
                    quoted = !quoted;
                }
            } else if (c == ',' && !quoted) {
                fields.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        fields.add(cur.toString());
        return fields;
    }
}
