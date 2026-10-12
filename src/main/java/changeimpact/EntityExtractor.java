package changeimpact;

import java.io.IOException;
import java.util.List;
import java.util.Set;

import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;

/**
 * Defines the granularity of co-change: which entities (files, methods...) a commit changed.
 * Keys must use the same format as the queries made to {@link CoChange}.
 */
public interface EntityExtractor {

    /**
     * Called once per commit, from the newest to the oldest (children before parents), so implementations
     * may keep state across commits (e.g. to follow renames).
     *
     * @param df          formatter already configured for the repository, with rename detection
     * @param javaEntries the commit's .java changes against its parent
     */
    Set<String> changedEntities(DiffFormatter df, List<DiffEntry> javaEntries) throws IOException;
}
