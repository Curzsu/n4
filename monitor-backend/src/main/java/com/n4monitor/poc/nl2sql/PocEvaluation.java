package com.n4monitor.poc.nl2sql;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

final class PocEvaluation {
    private static final List<String> HEADERS = List.of("question_id", "question", "category", "retrieved_terms",
            "seed_tables", "baseline_tables", "graph_path", "graph_added_tables", "baseline_sql", "graph_sql",
            "baseline_correct", "graph_correct", "baseline_error", "graph_error", "baseline_latency_ms",
            "graph_latency_ms", "baseline_tokens", "graph_tokens", "baseline_repairs", "graph_repairs",
            "baseline_circuit_broken", "graph_circuit_broken", "baseline_path_correct", "graph_path_correct",
            "missing_bridge_tables", "review_required");
    private static final String IDENTIFIER = "[a-z_][a-z_0-9]*";
    private static final String TABLES = String.join("|", new TreeSet<>(DatabaseSchema.CORE_TABLES));
    private static final String CLAUSES = "as|on|where|inner|left|right|outer|cross|join|using|full|group|order|"
            + "having|limit|union|straight_join";
    private static final Pattern TABLE = Pattern.compile("\\b(?:from|join) (" + TABLES + ")"
            + "(?: (?:as )?((?!(?:" + CLAUSES + ")\\b)" + IDENTIFIER + "))?\\b");
    private static final Pattern EQUALITY = Pattern.compile("\\b(" + IDENTIFIER + ") \\. (" + IDENTIFIER
            + ") = (" + IDENTIFIER + ") \\. (" + IDENTIFIER + ")\\b");
    private static final Pattern JOIN_PREDICATES = Pattern.compile("\\b(?:on|where) (.*?)(?=\\b(?:(?:inner|left|right|"
            + "cross|full)(?: outer)? join|join|where|group by|order by|limit|having)\\b|$)");

    record Question(@JsonProperty("question_id") String id, String category, String question,
                    @JsonProperty("required_joins") List<String> requiredJoins,
                    @JsonProperty("ground_truth_sql") String groundTruthSql) { }

    private record Comparison(List<List<Object>> expected, Nl2SqlPoc.Attempt baseline, Nl2SqlPoc.Attempt graph) { }

    private PocEvaluation() { }

    static void validate(ObjectMapper json, Path path, ReadOnlySql sql, List<JoinGraph.Review> review) throws IOException {
        var questions = load(json, path, review);
        int errors = 0;
        for (Question question : questions) {
            try {
                sql.explain(question.groundTruthSql());
                var rows = expected(question, sql);
                System.out.printf("%s: %d rows%n", question.id(), rows.size());
            } catch (RuntimeException error) {
                errors++;
                System.err.printf("%s: %s%n", question.id(), Nl2SqlPoc.error(error));
            }
        }
        if (errors > 0) {
            throw new IllegalStateException(errors + " ground truth queries failed");
        }
        System.out.printf("Validated %d ground truth queries.%n", questions.size());
    }

    static void evaluate(ObjectMapper json, Path path, ReadOnlySql sql, int topK, OpenAiClient model,
                         HybridSearch search, PocContext context, List<JoinGraph.Review> review)
            throws IOException, InterruptedException {
        var questions = load(json, path, review);
        var baselineMetrics = new Metrics();
        var graphMetrics = new Metrics();
        List<Map<String, Object>> cases = new ArrayList<>();
        for (Question question : questions) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("question_id", question.id());
            row.put("question", question.question());
            row.put("category", question.category());
            PocContext.Prepared prepared = null;
            List<List<Object>> expected = null;
            Nl2SqlPoc.Attempt baseline;
            Nl2SqlPoc.Attempt graph;
            try {
                prepared = Nl2SqlPoc.prepare(question.question(), topK, model, search, context);
                var baselineSql = Nl2SqlPoc.generateValidated(question.question(), prepared.baseline(), model, sql);
                var graphSql = Nl2SqlPoc.generateValidated(question.question(), prepared.graph(), model, sql);
                var comparison = sql.snapshot(() -> new Comparison(expected(question, sql),
                        Nl2SqlPoc.execute(baselineSql, sql), Nl2SqlPoc.execute(graphSql, sql)));
                expected = comparison.expected();
                baseline = comparison.baseline();
                graph = comparison.graph();
            } catch (IOException | RuntimeException error) {
                baseline = graph = new Nl2SqlPoc.Attempt(null, null, Nl2SqlPoc.error(error), null, null);
            }

            List<String> terms = prepared == null ? List.of() : prepared.recalledTerms();
            List<String> seeds = prepared == null ? List.of() : prepared.seedTables();
            List<JoinGraph.Route> pathRoutes = prepared == null ? List.of() : prepared.completion().routes();
            List<String> additions = prepared == null ? List.of() : prepared.completion().addedTables();

            row.put("retrieved_terms", terms);
            row.put("seed_tables", seeds);
            row.put("baseline_tables", seeds);
            row.put("graph_path", pathRoutes);
            row.put("graph_added_tables", additions);
            Set<String> missingBridges = prepared == null ? Set.of() : missingBridges(question, seeds);
            row.put("missing_bridge_tables", missingBridges);
            baselineMetrics.bridges(missingBridges, List.of());
            graphMetrics.bridges(missingBridges, additions);

            boolean baselineCorrect = record(row, question, "baseline", baseline, expected, baselineMetrics);
            boolean graphCorrect = record(row, question, "graph", graph, expected, graphMetrics);
            row.put("review_required", !baselineCorrect || !graphCorrect
                    || Boolean.FALSE.equals(row.get("baseline_path_correct"))
                    || Boolean.FALSE.equals(row.get("graph_path_correct")));
            cases.add(row);
            System.out.printf("%s: baseline=%s graph=%s%n", question.id(), baselineCorrect, graphCorrect);
        }

