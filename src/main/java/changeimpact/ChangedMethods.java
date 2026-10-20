package changeimpact;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.eclipse.jgit.diff.Edit;

/** Which methods of one file a diff touched, given the methods of the file before and after the change. */
public final class ChangedMethods {

    public record MethodSpan(String key, int startLine, int endLine) {}

    private ChangedMethods() {}

    /**
     * @param before methods of the file before the change (empty if the file was added)
     * @param after  methods of the file after the change (empty if the file was deleted)
     * @param edits  the file's edits; side A = before, side B = after (JGit, 0-based, end exclusive)
     * @return normalized keys (MethodKeys.normalize) of the touched methods
     */
    public static Set<String> changed(List<MethodSpan> before, List<MethodSpan> after, List<Edit> edits) {
        Set<String> changed = new TreeSet<>();
        addTouched(before, edits, true, changed);
        addTouched(after, edits, false, changed);
        return changed;
    }

    private static void addTouched(List<MethodSpan> methods, List<Edit> edits, boolean oldSide, Set<String> changed) {
        for (Edit edit : edits) {
            int begin = (oldSide ? edit.getBeginA() : edit.getBeginB()) + 1;
            int end = Math.max(oldSide ? edit.getEndA() : edit.getEndB(), begin);
            for (MethodSpan method : methods) {
                if (method.startLine() <= end && method.endLine() >= begin) {
                    changed.add(MethodKeys.normalize(method.key()));
                }
            }
        }
    }
}
