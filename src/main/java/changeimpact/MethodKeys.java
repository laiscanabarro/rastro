package changeimpact;

/**
 * Method keys comparable across the whole-project model (CallGraph) and single-file parses (MethodHistory).
 */
public final class MethodKeys {

    private MethodKeys() {}

    /**
     * Keeps the declaring type and the method name, and reduces each parameter type to its simple name:
     * "org.apache.commons.csv.Lexer#nextToken(org.apache.commons.csv.Token)"
     *   -> "org.apache.commons.csv.Lexer#nextToken(Token)".
     */
    public static String normalize(String key) {
        int open = key.indexOf('(');
        int close = key.lastIndexOf(')');
        if (open < 0 || close < open) {
            return key;
        }

        String parameters = key.substring(open + 1, close);
        if (parameters.isEmpty()) {
            return key;
        }

        String[] types = parameters.split(",", -1);
        for (int i = 0; i < types.length; i++) {
            int separator = Math.max(types[i].lastIndexOf('.'), types[i].lastIndexOf('$'));
            types[i] = types[i].substring(separator + 1);
        }
        return key.substring(0, open + 1) + String.join(",", types) + key.substring(close);
    }
}
