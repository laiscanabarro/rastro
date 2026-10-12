package changeimpact;

import java.util.List;
import java.util.Set;

import org.eclipse.jgit.diff.DiffEntry;

/**
 * What counts as a correct prediction for one query (a seed file changed in a historical commit).
 * Behind an interface so the commit-based definition can be swapped (e.g. for ALEXANDRIA).
 */
public interface GroundTruth {

    /**
     * @param javaEntries the commit's .java changes against its parent (rename detection on)
     * @param seed        path, at the parent, of the file treated as "the change"
     * @return paths, at the parent, of the files that should be predicted
     */
    Set<String> truth(List<DiffEntry> javaEntries, String seed);
}
