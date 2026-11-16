package changeimpact;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import spoon.Launcher;
import spoon.reflect.CtModel;
import spoon.reflect.code.CtAbstractInvocation;
import spoon.reflect.code.CtExecutableReferenceExpression;
import spoon.reflect.cu.SourcePosition;
import spoon.reflect.declaration.CtConstructor;
import spoon.reflect.declaration.CtElement;
import spoon.reflect.declaration.CtExecutable;
import spoon.reflect.declaration.CtMethod;
import spoon.reflect.declaration.ParentNotInitializedException;
import spoon.reflect.reference.CtExecutableReference;
import spoon.reflect.visitor.filter.TypeFilter;

/**
 * Simple call graph, kept in both directions (callers and callees). Keys use the format "package.Class#signature".
 * Known limitation: does not resolve dynamic dispatch (interfaces/overrides), reflection, or dependency injection.
 */
public class CallGraph {

    private final Path root;
    private final CtModel model;
    private final Map<String, CtExecutable<?>> declared = new HashMap<>();
    private final Map<String, Set<String>> callers = new HashMap<>();
    private final Map<String, Set<String>> callees = new HashMap<>();

    public CallGraph(File repoDir, String[] classpath) {
        this.root = repoDir.toPath().toAbsolutePath().normalize();
        Launcher launcher = new Launcher();
        // Maven layout (src/main/java, src/test/java); older projects used src/java and src/test
        boolean oldLayout = !new File(repoDir, "src/main/java").isDirectory();
        List<String> dirs = oldLayout ? List.of("src/java", "src/test") : List.of("src/main/java", "src/test/java");
        for (String dir : dirs) {
            File f = new File(repoDir, dir);
            if (f.isDirectory()) {
                launcher.addInputResource(f.getPath());
            }
        }
        if (classpath != null && classpath.length > 0) {
            launcher.getEnvironment().setSourceClasspath(classpath);
        }
        launcher.getEnvironment().setNoClasspath(true);
        // Old-layout code predates Java 5 and may use "enum" as an identifier (commons-lang's lang.enum package)
        launcher.getEnvironment().setComplianceLevel(oldLayout ? 4 : 17);
        launcher.getEnvironment().setCommentEnabled(false);
        this.model = launcher.buildModel();
        build();
    }

    private void build() {
        for (CtMethod<?> m : model.getElements(new TypeFilter<>(CtMethod.class))) {
            declared.put(key(m.getReference()), m);
        }
        for (CtConstructor<?> c : model.getElements(new TypeFilter<>(CtConstructor.class))) {
            declared.put(key(c.getReference()), c);
        }

        for (CtAbstractInvocation<?> inv : model.getElements(new TypeFilter<>(CtAbstractInvocation.class))) {
            CtElement caller = enclosingExecutable((CtElement) inv);
            if (caller == null || inv.getExecutable() == null) {
                continue;
            }
            String calleeKey = key(inv.getExecutable());
            String callerKey = key(((CtExecutable<?>) caller).getReference());
            callers.computeIfAbsent(calleeKey, k -> new HashSet<>()).add(callerKey);
            callees.computeIfAbsent(callerKey, k -> new HashSet<>()).add(calleeKey);
        }

        for (CtExecutableReferenceExpression<?, ?> ref : model.getElements(new TypeFilter<>(CtExecutableReferenceExpression.class))) {
            CtElement caller = enclosingExecutable(ref);
            if (caller == null || ref.getExecutable() == null) {
                continue;
            }
            String calleeKey = key(ref.getExecutable());
            String callerKey = key(((CtExecutable<?>) caller).getReference());
            callers.computeIfAbsent(calleeKey, k -> new HashSet<>()).add(callerKey);
            callees.computeIfAbsent(callerKey, k -> new HashSet<>()).add(calleeKey);
        }
    }

   public static CtElement enclosingExecutable(CtElement e) {
        try {
            CtElement p = e.getParent(CtMethod.class);
            if (p == null) {
                p = e.getParent(CtConstructor.class);
            }
            return p;
        } catch (ParentNotInitializedException ex) {
            return null;
        }
    }

   public static String key(CtExecutableReference<?> ref) {
        if (ref.getDeclaringType() == null) {
            return ref.getSignature();
        }
        return ref.getDeclaringType().getQualifiedName() + "#" + ref.getSignature();
    }

