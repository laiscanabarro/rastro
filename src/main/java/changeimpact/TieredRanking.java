package changeimpact;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import changeimpact.ImpactReport.ImpactedFile;

/**
 * Tiers: in both sources, then only in the call graph, then only in co-change (a call in the code is a certain
 * dependency; co-change is statistical). Within each tier:
 * - both:           confidence (desc), then graph depth (asc)
 * - only graph:     graph depth (asc), then number of caller methods in the file (desc)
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
                yield confidence != 0 ? confidence : Integer.compare(left.graphDepth(), right.graphDepth());
            }
            case 1 -> {
                int depth = Integer.compare(left.graphDepth(), right.graphDepth());
                yield depth != 0 ? depth : Integer.compare(right.graphCallers(), left.graphCallers());
            }
            default -> {
                int confidence = Double.compare(right.confidence(), left.confidence());
                yield confidence != 0 ? confidence : Integer.compare(right.support(), left.support());
            }
        };
    }
}
