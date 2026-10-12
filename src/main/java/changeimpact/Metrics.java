package changeimpact;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Metrics for one query. Suggested convention: an undefined value is Double.NaN, and the evaluation summary
 * averages only the defined values (and reports how many there were).
 */
public final class Metrics {

    private Metrics() {}

    /** Correct predictions / predictions. Undefined (NaN) when nothing was predicted. */
    public static double precision(Collection<String> predicted, Set<String> truth) {
        if (predicted.isEmpty()) {
            return Double.NaN;
        }
        Set<String> uniquePredicted = new HashSet<>(predicted);
        uniquePredicted.retainAll(truth);
        return uniquePredicted.size() / (double) predicted.size();
    }

    /** Correct predictions / files that should have been predicted. Undefined (NaN) when the truth is empty. */
    public static double recall(Collection<String> predicted, Set<String> truth) {
        if (truth.isEmpty()) {
            return Double.NaN;
        }
        Set<String> found = new HashSet<>(predicted);
        found.retainAll(truth);
        return found.size() / (double) truth.size();
    }

    /** Harmonic mean; 0 when recall is 0, even if precision is undefined because nothing was predicted. */
    public static double f1(double precision, double recall) {
        if (Double.isNaN(recall)) {
            return Double.NaN;
        }
        if (recall == 0.0) {
            return 0.0;
        }
        if (Double.isNaN(precision)) {
            return Double.NaN;
        }
        return 2.0 * precision * recall / (precision + recall);
    }

    /**
     * Precision among the first k predictions of a ranked list.
     * Uses k as the denominator (standard in information retrieval), so a list shorter than k is penalized.
     * Duplicate predictions count as one relevant file, while all returned positions remain in the denominator.
     */
    public static double precisionAtK(List<String> ranked, Set<String> truth, int k) {
        if (k <= 0) {
            return Double.NaN;
        }
        Set<String> found = new HashSet<>();
        for (int i = 0; i < Math.min(k, ranked.size()); i++) {
            String path = ranked.get(i);
            if (truth.contains(path)) {
                found.add(path);
            }
        }
        return found.size() / (double) k;
    }

    /** Fraction of the truth found among the first k predictions. NaN when the truth is empty. */
    public static double recallAtK(List<String> ranked, Set<String> truth, int k) {
        if (truth.isEmpty()) {
            return Double.NaN;
        }
        if (k <= 0) {
            return 0.0;
        }
        Set<String> found = new HashSet<>();
        for (int i = 0; i < Math.min(k, ranked.size()); i++) {
            String path = ranked.get(i);
            if (truth.contains(path)) {
                found.add(path);
            }
        }
        return found.size() / (double) truth.size();
    }
}
