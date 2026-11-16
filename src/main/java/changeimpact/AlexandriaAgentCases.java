package changeimpact;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import spoon.reflect.cu.SourcePosition;

/**
 * Material for the AI experiment on ALEXANDRIA: does the tool's context help a coding agent in impact analysis?
 */
public class AlexandriaAgentCases {

    private static final int MAX_FILES_PER_COMMIT = 30;
    private static final int MIN_SUPPORT = 2;
    private static final int CALLEE_DEPTH = 1;
    private static final int REPORT_MAX_METHODS = 20;
    private static final long DEFAULT_RANDOM_SEED = 42;

    /** A candidate of the report, with what each source says about it (0 = the source does not point at it). */
    record Candidate(String key, String file, int callerDepth, boolean callee, int support, double confidence) {
        double graphScore() {
            double caller = callerDepth > 0 ? 1.0 / callerDepth : 0;
            return Math.max(caller, callee ? 1.0 : 0);
        }

        /** AlexandriaEvaluation's "tiered" score: both sources, then graph only (by depth), then co-change only */
        double tieredScore() {
            double g = graphScore();
            if (g > 0 && confidence > 0) {
                return 3 + confidence + g / 1000;
            }
            return g > 0 ? 2 + g : confidence > 0 ? 1 + confidence : 0;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 8) {
            System.err.println("Usage: <alexandria.csv> <repo-name> <repository> <classpath-file> <end-ref> "
                    + "<method-cache> <cases-dir> <queries-csv> [random-seed]");
            System.exit(1);
            return;
        }
        String repoName = args[1];
        Map<String, List<AlexandriaEvaluation.Task>> tasksByParent = AlexandriaEvaluation.readTasks(Path.of(args[0]), repoName);
        String[] classpath = Files.readString(Path.of(args[3])).trim().split(File.pathSeparator);
        Path casesDir = Path.of(args[6]);
        Path queriesCsv = Path.of(args[7]);
        long randomSeed = args.length > 8 ? Long.parseLong(args[8]) : DEFAULT_RANDOM_SEED;
        Files.createDirectories(casesDir);
        Files.createDirectories(queriesCsv.toAbsolutePath().getParent());
        boolean newCsv = !Files.exists(queriesCsv);

        try (Repository repo = GitDiff.open(new File(args[2]).getAbsoluteFile());
             RevWalk walk = new RevWalk(repo);
             PrintWriter queries = new PrintWriter(Files.newBufferedWriter(queriesCsv, StandardCharsets.UTF_8,
                     java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND))) {
            if (newCsv) {
                queries.println("case_id,repo,parent,method_path,file,method_name,overloads,truth,random_seed");
            }
            ObjectId end = repo.resolve(args[4]);
            MethodHistory history = MethodHistory.load(repo, end, MAX_FILES_PER_COMMIT, Path.of(args[5]), 0);
            String shortRepo = repoName.substring(repoName.lastIndexOf('/') + 1);
            Random random = new Random(randomSeed);
            int i = 0;
            for (Map.Entry<String, List<AlexandriaEvaluation.Task>> entry : tasksByParent.entrySet()) {
                i++;
                // Drawn for every commit, in file order, so a commit's draw does not depend on which ones are skipped
                int draw = random.nextInt(Integer.MAX_VALUE);
                ObjectId parent = repo.resolve(entry.getKey());
                if (parent == null || !walk.isMergedInto(walk.parseCommit(parent), walk.parseCommit(end))) {
                    System.out.println("[" + i + "] " + entry.getKey().substring(0, 8) + " skipped (outside the covered history)");
                    continue;
                }
                String caseId = shortRepo + "-" + entry.getKey().substring(0, 8);
                Path dir = casesDir.resolve(caseId);
                if (Files.exists(dir.resolve("report.txt"))) {
                    continue;
                }
                System.out.println("[" + i + "/" + tasksByParent.size() + "] " + caseId);
                generate(repo, parent, history, classpath, entry.getValue(), draw, dir, caseId, repoName, randomSeed, queries,
                        queriesCsv.toAbsolutePath().getParent().resolve("tool-rankings"));
                queries.flush();
            }
        }
    }

