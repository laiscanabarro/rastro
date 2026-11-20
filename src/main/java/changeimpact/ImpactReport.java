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
     * @param graphDepth   smallest depth among its callers (1 = direct caller); 0 when no method of it is a caller
     * @param graphCallers how many of its methods are transitive callers; 0 when none
     * @param graphCallees how many of its methods the changed methods call (callee side); 0 when none
     * @param support      commits that changed it together with the changed file; 0 when not in co-change
     * @param confidence   support / commits of the changed file; 0 when not in co-change
     */
    public record ImpactedFile(String path, int graphDepth, int graphCallers, int graphCallees, int support, double confidence) {

        public boolean inGraph() {
            return graphCallers > 0 || graphCallees > 0;
        }

        /**
         * Distance in the graph used for ranking: the caller depth, or 1 for a file reached only as a callee (callees
         * are at depth 1). Equals graphDepth when there are no callees, so caller-only rankings are unchanged.
         */
        public int graphDistance() {
            if (graphCallees == 0) {
                return graphDepth;
            }
            return graphCallers == 0 ? 1 : Math.min(graphDepth, 1);
        }

        /** Methods of the file in the graph, in either direction. */
        public int graphMethods() {
            return graphCallers + graphCallees;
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
        return candidates(changedFile, graph, changedMethods, coChange, existingFiles, minSupport, 0);
    }

    /**
     * Same as above, with the graph in both directions: also the callees of the changed methods, up to
     * 'calleeDepth' levels (0 = callers only, as in the file-level evaluation). The evaluation showed that what a
     * change uses often changes with it (callees raised the graph's F1 on application files by 33% to 92%).
     */
    public static List<ImpactedFile> candidates(String changedFile, CallGraph graph, Set<String> changedMethods,
                                                List<CoChange.Result> coChange, Set<String> existingFiles, int minSupport,
                                                int calleeDepth) {
        Map<String, Integer> graphDepths = new HashMap<>();
        Map<String, Set<String>> callersPerFile = new HashMap<>();
        Map<String, Set<String>> calleesPerFile = new HashMap<>();
        for (String method : changedMethods) {
            for (Map.Entry<String, Integer> caller : graph.transitiveCallers(method).entrySet()) {
                String path = graph.fileOf(caller.getKey());
                if (path == null || path.equals(changedFile)) {
                    continue;
                }
                graphDepths.merge(path, caller.getValue(), Math::min);
                callersPerFile.computeIfAbsent(path, ignored -> new HashSet<>()).add(caller.getKey());
            }
            if (calleeDepth > 0) {
                for (String callee : graph.transitiveCallees(method, calleeDepth).keySet()) {
                    String path = graph.fileOf(callee);
                    if (path != null && !path.equals(changedFile)) {
                        calleesPerFile.computeIfAbsent(path, ignored -> new HashSet<>()).add(callee);
                    }
                }
            }
        }

        Map<String, CoChange.Result> coChangeByFile = new HashMap<>();
        for (CoChange.Result result : coChange) {
            if (!result.entity().equals(changedFile) && result.support() >= minSupport && existingFiles.contains(result.entity())) {
                coChangeByFile.put(result.entity(), result);
            }
        }

        Set<String> paths = new HashSet<>(graphDepths.keySet());
        paths.addAll(calleesPerFile.keySet());
        paths.addAll(coChangeByFile.keySet());

        List<ImpactedFile> candidates = new ArrayList<>(paths.size());
        for (String path : paths) {
            CoChange.Result result = coChangeByFile.get(path);
            candidates.add(new ImpactedFile(path, graphDepths.getOrDefault(path, 0),
                    callersPerFile.getOrDefault(path, Set.of()).size(),
                    calleesPerFile.getOrDefault(path, Set.of()).size(),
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
        if (f.graphCallers() > 0) {
            reason.append(f.graphDepth() == 1 ? "calls directly" : "calls (depth " + f.graphDepth() + ")");
            reason.append(", ").append(f.graphCallers()).append(f.graphCallers() == 1 ? " method" : " methods");
        }
        if (f.graphCallees() > 0) {
            if (reason.length() > 0) {
                reason.append("  +  ");
            }
            reason.append("called by the change, ").append(f.graphCallees()).append(f.graphCallees() == 1 ? " method" : " methods");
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
