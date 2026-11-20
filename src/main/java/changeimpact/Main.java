package changeimpact;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;

public class Main {

    private static final int MAX_FILES_PER_COMMIT = 30;
    private static final int MIN_SUPPORT = 1;
    private static final int TOP_CO_CHANGES = 10;
    private static final int REPORT_MIN_SUPPORT = 2;
    private static final int REPORT_MAX_TESTS = 10;
    private static final int REPORT_CALLEE_DEPTH = 1;

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: <repository> <base-ref> [classpath-file]");
            System.exit(1);
            return;
        }
        File repo = new File(args[0]).getAbsoluteFile();
        String base = args[1];

        Repository git;
        ObjectId mergeBase;
        try {
            git = GitDiff.open(repo);
            mergeBase = GitDiff.mergeBase(git, base);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(1);
            return;
        }
        Map<String, Set<Integer>> changed = GitDiff.changedLines(git, mergeBase);
        System.out.println("Changed .java files: " + changed.size());
        if (changed.isEmpty()) {
            System.exit(0);
            return;
        }

        String[] classpath = null;
        if (args.length > 2) {
            String cp = Files.readString(Path.of(args[2])).trim();
            classpath = cp.split(File.pathSeparator);
        }
        CallGraph graph = new CallGraph(repo, classpath);

        Set<String> changedMethods = new TreeSet<>();
        Map<String, Set<String>> changedMethodsPerFile = new TreeMap<>();
        for (Map.Entry<String, Set<Integer>> e : changed.entrySet()) {
            Path file = repo.toPath().resolve(e.getKey()).toAbsolutePath().normalize();
            System.out.println("Changed: " + e.getKey() + " -> lines " + e.getValue());
            Set<String> methods = graph.methodsAt(file, e.getValue());
            changedMethods.addAll(methods);
            changedMethodsPerFile.put(e.getKey(), methods);
        }

        System.out.println("\nChanged methods: " + changedMethods.size());
        for (String m : changedMethods) {
            Map<String, Integer> callers = graph.transitiveCallers(m);
            Map<String, Integer> applicationCallers = new TreeMap<>();
            Map<String, Integer> testCallers = new TreeMap<>();
            callers.forEach((key, depth) -> {
                if (graph.isTest(key)) {
                    testCallers.put(key, depth);
                } else if (graph.isApplication(key)) {
                    applicationCallers.put(key, depth);
                }
            });
            System.out.println("\n* " + m);
            System.out.println("  Transitive callers: " + callers.size());
            System.out.println("  Application callers: " + applicationCallers.size());
            applicationCallers.forEach((k, d) -> System.out.println("    [" + d + "] " + k));
            System.out.println("  Test callers: " + testCallers.size());
            testCallers.forEach((k, d) -> System.out.println("    [" + d + "] " + k));
        }

        CoChange coChange = new CoChange(git, mergeBase, new FileExtractor(), MAX_FILES_PER_COMMIT);
        Set<String> existingFiles = GitDiff.javaFilesAt(git, mergeBase);
        git.close();
        System.out.println("\nCo-change (" + coChange.analyzedCommits() + " commits analyzed, up to "
                + mergeBase.abbreviate(7).name() + ")");
        for (String file : changed.keySet()) {
            List<CoChange.Result> results = coChange.coChanged(file, MIN_SUPPORT);
            System.out.println("\n* " + file + " (changed in " + coChange.commits(file) + " commits)");
            for (CoChange.Result r : results.subList(0, Math.min(TOP_CO_CHANGES, results.size()))) {
                System.out.printf(Locale.ROOT, "    %.2f  %3d  %s%n", r.confidence(), r.support(), r.entity());
            }
        }

        System.out.println("\nCall graph x co-change (files)");
        for (String file : changed.keySet()) {
            FileComparison cmp = new FileComparison(file,
                    FileComparison.graphFiles(graph, changedMethodsPerFile.get(file)),
                    coChange.coChanged(file, MIN_SUPPORT), existingFiles, TOP_CO_CHANGES);
            System.out.println("\n* " + file);
            System.out.println("                 only graph   only co-change   both");
            System.out.printf("    application  %10d   %14d   %4d%n", cmp.application.onlyGraph().size(),
                    cmp.application.onlyCoChange().size(), cmp.application.both().size());
            System.out.printf("    test         %10d   %14d   %4d%n", cmp.test.onlyGraph().size(),
                    cmp.test.onlyCoChange().size(), cmp.test.both().size());
            System.out.println("  Co-changed files no longer existing (discarded): " + cmp.discardedCoChange);
            System.out.println("  Top " + cmp.topSize + " co-changed files also in the graph: " + cmp.topInGraph);
            printFiles("Application, only graph", cmp.application.onlyGraph());
            printFiles("Application, only co-change", cmp.application.onlyCoChange());
            printFiles("Application, both", cmp.application.both());
            printFiles("Test, only graph", cmp.test.onlyGraph());
            printFiles("Test, only co-change", cmp.test.onlyCoChange());
            printFiles("Test, both", cmp.test.both());
        }

        RankingStrategy ranking = new TieredRanking();
        System.out.println("\n========== Impact report ==========");
        for (String file : changed.keySet()) {
            Set<String> methods = changedMethodsPerFile.get(file);
            List<ImpactReport.ImpactedFile> candidates = ImpactReport.candidates(file, graph, methods,
                    coChange.coChanged(file, REPORT_MIN_SUPPORT), existingFiles, REPORT_MIN_SUPPORT, REPORT_CALLEE_DEPTH);
            ImpactReport.print(file, methods, ranking.rank(candidates), coChange.commits(file), REPORT_MAX_TESTS);
        }
    }

    private static void printFiles(String title, Set<String> files) {
        System.out.println("  " + title + ": " + files.size());
        files.forEach(f -> System.out.println("    " + f));
    }
}
