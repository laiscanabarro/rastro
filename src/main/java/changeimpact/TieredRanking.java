package changeimpact;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import changeimpact.ImpactReport.ImpactedFile;

/**
 * Tiers: in both sources, then only in the call graph, then only in co-change (a call in the code is a certain
 * dependency; co-change is statistical). Within each tier:
 * - both:           confidence (desc), then graph distance (asc)
 * - only graph:     graph distance (asc), then number of the file's methods in the graph (desc)
 * Graph distance is the caller depth, or 1 for a callee (see ImpactedFile#graphDistance); with callers only, it is
 * the caller depth and the order is the one evaluated at file level.
 * - only co-change: confidence (desc), then support (desc)
 * Remaining ties: path (asc), so the output is deterministic.
 */
public class TieredRanking implements RankingStrategy {

    @Override
    public List<ImpactedFile> rank(List<ImpactedFile> candidates) {
        List<ImpactedFile> ranked = new ArrayList<>(candidates);
        ranked.sort(Comparator.comparingInt(TieredRanking::tier)
                .thenComparing(TieredRanking::compareWithinTier)
                .thenComparing(ImpactedFile::path));
        return ranked;
    }

    private static int tier(ImpactedFile file) {
        if (file.inGraph() && file.inCoChange()) {
            return 0;
        }
        return file.inGraph() ? 1 : 2;
    }

    private static int compareWithinTier(ImpactedFile left, ImpactedFile right) {
        return switch (tier(left)) {
            case 0 -> {
                int confidence = Double.compare(right.confidence(), left.confidence());
                yield confidence != 0 ? confidence : Integer.compare(left.graphDistance(), right.graphDistance());
            }
            case 1 -> {
                int depth = Integer.compare(left.graphDistance(), right.graphDistance());
                yield depth != 0 ? depth : Integer.compare(right.graphMethods(), left.graphMethods());
            }
            default -> {
                int confidence = Double.compare(right.confidence(), left.confidence());
                yield confidence != 0 ? confidence : Integer.compare(right.support(), left.support());
            }
        };
    }
}
