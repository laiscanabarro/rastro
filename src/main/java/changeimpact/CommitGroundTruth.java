package changeimpact;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.eclipse.jgit.diff.DiffEntry;

/**
 * The other .java files changed in the same commit as the seed: what the developer actually had to change too.
 * Files created in the commit are left out, since they do not exist at the parent and no technique could predict
 * them (keeping them would lower every technique's recall by the same noise).
 */
public class CommitGroundTruth implements GroundTruth {

    @Override
    public Set<String> truth(List<DiffEntry> javaEntries, String seed) {
        Set<String> truth = new TreeSet<>();
        for (DiffEntry entry : javaEntries) {
            switch (entry.getChangeType()) {
                case MODIFY, DELETE, RENAME -> {
                    String path = entry.getOldPath();
                    if (!path.equals(seed)) {
                        truth.add(path);
                    }
                }
                case ADD, COPY -> {
                    // These paths did not exist in the parent, where predictions are made.
                }
            }
        }
        return truth;
    }
}
