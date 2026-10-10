package changeimpact;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

public class Main {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: <repository> <base-ref> [classpath-file]");
            System.exit(1);
            return;
        }
        File repo = new File(args[0]).getAbsoluteFile();
        String base = args[1];

        Map<String, Set<Integer>> changed;
        try {
            changed = GitDiff.changedLines(repo, base);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(1);
            return;
        }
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
        for (Map.Entry<String, Set<Integer>> e : changed.entrySet()) {
            Path file = repo.toPath().resolve(e.getKey()).toAbsolutePath().normalize();
            System.out.println("Changed: " + e.getKey() + " -> lines " + e.getValue());
            changedMethods.addAll(graph.methodsAt(file, e.getValue()));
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
    }
}