    /** Methods/constructors declared in 'file' whose line range contains any of the 'lines'. */
    public Set<String> methodsAt(Path file, Set<Integer> lines) {
        Set<String> result = new TreeSet<>();
        for (Map.Entry<String, CtExecutable<?>> e : declared.entrySet()) {
            SourcePosition p = e.getValue().getPosition();
            if (!p.isValidPosition() || p.getFile() == null) {
                continue;
            }
            if (!p.getFile().toPath().toAbsolutePath().normalize().equals(file)) {
                continue;
            }
            for (int line : lines) {
                if (line >= p.getLine() && line <= p.getEndLine()) {
                    result.add(e.getKey());
                    break;
                }
            }
        }
        return result;
    }

    /** BFS through callers. Returns key -> depth (1 = direct caller). */
    public Map<String, Integer> transitiveCallers(String start) {
        return transitiveCallers(start, Map.of());
    }

    /** Same as {@link #transitiveCallers(String)}, also following 'extraCallers' (callee -> callers) edges. */
    public Map<String, Integer> transitiveCallers(String start, Map<String, Set<String>> extraCallers) {
        Map<String, Integer> depth = new LinkedHashMap<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(start);
        Set<String> seen = new HashSet<>(List.of(start));
        Map<String, Integer> level = new HashMap<>();
        level.put(start, 0);

        while (!queue.isEmpty()) {
            String cur = queue.poll();
            Set<String> curCallers = new HashSet<>(callers.getOrDefault(cur, Set.of()));
            curCallers.addAll(extraCallers.getOrDefault(cur, Set.of()));
            for (String c : curCallers) {
                if (seen.add(c)) {
                    int d = level.get(cur) + 1;
                    level.put(c, d);
                    depth.put(c, d);
                    queue.add(c);
                }
            }
        }
        return depth;
    }

    /**
     * BFS through callees: what 'start' calls, up to 'maxDepth' levels (1 = direct callees). Only methods declared
     * in the model are kept, so calls into the JDK or libraries do not count. Returns key -> depth.
     */
    public Map<String, Integer> transitiveCallees(String start, int maxDepth) {
        Map<String, Integer> depth = new LinkedHashMap<>();
        Deque<String> queue = new ArrayDeque<>(List.of(start));
        Map<String, Integer> level = new HashMap<>(Map.of(start, 0));
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            int d = level.get(cur) + 1;
            if (d > maxDepth) {
                continue;
            }
            for (String c : callees.getOrDefault(cur, Set.of())) {
                if (declared.containsKey(c) && !level.containsKey(c)) {
                    level.put(c, d);
                    depth.put(c, d);
                    queue.add(c);
                }
            }
        }
        return depth;
    }

    /**
     * File where 'key' is declared, as a repository-relative path using '/' (same format as GitDiff and the
     * file-level co-change), or null if the key is not declared in the model.
     */
    public String fileOf(String key) {
        CtExecutable<?> ex = declared.get(key);
        if (ex == null || !ex.getPosition().isValidPosition() || ex.getPosition().getFile() == null) {
            return null;
        }
        Path file = ex.getPosition().getFile().toPath().toAbsolutePath().normalize();
        return root.relativize(file).toString().replace('\\', '/');
    }

    /** Source position of a declared method or constructor, or null if it is not declared or has no position. */
    SourcePosition positionOf(String key) {
        CtExecutable<?> ex = declared.get(key);
        return ex == null || !ex.getPosition().isValidPosition() ? null : ex.getPosition();
    }

    public CtModel model() {
        return model;
    }

    Set<String> declaredKeys() {
        return declared.keySet();
    }

    boolean isDeclared(String key) {
        return declared.containsKey(key);
    }

    public boolean isTest(String key) {
        return isInSourceDirectory(key, "/src/test/");
    }

    public boolean isApplication(String key) {
        return isInSourceDirectory(key, "/src/main/") || isInSourceDirectory(key, "/src/java/");
    }

    private boolean isInSourceDirectory(String key, String sourceDirectory) {
        CtExecutable<?> ex = declared.get(key);
        if (ex == null || !ex.getPosition().isValidPosition() || ex.getPosition().getFile() == null) {
            return false;
        }
        return ex.getPosition().getFile().getPath().replace('\\', '/').contains(sourceDirectory);
    }
}
