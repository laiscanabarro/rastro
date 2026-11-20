package changeimpact;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import changeimpact.ImpactReport.ImpactedFile;

/**
 * Variant of {@link TieredRanking} to test the hypothesis seen in the report: within the "both" tier, graph depth
 * comes before confidence (a direct caller ranks above a distant one that changed together more often).
 * The other tiers follow TieredRanking.
 */
public class DepthFirstRanking implements RankingStrategy {

    @Override
    public List<ImpactedFile> rank(List<ImpactedFile> candidates) {
        List<ImpactedFile> ranked = new ArrayList<>(candidates);
        ranked.sort(Comparator.comparingInt(DepthFirstRanking::tier)
                .thenComparing(DepthFirstRanking::compareWithinTier)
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
                int depth = Integer.compare(left.graphDistance(), right.graphDistance());
                yield depth != 0 ? depth : Double.compare(right.confidence(), left.confidence());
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
