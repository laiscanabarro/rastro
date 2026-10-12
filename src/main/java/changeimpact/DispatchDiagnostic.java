package changeimpact;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import spoon.reflect.code.CtAbstractInvocation;
import spoon.reflect.code.CtForEach;
import spoon.reflect.code.CtInvocation;
import spoon.reflect.declaration.CtElement;
import spoon.reflect.declaration.CtExecutable;
import spoon.reflect.declaration.CtMethod;
import spoon.reflect.reference.CtExecutableReference;
import spoon.reflect.reference.CtTypeReference;
import spoon.reflect.visitor.filter.TypeFilter;

/**
 * Measures how many transitive callers the call graph misses because of dynamic dispatch (calls through a
 * supertype that reach a project override) and of for-each loops (implicit iterator()/hasNext()/next() calls).
 * Diagnostic only: CallGraph itself is not changed.
 *
 * Two resolutions are compared:
 * - CHA (class hierarchy analysis): a call to a supertype method reaches every project override whose class is a
 *   subtype of the receiver's static type.
 * - CHA + type: additionally, for non-void methods, the call's static type must match the override's return type
 *   (separates Iterator&lt;CSVRecord&gt;.next() from Iterator&lt;String&gt;.next()).
 *
 * Usage: repository, classpath-file, method-key...
 */
public class DispatchDiagnostic {

    private static final String ITERATOR_NEXT = "java.util.Iterator#next()";
    private static final String ITERATOR_HAS_NEXT = "java.util.Iterator#hasNext()";

