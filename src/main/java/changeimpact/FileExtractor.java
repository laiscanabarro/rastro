package changeimpact;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.revwalk.RevCommit;

/**
 * File-level co-change: each changed .java file is an entity, identified by its repository-relative path.
 * Renames are followed, so older commits are counted under the file's most recent name.
 */
public class FileExtractor implements EntityExtractor {

    private final Map<String, String> renamedTo = new HashMap<>();

    @Override
    public Set<String> changedEntities(RevCommit commit, DiffFormatter df, List<DiffEntry> javaEntries) {
        Set<String> result = new TreeSet<>();
        for (DiffEntry entry : javaEntries) {
            switch (entry.getChangeType()) {
                case DELETE -> result.add(current(entry.getOldPath()));
                case RENAME -> {
                    String current = current(entry.getNewPath());
                    result.add(current);
                    // Older commits know this file by its old path
                    renamedTo.put(entry.getOldPath(), current);
                }
                default -> result.add(current(entry.getNewPath()));
            }
        }
        return result;
    }

    private String current(String path) {
        return renamedTo.getOrDefault(path, path);
    }
}
