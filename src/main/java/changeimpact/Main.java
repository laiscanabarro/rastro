package changeimpact;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

public class Main {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: Main <repository-path> [base-ref (default: origin/main)]");
            System.exit(1);
        }
        File repo = new File(args[0]).getAbsoluteFile();
        String base = args.length > 1 ? args[1] : "origin/main";

        Map<String, Set<Integer>> changed = GitDiff.changedLines(repo, base);
        System.out.println("Changed .java files: " + changed.size());
        if (changed.isEmpty()) {
            System.exit(0);
            return;
        }

        System.out.println("Building model with Spoon (this may take a while)...");
        String[] classpath = null;
        if (args.length > 2) {
            String cp = Files.readString(Path.of(args[2])).trim();
            classpath = cp.split(File.pathSeparator);
        }
        CallGraph graph = new CallGraph(repo, classpath);
        System.out.println("Methods/constructors in model: " + graph.declaredCount());

        Set<String> changedMethods = new TreeSet<>();
        for (Map.Entry<String, Set<Integer>> e : changed.entrySet()) {
            Path file = repo.toPath().resolve(e.getKey()).toAbsolutePath().normalize();
            System.out.println("Changed: " + e.getKey() + " -> lines " + e.getValue());
            changedMethods.addAll(graph.methodsAt(file, e.getValue()));
        }

        System.out.println("\nChanged methods: " + changedMethods.size());
        for (String m : changedMethods) {
            Map<String, Integer> callers = graph.transitiveCallers(m);
            long tests = callers.keySet().stream().filter(graph::isTest).count();
            System.out.println("\n* " + m);
            System.out.println("  Transitive callers: " + callers.size() + " (tests: " + tests + ")");
            callers.forEach((k, d) -> System.out.println("    [" + d + "] " + k + (graph.isTest(k) ? "  (test)" : "")));
        }
    }
}