    private static void generate(Repository repo, ObjectId parent, MethodHistory history, String[] classpath,
                                 List<AlexandriaEvaluation.Task> tasks, int draw, Path dir, String caseId, String repoName,
                                 long randomSeed, PrintWriter queries, Path rankings) throws IOException {
        if (Files.exists(dir)) {
            Evaluation.deleteRecursively(dir); // left by an interrupted run
        }
        Path project = dir.resolve("project");
        Files.createDirectories(project);
        project = project.toRealPath(); // CallGraph compares real paths
        extractTree(repo, parent, project);

        CallGraph graph = new CallGraph(project.toFile(), classpath);
        CoChange coChange = new CoChange(repo, parent, new MethodExtractor(history), MAX_FILES_PER_COMMIT);

        // Corpus and matching exactly as in AlexandriaEvaluation: application methods, a task = all overloads
        Map<String, String> fileOf = new HashMap<>();
        Map<String, List<String>> keysByFile = new HashMap<>();
        Map<String, List<String>> keysByNormalized = new HashMap<>();
        for (String key : graph.declaredKeys()) {
            String file = graph.fileOf(key);
            if (file != null && FileComparison.isApplication(file)) {
                fileOf.put(key, file);
                keysByFile.computeIfAbsent(file, k -> new ArrayList<>()).add(key);
                keysByNormalized.computeIfAbsent(MethodKeys.normalize(key), k -> new ArrayList<>()).add(key);
            }
        }
        List<AlexandriaEvaluation.Query> matched = new ArrayList<>();
        for (AlexandriaEvaluation.Task task : tasks) {
            List<String> overloads = keysByFile.getOrDefault(task.filePath(), List.of()).stream()
                    .filter(k -> AlexandriaEvaluation.simpleName(k).equals(task.methodName())).toList();
            if (!overloads.isEmpty()) {
                matched.add(new AlexandriaEvaluation.Query(task, overloads));
            }
        }
        if (matched.size() < 2) {
            System.out.println("  skipped: fewer than two matched methods, no ground truth");
            Evaluation.deleteRecursively(dir);
            return;
        }
        AlexandriaEvaluation.Query query = matched.get(draw % matched.size());
        List<String> truth = new ArrayList<>();
        for (AlexandriaEvaluation.Query other : matched) {
            if (other != query) {
                truth.add(other.task().methodPath());
            }
        }

        Files.writeString(dir.resolve("seed.txt"), seedText(query, graph, project), StandardCharsets.UTF_8);
        List<Candidate> ranked = candidates(query, graph, coChange, fileOf, keysByNormalized);
        String seed = query.overloads().get(0);
        Files.writeString(dir.resolve("report.txt"),
                reportText(query, ranked, coChange.commits(MethodKeys.normalize(seed))), StandardCharsets.UTF_8);
        // The full ranking, outside the cases folder: lets the analysis check it against AlexandriaEvaluation's
        Files.createDirectories(rankings);
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(rankings.resolve(caseId + ".csv")))) {
            out.println("key,file,caller_depth,callee,support,confidence,score");
            for (Candidate c : ranked) {
                out.printf(Locale.ROOT, "%s,%s,%d,%d,%d,%.4f,%.6f%n", c.key().replace(",", ";"), c.file(), c.callerDepth(),
                        c.callee() ? 1 : 0, c.support(), c.confidence(), c.tieredScore());
            }
        }

        queries.printf("%s,%s,%s,%s,%s,%s,%s,%s,%d%n", caseId, repoName, parent.name(), quote(query.task().methodPath()),
                quote(query.task().filePath()), quote(query.task().methodName()), quote(String.join(";", query.overloads())),
                quote(String.join(";", truth)), randomSeed);
    }

    /** CSV field in double quotes (signatures contain commas), as AlexandriaEvaluation.parseCsvLine reads it. */
    private static String quote(String field) {
        return "\"" + field.replace("\"", "\"\"") + "\"";
    }

    /**
     * The tool's candidates for the seed, best first: the same sources and score as AlexandriaEvaluation's "tiered"
     * approach (callers transitive, callees at depth 1, co-change with support >= 2), over the application methods
     * other than the seed's overloads. Ties by key, for a stable report.
     */
    static List<Candidate> candidates(AlexandriaEvaluation.Query query, CallGraph graph, CoChange coChange,
                                      Map<String, String> fileOf, Map<String, List<String>> keysByNormalized) {
        String seed = query.overloads().get(0);
        Set<String> own = Set.copyOf(query.overloads());
        Map<String, Integer> callerDepth = new HashMap<>(graph.transitiveCallers(seed));
        Set<String> callees = graph.transitiveCallees(seed, CALLEE_DEPTH).keySet();
        Map<String, CoChange.Result> co = new HashMap<>();
        for (CoChange.Result r : coChange.coChanged(MethodKeys.normalize(seed), MIN_SUPPORT)) {
            for (String key : keysByNormalized.getOrDefault(r.entity(), List.of())) {
                co.merge(key, r, (a, b) -> a.confidence() >= b.confidence() ? a : b);
            }
        }

        List<Candidate> result = new ArrayList<>();
        for (String key : fileOf.keySet()) {
            if (own.contains(key)) {
                continue;
            }
            CoChange.Result r = co.get(key);
            Candidate c = new Candidate(key, fileOf.get(key), callerDepth.getOrDefault(key, 0), callees.contains(key),
                    r == null ? 0 : r.support(), r == null ? 0 : r.confidence());
            if (c.tieredScore() > 0) {
                result.add(c);
            }
        }
        result.sort(Comparator.comparingDouble(Candidate::tieredScore).reversed().thenComparing(Candidate::key));
        return result;
    }

    static String reportText(AlexandriaEvaluation.Query query, List<Candidate> ranked, int seedCommits) {
        StringBuilder out = new StringBuilder();
        out.append("Impact report for ").append(query.task().methodName()).append(" (")
           .append(query.task().filePath()).append(")\n");
        out.append(String.format(Locale.ROOT, "Methods found by the call graph (callers and callees) and by co-change "
                + "(changed together in past commits; the seed method changed in %d commits).%n", seedCommits));
        out.append(String.format(Locale.ROOT, "%nLikely impacted methods, best first (%d):%n", ranked.size()));
        int n = 0;
        for (Candidate c : ranked) {
            if (++n > REPORT_MAX_METHODS) {
                out.append(String.format(Locale.ROOT, "  ... and %d more%n", ranked.size() - REPORT_MAX_METHODS));
                break;
            }
            out.append(String.format(Locale.ROOT, "  %2d. %s  [%s]%n      %s%n", n, c.key(), c.file(), reason(c, seedCommits)));
        }
        if (ranked.isEmpty()) {
            out.append("  (none)\n");
        }
        return out.toString();
    }

    private static String reason(Candidate c, int seedCommits) {
        List<String> parts = new ArrayList<>();
        if (c.callerDepth() == 1) {
            parts.add("calls it directly");
        } else if (c.callerDepth() > 1) {
            parts.add("calls it (depth " + c.callerDepth() + ")");
        }
        if (c.callee()) {
            parts.add("is called by it");
        }
        if (c.support() > 0) {
            parts.add(String.format(Locale.ROOT, "changed together in %d of %d commits (%.0f%%)", c.support(), seedCommits,
                    c.confidence() * 100));
        }
        return String.join("  +  ", parts);
    }

    /** File, name and the code of each overload at the parent commit, as the developer about to change it sees it. */
    static String seedText(AlexandriaEvaluation.Query query, CallGraph graph, Path project) throws IOException {
        StringBuilder out = new StringBuilder();
        out.append("File: ").append(query.task().filePath()).append('\n');
        out.append("Method: ").append(query.task().methodName());
        out.append(query.overloads().size() > 1 ? " (" + query.overloads().size() + " overloads)\n" : "\n");
        List<String> lines = Files.readAllLines(project.resolve(query.task().filePath()), StandardCharsets.ISO_8859_1);
        for (String key : query.overloads()) {
            SourcePosition p = graph.positionOf(key);
            out.append("\n// ").append(key).append('\n');
            if (p != null) {
                lines.subList(p.getLine() - 1, Math.min(p.getEndLine(), lines.size())).forEach(l -> out.append(l).append('\n'));
            }
        }
        return out.toString();
    }

    /** Every file of the commit's tree (not only the sources: the agent sees the project as a developer would). */
    static void extractTree(Repository repo, ObjectId commit, Path dir) throws IOException {
        try (RevWalk walk = new RevWalk(repo);
             TreeWalk tree = new TreeWalk(repo)) {
            tree.addTree(walk.parseCommit(commit).getTree());
            tree.setRecursive(true);
            while (tree.next()) {
                if (tree.getFileMode(0).getObjectType() != Constants.OBJ_BLOB) {
                    continue; // submodules
                }
                Path target = dir.resolve(tree.getPathString());
                Files.createDirectories(target.getParent());
                try (OutputStream os = Files.newOutputStream(target)) {
                    repo.open(tree.getObjectId(0)).copyTo(os);
                }
            }
        }
    }
}
