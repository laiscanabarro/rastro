package changeimpact;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.Edit;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.util.io.DisabledOutputStream;

/** Reads the diff between the merge base of HEAD and baseRef and HEAD. Considers commits only, not the working tree. */
public class GitDiff {

    /**
     * @return .java file (repository-relative path, using '/') -> changed lines
     *         (line numbers in the new file, 1-based)
     */
    public static Map<String, Set<Integer>> changedLines(File repoDir, String baseRef) throws IOException {
        Map<String, Set<Integer>> result = new TreeMap<>();

        FileRepositoryBuilder builder = new FileRepositoryBuilder().findGitDir(repoDir);
        if (builder.getGitDir() == null) {
            throw new IllegalArgumentException("'" + repoDir + "' is not a Git repository.");
        }
        // CallGraph resolves src/main/java and src/test/java from repoDir, so it must be the repository root
        if (!new File(repoDir, ".git").exists()) {
            throw new IllegalArgumentException("'" + repoDir + "' is not the repository root (try '"
                    + builder.getGitDir().getParentFile() + "').");
        }

        try (Repository repo = builder.build();
             RevWalk walk = new RevWalk(repo)) {

            ObjectId headId = repo.resolve("HEAD");
            if (headId == null) {
                throw new IllegalArgumentException("Reference 'HEAD' not found (repository has no commits).");
            }
            ObjectId baseId = repo.resolve(baseRef);
            if (baseId == null) {
                throw new IllegalArgumentException("Base reference '" + baseRef + "' not found.");
            }

            RevCommit head = walk.parseCommit(headId);
            RevCommit base = walk.parseCommit(baseId);
            walk.setRevFilter(RevFilter.MERGE_BASE);
            walk.markStart(head);
            walk.markStart(base);
            RevCommit mergeBase = walk.next();
            String mergeBaseName = (mergeBase != null) ? mergeBase.getName() : base.getName();

            ObjectId oldTree = repo.resolve(mergeBaseName + "^{tree}");
            ObjectId newTree = repo.resolve("HEAD^{tree}");

            try (DiffFormatter df = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
                df.setRepository(repo);
                df.setDetectRenames(true);

                for (DiffEntry entry : df.scan(oldTree, newTree)) {
                    if (entry.getChangeType() == DiffEntry.ChangeType.DELETE) {
                        continue;
                    }
                    String path = entry.getNewPath();
                    if (!path.endsWith(".java")) {
                        continue;
                    }

                    Set<Integer> lines = new TreeSet<>();
                    for (Edit edit : df.toFileHeader(entry).toEditList()) {
                        int begin = edit.getBeginB() + 1;           // JGit uses zero-based indexing
                        int end = Math.max(edit.getEndB(), begin);  // For pure deletions, mark the following line
                        for (int l = begin; l <= end; l++) {
                            lines.add(l);
                        }
                    }
                    result.put(path, lines);
                }
            }
        }
        return result;
    }
}
