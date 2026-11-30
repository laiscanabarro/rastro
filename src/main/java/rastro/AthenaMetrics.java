package rastro;

import java.util.Arrays;

/**
 * Ranking metrics as in ATHENA's calculate_metric (main_multi.py), using scores (higher = more relevant) instead of
 * ATHENA's distances.
 */
public final class AthenaMetrics {

    /**
     * @param firstRank  rank of the best-ranked ground-truth method (corpusSize when none was found)
     * @param rr         1 / firstRank
     * @param ap         ATHENA's average precision: the mean of (position / rank) over the FOUND ground-truth items
     *                   only (0 when none was found)
     * @param hit10      firstRank <= 10
     * @param truthFound ground-truth items with a rank below corpusSize
     */
    public record Result(double firstRank, double rr, double ap, boolean hit10, int truthFound) {}

    private AthenaMetrics() {}

    /**
     * Rank of each ground-truth item. Ties are pessimistic, as in ATHENA (tied methods all take the rank of the last
     * one), and an item with score 0 gets rank corpusSize ("not found").
     *
     * @param corpusScores score of every corpus method, the query's own methods already left out
     * @param truthScores  score of each ground-truth item (best score among its overloads)
     * @param corpusSize   size of the whole corpus, as ATHENA counts it (query methods included)
     */
    public static double[] ranks(double[] corpusScores, double[] truthScores, int corpusSize) {
        if (corpusSize <= 0) {
            throw new IllegalArgumentException("corpusSize must be positive");
        }

        double[] ranks = new double[truthScores.length];
        for (int i = 0; i < truthScores.length; i++) {
            double truthScore = truthScores[i];
            if (truthScore == 0) {
                ranks[i] = corpusSize;
                continue;
            }

            int rank = 0;
            for (double score : corpusScores) {
                if (score >= truthScore) {
                    rank++;
                }
            }
            ranks[i] = Math.max(rank, 1);
        }
        return ranks;
    }

    public static Result compute(double[] truthRanks, int corpusSize) {
        if (corpusSize <= 0) {
            throw new IllegalArgumentException("corpusSize must be positive");
        }
        if (truthRanks.length == 0) {
            throw new IllegalArgumentException("truthRanks must contain at least one rank");
        }

        double[] sortedRanks = truthRanks.clone();
        Arrays.sort(sortedRanks);
        double firstRank = sortedRanks[0];
        double apSum = 0;
        int truthFound = 0;
        for (int i = 0; i < sortedRanks.length; i++) {
            double rank = sortedRanks[i];
            if (rank >= corpusSize) {
                break;
            }
            apSum += (i + 1.0) / rank;
            truthFound++;
        }

        double ap = truthFound == 0 ? 0 : apSum / truthFound;
        return new Result(firstRank, 1.0 / firstRank, ap, firstRank <= 10, truthFound);
    }
}
