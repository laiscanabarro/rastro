package rastro;

import java.util.List;

import rastro.ImpactReport.ImpactedFile;

/**
 * Orders the impact report's candidate files, most relevant first. An interface so strategies can be compared.
 */
public interface RankingStrategy {

    /** Returns a new list; 'candidates' is not modified. */
    List<ImpactedFile> rank(List<ImpactedFile> candidates);
}
