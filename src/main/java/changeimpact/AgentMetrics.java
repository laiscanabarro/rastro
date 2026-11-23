package changeimpact;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Metrics of the coding-agent experiment on ALEXANDRIA, computed as in AlexandriaEvaluation (AthenaMetrics), so the
 * agent's numbers sit next to the tool's, ATHENA's and TF-IDF's in Table 5.2 and can be paired query by query.
 *
 * Inputs: the queries written by AlexandriaAgentCases (seed method and ground truth), the runs written by
 * analysis/run_agent.py (&lt;runs-dir&gt;/&lt;case&gt;/&lt;condition&gt;/&lt;rep&gt;/answer.json) and the per-query CSVs of
 * AlexandriaEvaluation, which give each query's corpus size (the application methods at the parent commit).
 *
 * The agent's answer is a ranked list of methods (file + name), so, unlike the tool, it has no scores and no ties:
 * the rank of a method is its position in the list. A ground-truth method the agent did not list is "not found"
 * (rank = corpus size), as for the tool.
 *
 * Output: one row per (case, condition, repetition, scope), with the same metric columns as AlexandriaEvaluation.
 *
 * Usage: &lt;queries.csv&gt; &lt;runs-dir&gt; &lt;output-csv&gt; &lt;alexandria-evaluation-csv...&gt;
 * e.g. output/agent/queries.csv output/agent/runs output/agent/metrics.csv output/alexandria-compress.csv output/alexandria-lang.csv
 */
public class AgentMetrics {

    private static final List<String> SCOPES = List.of("whole", "inner", "outer");
    private static final List<String> CONDITIONS = List.of("pure", "context");

    /** One query of the experiment (a row of queries.csv). */
    record AgentQuery(String caseId, String repo, String parent, String methodPath, String file, List<String> truth) {}

