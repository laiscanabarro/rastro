package changeimpact;

import java.util.List;

import changeimpact.ImpactReport.ImpactedFile;

/**
 * Orders the candidate files of the impact report (most relevant first). Kept behind an interface so the
 * evaluation can compare strategies on the same commits instead of fixing one by intuition.
 */
public interface RankingStrategy {

    /** Returns a new list; 'candidates' is not modified. */
    List<ImpactedFile> rank(List<ImpactedFile> candidates);
}
