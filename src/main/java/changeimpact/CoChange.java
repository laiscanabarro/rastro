package changeimpact;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevSort;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.util.io.DisabledOutputStream;

/**
 * Co-change (evolutionary coupling) mined from the history before the analyzed change, as association rules
 * (Zimmermann et al., 2004). The granularity is defined by the {@link EntityExtractor}.
 */
public class CoChange {

    public record Result(String entity, int support, double confidence) {}

    private final Map<String, Integer> commitsPerEntity = new HashMap<>();
    private final Map<String, Map<String, Integer>> commitsPerPair = new HashMap<>();
    private int analyzedCommits;

    /**
     * Walks the history from 'end' (inclusive) back to the first commit. Only history before the change is used,
     * otherwise the commit being predicted would be part of the data.
     *
     * @param end               merge base of the analyzed change
     * @param maxFilesPerCommit commits with more .java files than this are skipped (mass reformatting/renaming)
     */
    public CoChange(Repository repo, ObjectId end, EntityExtractor extractor, int maxFilesPerCommit) throws IOException {
        try (RevWalk walk = new RevWalk(repo); DiffFormatter df = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            walk.sort(RevSort.TOPO);
            walk.markStart(walk.parseCommit(end));

            df.setRepository(repo);
            df.setDetectRenames(true);

            RevCommit commit;
            while ((commit = walk.next()) != null) {
                if (commit.getParentCount() != 1) {
                    continue;
                }

                RevCommit parent = commit.getParent(0);
                walk.parseHeaders(parent);
                List<DiffEntry> javaEntries = new ArrayList<>();
                for (DiffEntry entry : df.scan(parent.getTree(), commit.getTree())) {
                    if (entry.getOldPath().endsWith(".java") || entry.getNewPath().endsWith(".java")) {
                        javaEntries.add(entry);
                    }
                }
                if (javaEntries.isEmpty() || javaEntries.size() > maxFilesPerCommit) {
                    continue;
                }
                count(extractor.changedEntities(df, javaEntries));
            }
        }
    }

    /** Adds one commit that changed all 'entities' together. */
    private void count(Set<String> entities) {
        for (String entity : entities) {
            commitsPerEntity.merge(entity, 1, Integer::sum);
        }
        for (String a : entities) {
            for (String b : entities) {
                if (!a.equals(b)) {
                    commitsPerPair.computeIfAbsent(a, k -> new HashMap<>()).merge(b, 1, Integer::sum);
                }
            }
        }
        analyzedCommits++;
    }

    /**
     * Entities that changed together with 'entity', ordered by confidence, then support (both descending),
     * then name, so the output is deterministic.
     */
    public List<Result> coChanged(String entity, int minSupport) {
        int entityCommits = commits(entity);
        if (entityCommits == 0) {
            return List.of();
        }

        List<Result> results = new ArrayList<>();
        for (Map.Entry<String, Integer> pair : commitsPerPair.getOrDefault(entity, Map.of()).entrySet()) {
            int support = pair.getValue();
            if (support >= minSupport) {
                results.add(new Result(pair.getKey(), support, support / (double) entityCommits));
            }
        }
        results.sort(Comparator.comparingDouble(Result::confidence).reversed()
                .thenComparing(Comparator.comparingInt(Result::support).reversed())
                .thenComparing(Result::entity));
        return results;
    }

    public int commits(String entity) {
        return commitsPerEntity.getOrDefault(entity, 0);
    }

    public int analyzedCommits() {
        return analyzedCommits;
    }
}
