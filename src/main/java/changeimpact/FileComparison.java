package changeimpact;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Compares, at file level, the impact predicted by the call graph and by co-change for one changed file.
 * Both sides exclude the changed file itself, and co-change only keeps files that still exist at the merge base,
 * so that neither side is credited with files the other could never report.
 */
public class FileComparison {

    public record Overlap(Set<String> onlyGraph, Set<String> onlyCoChange, Set<String> both) {}

    public final Overlap application;
    public final Overlap test;
    public final int discardedCoChange;
    public final int topInGraph;
    public final int topSize;

    /**
     * @param changedFile    the changed file (repository-relative path)
     * @param graphFiles     files of the transitive callers of the methods changed in 'changedFile'
     * @param coChange       co-change results for 'changedFile', already ordered (most relevant first)
     * @param existingFiles  .java files that exist at the merge base
     * @param topN           size of the top used for 'topInGraph'
     */
    public FileComparison(String changedFile, Set<String> graphFiles, List<CoChange.Result> coChange, Set<String> existingFiles, int topN) {
        Set<String> graph = new HashSet<>(graphFiles);
        graph.remove(changedFile);

        List<String> filteredCoChange = new ArrayList<>();
        int discarded = 0;
        for (CoChange.Result result : coChange) {
            String candidate = result.entity();
            if (candidate.equals(changedFile)) {
                continue;
            }
            if (!existingFiles.contains(candidate)) {
                discarded++;
                continue;
            }
            filteredCoChange.add(candidate);
        }

        Set<String> coChangeFiles = new HashSet<>(filteredCoChange);
        this.application = compare(filesInSourceDirectory(graph, true), filesInSourceDirectory(coChangeFiles, true));
        this.test = compare(filesInSourceDirectory(graph, false), filesInSourceDirectory(coChangeFiles, false));
        this.discardedCoChange = discarded;

        this.topSize = Math.min(Math.max(topN, 0), filteredCoChange.size());
        int inGraph = 0;
        for (int i = 0; i < topSize; i++) {
            if (graph.contains(filteredCoChange.get(i))) {
                inGraph++;
            }
        }
        this.topInGraph = inGraph;
    }

    /**
     * Files where the transitive callers of 'changedMethods' are declared. Callers not declared in the model
     * (fileOf returns null) are ignored.
     */
    public static Set<String> graphFiles(CallGraph graph, Set<String> changedMethods) {
        Set<String> files = new TreeSet<>();
        for (String method : changedMethods) {
            for (String caller : graph.transitiveCallers(method).keySet()) {
                String file = graph.fileOf(caller);
                if (file != null) {
                    files.add(file);
                }
            }
        }
        return files;
    }

    private static Set<String> filesInSourceDirectory(Set<String> files, boolean application) {
        Set<String> filtered = new HashSet<>();
        for (String file : files) {
            if (application ? isApplication(file) : isTest(file)) {
                filtered.add(file);
            }
        }
        return filtered;
    }

    private static Overlap compare(Set<String> graphFiles, Set<String> coChangeFiles) {
        Set<String> both = new TreeSet<>(graphFiles);
        both.retainAll(coChangeFiles);

        Set<String> onlyGraph = new TreeSet<>(graphFiles);
        onlyGraph.removeAll(coChangeFiles);

        Set<String> onlyCoChange = new TreeSet<>(coChangeFiles);
        onlyCoChange.removeAll(graphFiles);

        return new Overlap(onlyGraph, onlyCoChange, both);
    }

    static boolean isTest(String path) {
        return path.startsWith("src/test/");
    }

    static boolean isApplication(String path) {
        return path.startsWith("src/main/") || path.startsWith("src/java/");
    }
}