        var summary = Map.of("baseline", baselineMetrics.summary(), "graph", graphMetrics.summary());
        PocFiles.writeJson(json, path.resolve("eval-report.json"), Map.of("top_k", topK, "summary", summary, "cases", cases));
        List<List<Object>> csv = new ArrayList<>();
        for (Map<String, Object> row : cases) {
            List<Object> fields = new ArrayList<>();
            for (String header : HEADERS) {
                Object value = row.get(header);
                fields.add(value instanceof Iterable<?> ? json.writeValueAsString(value) : value);
            }
            csv.add(fields);
        }
        PocFiles.writeCsv(path.resolve("eval-report.csv"), HEADERS, csv);
        System.out.println(json.writerWithDefaultPrettyPrinter().writeValueAsString(summary));
    }

    private static boolean record(Map<String, Object> row, Question question, String mode, Nl2SqlPoc.Attempt result,
                                  List<List<Object>> expected, Metrics metrics) {
        String error = result.error();
        boolean capped = result.rows() != null && result.rows().size() >= ReadOnlySql.MAX_ROWS;
        boolean ordered = ReadOnlySql.ordered(question.groundTruthSql());
        boolean correct = result.rows() != null && !capped && expected != null
                && ReadOnlySql.sameRows(expected, result.rows(), ordered);
        if (capped) {
            error = "Result reached the comparison row cap";
        } else if (result.rows() != null && !correct) {
            error = "Result differs from ground truth";
        }

        Boolean pathCorrect = question.category().equals("multi_hop")
                ? result.rows() != null && joinEvidence(result.sql()).containsAll(keys(question.requiredJoins())) : null;
        row.put(mode + "_sql", result.sql());
        row.put(mode + "_correct", correct);
        row.put(mode + "_error", error);
        row.put(mode + "_latency_ms", result.latencyMs());
        row.put(mode + "_tokens", result.tokens());
        row.put(mode + "_repairs", result.repairs());
        row.put(mode + "_circuit_broken", result.circuitBroken());
        row.put(mode + "_path_correct", pathCorrect);
        metrics.record(result, correct, pathCorrect);
        return correct;
    }

    private static List<Question> load(ObjectMapper json, Path path, List<JoinGraph.Review> review) throws IOException {
        List<Question> questions = json.readValue(path.resolve("eval-dataset.json").toFile(), new TypeReference<>() { });
        Set<String> seen = new HashSet<>();
        Set<String> known = keys(review.stream().filter(row -> row.status().equals("candidate"))
                .map(JoinGraph.Review::join).toList());
        for (Question question : questions) {
            if (!seen.add(question.id()) || question.question().isBlank()) {
                throw new IllegalArgumentException("Missing question text or duplicate ID: " + question.id());
            }
            Set<String> expectedJoins = keys(question.requiredJoins());
            String gold = ReadOnlySql.extractAndValidate(question.groundTruthSql(), DatabaseSchema.CORE_TABLES);
            if (!gold.toUpperCase(Locale.ROOT).startsWith("SELECT") || !known.containsAll(expectedJoins)
                    || !joinEvidence(gold).containsAll(expectedJoins)) {
                throw new IllegalArgumentException("Invalid ground truth or graph join annotations: " + question.id());
            }
        }
        return questions;
    }

    private static List<List<Object>> expected(Question question, ReadOnlySql sql) {
        List<List<Object>> rows = sql.query(question.groundTruthSql());
        if (rows.size() >= ReadOnlySql.MAX_ROWS) {
            throw new IllegalArgumentException("Ground truth reached the comparison row cap");
        }
        return rows;
    }

    private static Set<String> missingBridges(Question question, List<String> seeds) {
        Map<String, Set<String>> neighbors = new HashMap<>();
        for (String condition : question.requiredJoins()) {
            String[] pair = condition.split("=");
            String left = pair[0].split("\\.")[0];
            String right = pair[1].split("\\.")[0];
            neighbors.computeIfAbsent(left, ignored -> new HashSet<>()).add(right);
            neighbors.computeIfAbsent(right, ignored -> new HashSet<>()).add(left);
        }
        var missing = new TreeSet<String>();
        neighbors.forEach((table, adjacent) -> {
            if (adjacent.size() > 1 && !seeds.contains(table)) {
                missing.add(table);
            }
        });
        return missing;
    }

    static Set<String> joinEvidence(String sql) {
        // Join-path scoring is separate from the result comparison and does not parse SQL semantics.
        List<String> tokens = ReadOnlySql.tokens(sql);
        if (tokens.stream().filter(token -> token.equalsIgnoreCase("SELECT")).count() != 1) {
            return Set.of();
        }
        String normalized = String.join(" ", tokens.stream().map(token -> {
            if (token.startsWith("'") || token.startsWith("\"")) {
                return "?";
            }
            return token.replace("`", "").toLowerCase(Locale.ROOT);
        }).toList());
        Map<String, String> aliases = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        var tables = TABLE.matcher(normalized);
        while (tables.find()) {
            String table = tables.group(1);
            String alias = tables.group(2);
            aliases.put(table, table);
            if (alias != null) {
                String previous = aliases.putIfAbsent(alias, table);
                if (previous != null && !previous.equals(table)) {
                    ambiguous.add(alias);
                }
            }
        }
        ambiguous.forEach(aliases::remove);
        Set<String> edges = new HashSet<>();
        var predicates = JOIN_PREDICATES.matcher(normalized);
        while (predicates.find()) {
            String clause = predicates.group(1).strip();
            if (clause.contains(" or ")) {
                continue;
            }
            for (String conjunct : clause.split("\\band\\b")) {
                var equality = EQUALITY.matcher(conjunct.replaceAll("^[\\s(]+|[\\s)]+$", ""));
                if (equality.matches()) {
                    String left = aliases.get(equality.group(1));
                    String right = aliases.get(equality.group(3));
                    if (left != null && right != null && !left.equals(right)) {
                        edges.add(key(left + "." + equality.group(2), right + "." + equality.group(4)));
                    }
                }
            }
        }
        return edges;
    }

    private static Set<String> keys(List<String> predicates) {
        Set<String> keys = new HashSet<>();
        for (String predicate : predicates) {
            String[] pair = predicate.split("=");
            if (pair.length != 2) {
                throw new IllegalArgumentException("Expected an annotated equality join");
            }
            keys.add(key(pair[0].strip(), pair[1].strip()));
        }
        return keys;
    }

    private static String key(String left, String right) {
        return left.compareTo(right) < 0 ? left + "=" + right : right + "=" + left;
    }

    private static final class Metrics {
        private int count;
        private int generated;
        private int executed;
        private int correct;
        private int multiHop;
        private int correctPath;
        private int bridges;
        private int recovered;
        private int timed;
        private int tokenCases;
        private long latency;
        private long tokens;
        private int repairTriggered;
        private int repairRecoveredExecution;
        private int repairRecoveredCorrect;
        private int totalRepairs;
        private int circuitBreakerTrips;

        void record(Nl2SqlPoc.Attempt attempt, boolean equivalent, Boolean pathCorrect) {
            count++;
            generated += attempt.sql() == null ? 0 : 1;
            executed += attempt.rows() == null ? 0 : 1;
            correct += equivalent ? 1 : 0;
            if (pathCorrect != null) {
                multiHop++;
                correctPath += pathCorrect ? 1 : 0;
            }
            if (attempt.latencyMs() != null) {
                timed++;
                latency += attempt.latencyMs();
            }
            if (attempt.tokens() != null) {
                tokenCases++;
                tokens += attempt.tokens();
            }
            if (attempt.repairs() > 0) {
                repairTriggered++;
                totalRepairs += attempt.repairs();
                if (attempt.rows() != null) {
                    repairRecoveredExecution++;
                }
                if (equivalent) {
                    repairRecoveredCorrect++;
                }
            }
            if (attempt.circuitBroken()) {
                circuitBreakerTrips++;
            }
        }

        void bridges(Set<String> required, List<String> added) {
            bridges += required.size();
            recovered += (int) required.stream().filter(added::contains).count();
        }

        Map<String, Object> summary() {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("questions", count);
            values.put("generation_success_rate", ratio(generated, count));
            values.put("execution_success_rate", ratio(executed, count));
            values.put("result_accuracy", ratio(correct, count));
            values.put("multi_hop_cases", multiHop);
            values.put("multi_hop_join_path_accuracy", ratio(correctPath, multiHop));
            values.put("required_missing_bridges", bridges);
            values.put("bridge_completion_rate", ratio(recovered, bridges));
            values.put("mean_latency_ms", ratio(latency, timed));
            values.put("timed_cases", timed);
            values.put("total_chat_tokens", tokenCases == 0 ? null : tokens);
            values.put("token_reported_cases", tokenCases);
            values.put("repair_triggered_cases", repairTriggered);
            values.put("repair_recovered_execution_cases", repairRecoveredExecution);
            values.put("repair_recovered_correct_cases", repairRecoveredCorrect);
            values.put("total_repairs", totalRepairs);
            values.put("circuit_breaker_trips", circuitBreakerTrips);
            return values;
        }

        private static Double ratio(long value, int denominator) {
            return denominator == 0 ? null : (double) value / denominator;
        }
    }
}
