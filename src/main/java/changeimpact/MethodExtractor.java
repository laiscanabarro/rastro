package changeimpact;

import java.util.List;
import java.util.Set;

import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.revwalk.RevCommit;

/**
 * Method-level co-change: entities are normalized method keys (MethodKeys). The changed methods of each commit come
 * from the MethodHistory cache, since parsing them on every CoChange run would be far too slow.
 * Renames (of methods, classes or files) are not followed: a renamed method starts a new history.
 */
public class MethodExtractor implements EntityExtractor {

    private final MethodHistory history;

    public MethodExtractor(MethodHistory history) {
        this.history = history;
    }

    @Override
    public Set<String> changedEntities(RevCommit commit, DiffFormatter df, List<DiffEntry> javaEntries) {
        return history.changedMethods(commit);
    }
}
