package rastro;

import java.io.IOException;
import java.util.List;
import java.util.Set;

import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.revwalk.RevCommit;

/** Granularity of co-change: which entities (files, methods) a commit changed. */
public interface EntityExtractor {

    /**
     * Called once per commit, newest first, so implementations may keep state across commits (e.g. renames).
     *
     * @param javaEntries the commit's .java changes against its parent
     */
    Set<String> changedEntities(RevCommit commit, DiffFormatter df, List<DiffEntry> javaEntries) throws IOException;
}
