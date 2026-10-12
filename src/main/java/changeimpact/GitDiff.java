package changeimpact;

import java.io.File;
import java.io.IOException;
import java.util.HashSet;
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
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.PathSuffixFilter;
import org.eclipse.jgit.util.io.DisabledOutputStream;

/** Reads the diff between the merge base of HEAD and baseRef and HEAD. Considers commits only, not the working tree. */
public class GitDiff {

    /** Opens the repository whose root is repoDir. The caller must close it. */
    public static Repository open(File repoDir) throws IOException {
        FileRepositoryBuilder builder = new FileRepositoryBuilder().findGitDir(repoDir);
        if (builder.getGitDir() == null) {
            throw new IllegalArgumentException("'" + repoDir + "' is not a Git repository.");
        }
        // CallGraph resolves src/main/java and src/test/java from repoDir, so it must be the repository root
        if (!new File(repoDir, ".git").exists()) {
            throw new IllegalArgumentException("'" + repoDir + "' is not the repository root (try '"
                    + builder.getGitDir().getParentFile() + "').");
        }
        return builder.build();
    }

    /** Merge base of HEAD and baseRef, i.e. the last commit before the analyzed change. */
    public static ObjectId mergeBase(Repository repo, String baseRef) throws IOException {
        ObjectId headId = repo.resolve("HEAD");
        if (headId == null) {
            throw new IllegalArgumentException("Reference 'HEAD' not found (repository has no commits).");
        }
        ObjectId baseId = repo.resolve(baseRef);
        if (baseId == null) {
            throw new IllegalArgumentException("Base reference '" + baseRef + "' not found.");
        }

        try (RevWalk walk = new RevWalk(repo)) {
            RevCommit head = walk.parseCommit(headId);
            RevCommit base = walk.parseCommit(baseId);
            walk.setRevFilter(RevFilter.MERGE_BASE);
            walk.markStart(head);
            walk.markStart(base);
            RevCommit mergeBase = walk.next();
            return (mergeBase != null) ? mergeBase.getId() : base.getId();
        }
    }

    /** .java files (repository-relative paths, using '/') that exist in 'commit'. */
    public static Set<String> javaFilesAt(Repository repo, ObjectId commit) throws IOException {
        Set<String> result = new HashSet<>();
        try (RevWalk walk = new RevWalk(repo);
             TreeWalk tree = new TreeWalk(repo)) {
            tree.addTree(walk.parseCommit(commit).getTree());
            tree.setRecursive(true);
            tree.setFilter(PathSuffixFilter.create(".java"));
            while (tree.next()) {
                result.add(tree.getPathString());
            }
        }
        return result;
    }

    public static Map<String, Set<Integer>> changedLines(Repository repo, ObjectId mergeBase) throws IOException {
        Map<String, Set<Integer>> result = new TreeMap<>();

        ObjectId oldTree = repo.resolve(mergeBase.getName() + "^{tree}");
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
        return result;
    }
}