    /** Metrics of one run in one scope. */
    record Row(AgentQuery query, String condition, int rep, String scope, int listed, AthenaMetrics.Result result) {}

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("Usage: <queries.csv> <runs-dir> <output-csv> <alexandria-evaluation-csv...>");
            System.exit(1);
            return;
        }
        List<AgentQuery> queries = readQueries(Path.of(args[0]));
        Path runs = Path.of(args[1]);
        Map<String, Integer> corpusSizes = new HashMap<>();
        for (int i = 3; i < args.length; i++) {
            corpusSizes.putAll(readCorpusSizes(Path.of(args[i])));
        }

        ObjectMapper json = new ObjectMapper();
        List<Row> rows = new ArrayList<>();
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(args[2])))) {
            out.println("case_id,repo,parent,method_path,condition,rep,scope,listed,rank,rr,ap,hit10,truth_found,corpus_size");
            for (AgentQuery query : queries) {
                Integer corpusSize = corpusSizes.get(query.parent() + "|" + query.methodPath());
                if (corpusSize == null) {
                    throw new IllegalStateException("No corpus size for " + query.caseId() + " in the evaluation CSVs");
                }
                for (String condition : CONDITIONS) {
                    Path conditionDir = runs.resolve(query.caseId()).resolve(condition);
                    for (int rep = 1; Files.exists(conditionDir.resolve(rep + "/answer.json")); rep++) {
                        List<String> answer = readAnswer(json, conditionDir.resolve(rep + "/answer.json"));
                        List<String> ranked = cleanAnswer(answer, query.methodPath());
                        for (String scope : SCOPES) {
                            double[] ranks = truthRanks(ranked, query.truth(), query.file(), scope, corpusSize);
                            AthenaMetrics.Result result = AthenaMetrics.compute(ranks, corpusSize);
                            rows.add(new Row(query, condition, rep, scope, ranked.size(), result));
                            out.printf(Locale.ROOT, "%s,%s,%s,%s,%s,%d,%s,%d,%.0f,%.6f,%.6f,%d,%d,%d%n", query.caseId(),
                                    query.repo(), query.parent(), query.methodPath(), condition, rep, scope, ranked.size(),
                                    result.firstRank(), result.rr(), result.ap(), result.hit10() ? 1 : 0,
                                    result.truthFound(), corpusSize);
                        }
                    }
                }
            }
        }
        printSummary(rows);
    }

    /**
     * The agent's list as it will be ranked, from the methods it returned ("file/method", in its order).
     *
     * Cleaning rules: malformed entries are dropped, the seed method is dropped, and duplicate method paths keep
     * their first occurrence. Valid-looking methods outside the corpus cannot be identified here, so they remain
     * in the ranked list and keep the slot consumed by the agent.
     *
     * @param answer     the agent's methods, in its order, as file + "/" + method
     * @param seedMethod the query's method path, in the same format
     */
    static List<String> cleanAnswer(List<String> answer, String seedMethod) {
        List<String> cleaned = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String method : answer) {
            if (method == null) {
                continue;
            }
            String normalized = method.trim();
            if (normalized.isEmpty() || normalized.indexOf('/') < 0
                    || normalized.equals(seedMethod == null ? "" : seedMethod.trim())
                    || !seen.add(normalized)) {
                continue;
            }
            cleaned.add(normalized);
        }
        return cleaned;
    }

    /**
     * Rank of each ground-truth method in one scope, for AthenaMetrics.compute.
     *
     * The rank is position 1-based in 'ranked', counting only methods in the requested scope. "whole" includes every
     * method, "inner" includes only the seed file, and "outer" includes only other files. A truth method outside the
     * scope or absent from the answer gets rank corpusSize. Repeated truth entries preserve repeated ranks.
     *
     * @param ranked     the cleaned answer (see cleanAnswer)
     * @param truth      the ground truth, as method paths
     * @param seedFile   the seed method's file
     * @param corpusSize the query's corpus size (rank used for "not found")
     */
    static double[] truthRanks(List<String> ranked, List<String> truth, String seedFile, String scope, int corpusSize) {
        if (corpusSize <= 0) {
            throw new IllegalArgumentException("corpusSize must be positive");
        }
        double[] ranks = new double[truth.size()];
        java.util.Arrays.fill(ranks, corpusSize);

        for (int i = 0; i < truth.size(); i++) {
            String truthMethod = truth.get(i);
            if (truthMethod == null || truthMethod.indexOf('/') < 0) {
                continue;
            }
            String truthFile = truthMethod.substring(0, truthMethod.lastIndexOf('/'));
            boolean inScope = switch (scope) {
                case "inner" -> seedFile.equals(truthFile);
                case "outer" -> !seedFile.equals(truthFile);
                default -> "whole".equals(scope);
            };
            if (!inScope) {
                continue;
            }

            int scopedRank = 0;
            for (String rankedMethod : ranked) {
                if (rankedMethod == null) {
                    continue;
                }
                int separator = rankedMethod.lastIndexOf('/');
                if (separator < 0) {
                    continue;
                }
                String rankedFile = rankedMethod.substring(0, separator);
                boolean rankedInScope = switch (scope) {
                    case "inner" -> seedFile.equals(rankedFile);
                    case "outer" -> !seedFile.equals(rankedFile);
                    default -> "whole".equals(scope);
                };
                if (!rankedInScope) {
                    continue;
                }
                scopedRank++;
                if (rankedMethod.equals(truthMethod)) {
                    ranks[i] = scopedRank;
                    break;
                }
            }
        }
        return ranks;
    }

    /**
     * Means per condition and scope, printed to the terminal (the CSV keeps every run, for the tests).
     *
     * Repetitions are averaged for each query first, then queries are averaged equally. The table also reports the
     * mean, across queries, of the population standard deviation of RR across repetitions.
     */
    static void printSummary(List<Row> rows) {
        System.out.printf("%n%-9s %-6s %6s %6s %6s %6s %10s %9s%n",
                "condition", "scope", "n", "MRR", "MAP", "H@10", "not found", "RR std");
        for (String condition : CONDITIONS) {
            for (String scope : SCOPES) {
                Map<String, List<Row>> repetitionsByQuery = new LinkedHashMap<>();
                for (Row row : rows) {
                    if (!row.condition().equals(condition) || !row.scope().equals(scope)) {
                        continue;
                    }
                    String key = row.query().caseId() + "|" + row.query().parent() + "|" + row.query().methodPath();
                    repetitionsByQuery.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
                }
                if (repetitionsByQuery.isEmpty()) {
                    continue;
                }

                double mrrSum = 0;
                double mapSum = 0;
                double hitSum = 0;
                double noneFoundSum = 0;
                double rrStdSum = 0;
                for (List<Row> repetitions : repetitionsByQuery.values()) {
                    double rrSum = 0;
                    double apSum = 0;
                    double hitQuerySum = 0;
                    double noneFoundQuerySum = 0;
                    for (Row row : repetitions) {
                        AthenaMetrics.Result result = row.result();
                        rrSum += result.rr();
                        apSum += result.ap();
                        hitQuerySum += result.hit10() ? 1 : 0;
                        noneFoundQuerySum += result.truthFound() == 0 ? 1 : 0;
                    }
                    int repCount = repetitions.size();
                    double rrMean = rrSum / repCount;
                    mrrSum += rrMean;
                    mapSum += apSum / repCount;
                    hitSum += hitQuerySum / repCount;
                    noneFoundSum += noneFoundQuerySum / repCount;

                    double rrVariance = 0;
                    for (Row row : repetitions) {
                        double difference = row.result().rr() - rrMean;
                        rrVariance += difference * difference;
                    }
                    rrStdSum += Math.sqrt(rrVariance / repCount);
                }
                int queryCount = repetitionsByQuery.size();
                System.out.printf(Locale.ROOT, "%-9s %-6s %6d %6.3f %6.3f %6.3f %9.1f%% %9.3f%n",
                        condition, scope, queryCount, mrrSum / queryCount, mapSum / queryCount,
                        hitSum / queryCount, 100.0 * noneFoundSum / queryCount,
                        rrStdSum / queryCount);
            }
        }
    }

    static List<String> readAnswer(ObjectMapper json, Path file) throws IOException {
        List<String> methods = new ArrayList<>();
        for (JsonNode m : json.readTree(file.toFile()).path("methods")) {
            methods.add(m.path("file").asText() + "/" + m.path("method").asText());
        }
        return methods;
    }

    static List<AgentQuery> readQueries(Path csv) throws IOException {
        List<String> lines = Files.readAllLines(csv);
        List<String> header = AlexandriaEvaluation.parseCsvLine(lines.get(0));
        List<AgentQuery> queries = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            List<String> f = AlexandriaEvaluation.parseCsvLine(line);
            queries.add(new AgentQuery(f.get(header.indexOf("case_id")), f.get(header.indexOf("repo")),
                    f.get(header.indexOf("parent")), f.get(header.indexOf("method_path")), f.get(header.indexOf("file")),
                    List.of(f.get(header.indexOf("truth")).split(";"))));
        }
        return queries;
    }

    /** (parent|method path) -> corpus size, from AlexandriaEvaluation's per-query CSV. */
    static Map<String, Integer> readCorpusSizes(Path csv) throws IOException {
        Map<String, Integer> sizes = new HashMap<>();
        List<String> lines = Files.readAllLines(csv);
        List<String> header = AlexandriaEvaluation.parseCsvLine(lines.get(0));
        int parent = header.indexOf("parent"), path = header.indexOf("method_path"), size = header.indexOf("corpus_size");
        for (String line : lines.subList(1, lines.size())) {
            List<String> f = AlexandriaEvaluation.parseCsvLine(line);
            sizes.put(f.get(parent) + "|" + f.get(path), Integer.parseInt(f.get(size)));
        }
        return sizes;
    }
}