    private final CallGraph graph;
    private final Map<String, Set<CtMethod<?>>> overriders = new HashMap<>();
    private final Map<String, Set<String>> cha = new HashMap<>();
    private final Map<String, Set<String>> chaTyped = new HashMap<>();
    private int dispatchSites;
    private int forEachSites;

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: <repository> <classpath-file> <method-key>...");
            System.exit(1);
            return;
        }
        String[] classpath = Files.readString(Path.of(args[1])).trim().split(File.pathSeparator);
        DispatchDiagnostic d = new DispatchDiagnostic(new CallGraph(new File(args[0]).getAbsoluteFile(), classpath));
        System.out.println("Call sites through a supertype that reach a project override: " + d.dispatchSites);
        System.out.println("For-each loops over project types: " + d.forEachSites);
        for (int i = 2; i < args.length; i++) {
            d.report(args[i]);
        }
    }

    DispatchDiagnostic(CallGraph graph) {
        this.graph = graph;
        collectOverriders();
        collectDispatchEdges();
        collectForEachEdges();
    }

    private void collectOverriders() {
        for (CtMethod<?> m : graph.model().getElements(new TypeFilter<>(CtMethod.class))) {
            // getOverridingExecutable() returns the method that m overrides, one level up; walk to the top.
            // It misses generic supertypes (CSVRecordIterator#next() returning CSVRecord does not resolve to
            // Iterator<E>#next()), so the top definitions, which resolve type arguments, are added as well.
            CtExecutableReference<?> sup = m.getReference().getOverridingExecutable();
            Set<String> seen = new HashSet<>();
            while (sup != null && seen.add(CallGraph.key(sup))) {
                overriders.computeIfAbsent(CallGraph.key(sup), k -> new HashSet<>()).add(m);
                sup = sup.getOverridingExecutable();
            }
            for (CtMethod<?> top : m.getTopDefinitions()) {
                if (top != m) {
                    overriders.computeIfAbsent(CallGraph.key(top.getReference()), k -> new HashSet<>()).add(m);
                }
            }
        }
    }

    private void collectDispatchEdges() {
        for (CtAbstractInvocation<?> inv : graph.model().getElements(new TypeFilter<>(CtAbstractInvocation.class))) {
            if (!(inv instanceof CtInvocation<?> call) || call.getExecutable() == null) {
                continue;
            }
            Set<CtMethod<?>> targets = overriders.get(CallGraph.key(call.getExecutable()));
            CtElement caller = CallGraph.enclosingExecutable(call);
            if (targets == null || caller == null) {
                continue;
            }
            String callerKey = CallGraph.key(((CtExecutable<?>) caller).getReference());
            CtTypeReference<?> receiver = (call.getTarget() != null) ? call.getTarget().getType() : null;
            boolean reached = false;
            for (CtMethod<?> target : targets) {
                if (receiver != null && !target.getDeclaringType().getReference().isSubtypeOf(receiver)) {
                    continue;
                }
                reached = true;
                String targetKey = CallGraph.key(target.getReference());
                add(cha, targetKey, callerKey);
                if (sameType(call.getType(), target.getType())) {
                    add(chaTyped, targetKey, callerKey);
                }
            }
            if (reached) {
                dispatchSites++;
            }
        }
    }

    private void collectForEachEdges() {
        for (CtForEach loop : graph.model().getElements(new TypeFilter<>(CtForEach.class))) {
            CtTypeReference<?> iterable = loop.getExpression().getType();
            CtElement caller = CallGraph.enclosingExecutable(loop);
            if (iterable == null || iterable.getTypeDeclaration() == null || caller == null) {
                continue;
            }
            String iteratorKey = iterable.getTypeErasure().getQualifiedName() + "#iterator()";
            if (!graph.isDeclared(iteratorKey)) {
                continue; // arrays, JDK collections: no project code is called
            }
            forEachSites++;
            String callerKey = CallGraph.key(((CtExecutable<?>) caller).getReference());
            add(cha, iteratorKey, callerKey);
            add(chaTyped, iteratorKey, callerKey);

            CtTypeReference<?> element = loop.getVariable().getType();
            for (CtMethod<?> next : overriders.getOrDefault(ITERATOR_NEXT, Set.of())) {
                String nextKey = CallGraph.key(next.getReference());
                add(cha, nextKey, callerKey);
                if (sameType(element, next.getType())) {
                    add(chaTyped, nextKey, callerKey);
                }
            }
            for (CtMethod<?> hasNext : overriders.getOrDefault(ITERATOR_HAS_NEXT, Set.of())) {
                String hasNextKey = CallGraph.key(hasNext.getReference());
                add(cha, hasNextKey, callerKey);
                boolean typedIterator = overriders.getOrDefault(ITERATOR_NEXT, Set.of()).stream()
                        .anyMatch(n -> n.getDeclaringType() == hasNext.getDeclaringType() && sameType(element, n.getType()));
                if (typedIterator) {
                    add(chaTyped, hasNextKey, callerKey);
                }
            }
        }
    }

    /** True when either side is void/unknown (nothing to compare) or both erase to the same type. */
    private static boolean sameType(CtTypeReference<?> a, CtTypeReference<?> b) {
        if (a == null || b == null || "void".equals(a.getSimpleName()) || "void".equals(b.getSimpleName())) {
            return true;
        }
        return a.getTypeErasure().getQualifiedName().equals(b.getTypeErasure().getQualifiedName());
    }

    private static void add(Map<String, Set<String>> edges, String callee, String caller) {
        edges.computeIfAbsent(callee, k -> new HashSet<>()).add(caller);
    }

    private void report(String method) {
        if (!graph.isDeclared(method)) {
            System.out.println("\n* " + method + ": not declared in the model");
            return;
        }
        Set<String> original = graph.transitiveCallers(method).keySet();
        Set<String> withCha = graph.transitiveCallers(method, cha).keySet();
        Set<String> withChaTyped = graph.transitiveCallers(method, chaTyped).keySet();

        System.out.println("\n* " + method);
        System.out.println("  Original:   " + summary(original));
        System.out.println("  CHA:        " + summary(withCha) + "  (+" + (withCha.size() - original.size()) + ")");
        System.out.println("  CHA + type: " + summary(withChaTyped) + "  (+" + (withChaTyped.size() - original.size()) + ")");
        // Extra edges pointing into the original caller set: if there are some but nothing is added, their callers
        // were already reached through other (static) paths
        Set<String> chain = new HashSet<>(original);
        chain.add(method);
        Set<String> edgeCallers = new TreeSet<>();
        int edges = 0;
        for (String callee : chain) {
            for (String caller : chaTyped.getOrDefault(callee, Set.of())) {
                edges++;
                edgeCallers.add(caller);
            }
        }
        long alreadyThere = edgeCallers.stream().filter(chain::contains).count();
        System.out.println("  CHA + type edges into the caller set: " + edges + " (from " + edgeCallers.size()
                + " callers, " + alreadyThere + " already in the original set)");

        printAdded("Added by CHA", withCha, original);
        printAdded("Added by CHA + type", withChaTyped, original);
    }

    private void printAdded(String title, Set<String> resolved, Set<String> original) {
        Set<String> added = new TreeSet<>(resolved);
        added.removeAll(original);
        System.out.println("  " + title + ":");
        added.forEach(k -> System.out.println("    " + (graph.isTest(k) ? "[test] " : "[app]  ") + k));
    }

    private String summary(Set<String> callers) {
        long app = callers.stream().filter(graph::isApplication).count();
        long test = callers.stream().filter(graph::isTest).count();
        return callers.size() + " (application " + app + ", test " + test + ")";
    }
}
