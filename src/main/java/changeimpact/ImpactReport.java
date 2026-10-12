package changeimpact;

import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class ImpactReport {

    /**
     * One candidate file.
     *
     * @param graphDepth   smallest depth among its callers (1 = direct caller); 0 when not in the graph
     * @param graphCallers how many of its methods are transitive callers; 0 when not in the graph
     * @param support      commits that changed it together with the changed file; 0 when not in co-change
     * @param confidence   support / commits of the changed file; 0 when not in co-change
     */
    public record ImpactedFile(String path, int graphDepth, int graphCallers, int support, double confidence) {

        public boolean inGraph() {
            return graphCallers > 0;
        }

        public boolean inCoChange() {
            return support > 0;
        }
    }

    /**
     * One ImpactedFile per file found by either source, merging the two when a file is in both.
     * Applies the same rules as FileComparison: the changed file itself is excluded, co-changed files must exist
     * at the merge base, and only co-changes with support >= minSupport are kept.
     *
     * @param changedMethods methods changed in 'changedFile' (their transitive callers form the graph side)
     */
    public static List<ImpactedFile> candidates(String changedFile, CallGraph graph, Set<String> changedMethods,
                                                List<CoChange.Result> coChange, Set<String> existingFiles, int minSupport) {
        Map<String, Integer> graphDepths = new HashMap<>();
        Map<String, Set<String>> callersPerFile = new HashMap<>();
        for (String method : changedMethods) {
            for (Map.Entry<String, Integer> caller : graph.transitiveCallers(method).entrySet()) {
                String path = graph.fileOf(caller.getKey());
                if (path == null || path.equals(changedFile)) {
                    continue;
                }
                graphDepths.merge(path, caller.getValue(), Math::min);
                callersPerFile.computeIfAbsent(path, ignored -> new HashSet<>()).add(caller.getKey());
            }
        }

        Map<String, CoChange.Result> coChangeByFile = new HashMap<>();
        for (CoChange.Result result : coChange) {
            if (!result.entity().equals(changedFile) && result.support() >= minSupport && existingFiles.contains(result.entity())) {
                coChangeByFile.put(result.entity(), result);
            }
        }

        Set<String> paths = new HashSet<>(graphDepths.keySet());
        paths.addAll(coChangeByFile.keySet());

        List<ImpactedFile> candidates = new ArrayList<>(paths.size());
        for (String path : paths) {
            CoChange.Result result = coChangeByFile.get(path);
            candidates.add(new ImpactedFile(path, graphDepths.getOrDefault(path, 0),
                    callersPerFile.getOrDefault(path, Set.of()).size(),
                    result == null ? 0 : result.support(),
                    result == null ? 0.0 : result.confidence()));
        }
        return candidates;
    }

    public static void print(String changedFile, Set<String> changedMethods, List<ImpactedFile> ranked, int changedFileCommits, int maxTests) {
        System.out.println("\n* " + changedFile);
        changedMethods.forEach(m -> System.out.println("  changed: " + m));

        List<ImpactedFile> application = ranked.stream().filter(f -> FileComparison.isApplication(f.path())).toList();
        List<ImpactedFile> tests = ranked.stream().filter(f -> FileComparison.isTest(f.path())).toList();

        System.out.println("\n  Application files (" + application.size() + ")");
        application.forEach(f -> System.out.println(line(f, changedFile, changedFileCommits)));

        System.out.println("\n  Tests (" + tests.size() + ")");
        tests.stream().limit(maxTests).forEach(f -> System.out.println(line(f, changedFile, changedFileCommits)));
        if (tests.size() > maxTests) {
            System.out.println("    ... and " + (tests.size() - maxTests) + " more");
        }
    }

    private static String line(ImpactedFile f, String changedFile, int changedFileCommits) {
        StringBuilder reason = new StringBuilder();
        if (f.inGraph()) {
            reason.append(f.graphDepth() == 1 ? "calls directly" : "calls (depth " + f.graphDepth() + ")");
            reason.append(", ").append(f.graphCallers()).append(f.graphCallers() == 1 ? " method" : " methods");
        }
        if (f.inCoChange()) {
            if (reason.length() > 0) {
                reason.append("  +  ");
            }
            reason.append(String.format(Locale.ROOT, "changed together in %d of %d commits (%.0f%%)", f.support(), changedFileCommits, f.confidence() * 100));
        }
        String name = displayName(f.path(), changedFile);
        return String.format("    %-32s %s", name, reason);
    }

    /**
     * Path relative to the changed file's package, so files with the same name in different packages stay
     * distinguishable (e.g. PerformanceTest.java and perf/PerformanceTest.java).
     */
    private static String displayName(String path, String changedFile) {
        String relative = withoutSourceRoot(path);
        String changedPackage = withoutSourceRoot(changedFile);
        changedPackage = changedPackage.substring(0, changedPackage.lastIndexOf('/') + 1);
        return relative.startsWith(changedPackage) ? relative.substring(changedPackage.length()) : relative;
    }

    private static String withoutSourceRoot(String path) {
        for (String root : List.of("src/main/java/", "src/test/java/")) {
            if (path.startsWith(root)) {
                return path.substring(root.length());
            }
        }
        return path;
    }
}
