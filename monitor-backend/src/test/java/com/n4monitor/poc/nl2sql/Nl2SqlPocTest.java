package com.n4monitor.poc.nl2sql;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Nl2SqlPocTest {
    @Test
    void usesFiveSecondChatDelayAndAllowsAnExplicitOverride() {
        var defaults = new MockEnvironment();
        var configured = new MockEnvironment().withProperty("NL2SQL_CHAT_MIN_INTERVAL_MS", "7000");

        assertThat(Nl2SqlPoc.chatDelayMs(defaults, new String[]{"evaluate", "--confirmed"})).isEqualTo(5000L);
        assertThat(Nl2SqlPoc.chatDelayMs(configured, new String[]{"evaluate", "--confirmed", "3"})).isEqualTo(7000L);
        assertThat(Nl2SqlPoc.chatDelayMs(configured, new String[]{"evaluate", "--confirmed", "3", "8000"})).isEqualTo(8000L);
    }

    @Test
    void backsOffForFifteenThirtyAndSixtySecondsAfterRateLimits() {
        assertThat(List.of(OpenAiClient.retryDelaySeconds(429, 0, 0),
                OpenAiClient.retryDelaySeconds(429, 1, 0),
                OpenAiClient.retryDelaySeconds(429, 2, 0))).containsExactly(15L, 30L, 60L);
        assertThat(OpenAiClient.retryDelaySeconds(429, 0, 90)).isEqualTo(90L);
        assertThat(OpenAiClient.retryDelaySeconds(429, 3, 0)).isEqualTo(-1L);
        assertThat(OpenAiClient.retryDelaySeconds(503, 1, 0)).isEqualTo(3L);
        assertThat(OpenAiClient.retryDelaySeconds(503, 2, 0)).isEqualTo(-1L);
        assertThat(OpenAiClient.retryDelaySeconds(400, 0, 0)).isEqualTo(-1L);
    }

    @Test
    void writesUtf8BomBeforeCsvHeader(@TempDir Path directory) throws IOException {
        Path report = directory.resolve("report.csv");
        String question = "\u6d4b\u70b9";

        PocFiles.writeCsv(report, List.of("question"), List.of(List.of(question)));

        assertThat(Files.readString(report)).isEqualTo("\uFEFF\"question\"\n\"" + question + "\"\n");
    }

    @Test
    void extractsOneReadOnlyStatementFromFencedOutput() {
        assertThat(ReadOnlySql.extract("Result:\n```sql\n-- explanation\nWITH c AS (SELECT ';' AS value) SELECT value FROM c;\n```"))
                .isEqualTo("WITH c AS (SELECT ';' AS value) SELECT value FROM c");
    }

    @Test
    void rejectsWriteStatementsAndExecutableComments() {
        for (String sql : List.of("SELECT 1; DELETE FROM results", "SELECT 1 /*! INTO OUTFILE */",
                "WITH c AS (SELECT 1) UPDATE results SET id = 1", "SELECT 1 INTO OUTFILE 'output'")) {
            assertThatThrownBy(() -> ReadOnlySql.extract(sql)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void ignoresOrderingInsideSubqueriesForResultComparison() {
        assertThat(ReadOnlySql.ordered("SELECT * FROM (SELECT id FROM records ORDER BY id LIMIT 2) a")).isFalse();
        assertThat(ReadOnlySql.ordered("WITH c AS (SELECT id FROM records) SELECT id FROM c ORDER BY id")).isTrue();
    }

    @Test
    void comparesRowsWithDuplicatesAndWithoutColumnLabels() {
        var first = Arrays.asList(new BigDecimal("10.0"), null);
        var second = Arrays.asList(10L, null);
        assertThat(ReadOnlySql.sameRows(List.of(first, List.of("10"), first),
                List.of(second, second, List.of("10")), false)).isTrue();
        assertThat(ReadOnlySql.sameRows(List.of(first, List.of("10")), List.of(List.of("10"), second), true))
                .isFalse();
        assertThat(ReadOnlySql.sameRows(List.of(first, first), List.of(second), false)).isFalse();
    }

    @Test
    void completesTheShortestPathUsingLexicalEdgeOrder() {
        var first = new JoinGraph.Edge("rel_a", "start", "id", "left_bridge", "id", "=");
        var second = new JoinGraph.Edge("rel_b", "start", "id", "right_bridge", "id", "=");
        var third = new JoinGraph.Edge("rel_c", "left_bridge", "id", "end", "id", "=");
        var fourth = new JoinGraph.Edge("rel_d", "right_bridge", "id", "end", "id", "=");
        var graph = new JoinGraph(List.of("start", "left_bridge", "right_bridge", "end"),
                List.of(fourth, second, third, first));
        assertThat(graph.complete("start", List.of("start", "end")).edges()).containsExactly(first, third);
        assertThat(graph.complete("start", List.of("start", "end")).addedTables()).containsExactly("left_bridge");
    }

    @Test
    void baselineOnlyExposesRelationsWithBothTermsRecalled() throws IOException {
        Path path = Path.of("poc", "n4-mysql-ontology.json");
        if (!Files.isRegularFile(path)) {
            path = Path.of("..").resolve(path);
        }
        var ontology = Ontology.load(new ObjectMapper(), path);
        var visible = PocContext.visibleRelations(ontology, Set.of("term_deployed_device", "term_deployment_node"),
                PocContext.excludedTables(List.of("device_deployment", "system_deployment")));
        assertThat(visible).extracting(Ontology.Relation::id).containsExactly("rel_node_contains_device");
    }

    @Test
    void fusesLexicalAndVectorRanksAfterTokenizingHanBigrams() {
        assertThat(HybridSearch.tokenize("\u90e8\u7f72\u8282\u70b9 MQTT_TOPIC ID id"))
                .containsExactly("\u90e8\u7f72", "\u7f72\u8282", "\u8282\u70b9", "mqtt", "topic");
        var temperature = new Ontology.Term("temperature", "Temperature", List.of("sensor"), "Temperature reading", "point");
        var voltage = new Ontology.Term("voltage", "Voltage", List.of("modbus"), "Voltage reading", "point");
        var search = new HybridSearch(List.of(temperature, voltage), List.of(new double[]{0, 1}, new double[]{1, 0}),
                Set.of(temperature.id(), voltage.id()));
        assertThat(search.recall("voltage MODBUS", new double[]{1, 0}, 1)).containsExactly(voltage);
    }

    @Test
    void unmappedTermsHaveAnIndependentTwoTermBudget() {
        var terms = java.util.stream.IntStream.range(0, 8)
                .mapToObj(index -> new Ontology.Term("term_" + index, "Device count", List.of(), "Total", "Catalog"))
                .toList();
        var vectors = terms.stream().map(term -> new double[]{1, 0}).toList();
        var search = new HybridSearch(terms, vectors, Set.of("term_5", "term_6", "term_7"));

        assertThat(search.recall("Device count", new double[]{1, 0}, 3))
                .extracting(Ontology.Term::id).containsExactly("term_5", "term_6", "term_7", "term_0", "term_1");
    }

    @Test
    void retainsTopLexicalMatchBeyondTwoTimesTopKVectorRank() {
        var target = new Ontology.Term("term_node", "Deployment node", List.of("node"), "deployment node", "hierarchy");
        var alarm1 = new Ontology.Term("alarm_1", "Alarm policy", List.of(), "alarm alarm alarm alarm", "rules");
        var alarm2 = new Ontology.Term("alarm_2", "Alarm rule", List.of(), "alarm alarm alarm", "rules");
        var alarm3 = new Ontology.Term("alarm_3", "Alarm code", List.of(), "alarm", "rules extra padding words");
        var alarm4 = new Ontology.Term("alarm_4", "Alarm name", List.of(), "alarm", "rules extra words");
        var alarm5 = new Ontology.Term("alarm_5", "Alarm level", List.of(), "alarm alarm", "rules");
        var alarm6 = new Ontology.Term("alarm_6", "Alarm state", List.of(), "alarm", "rules extra padding filler words here");
        var terms = List.of(target, alarm1, alarm2, alarm3, alarm4, alarm5, alarm6);
        var vectors = List.of(
                new double[]{0.10, 0.995},
                new double[]{1.00, 0.00},
                new double[]{0.98, 0.20},
                new double[]{0.95, 0.31},
                new double[]{0.90, 0.43},
                new double[]{0.80, 0.60},
                new double[]{0.70, 0.71});
        var search = new HybridSearch(terms, vectors,
                terms.stream().map(Ontology.Term::id).collect(java.util.stream.Collectors.toSet()));

        assertThat(search.recall("deployment node alarm", new double[]{1, 0}, 3))
                .extracting(Ontology.Term::id)
                .contains("term_node");
    }

    @Test
    void recognizesQualifiedEquiJoinsAcrossAliasedAndUnaliasedTables() {
        String sql = """
                SELECT n.node_id FROM system_deployment AS n
                JOIN device_deployment ON device_deployment.nav_node_id = n.node_id
                JOIN point_deployment p ON p.device_deploy_id = device_deployment.device_deploy_id
                """;
        assertThat(PocEvaluation.joinEvidence(sql)).containsExactlyInAnyOrder(
                "device_deployment.nav_node_id=system_deployment.node_id",
                "device_deployment.device_deploy_id=point_deployment.device_deploy_id");
    }

    @Test
    void doesNotTreatProjectedOrOptionalEqualityAsAJoin() {
        assertThat(PocEvaluation.joinEvidence("""
                SELECT d.nav_node_id = n.node_id
                FROM system_deployment n CROSS JOIN device_deployment d
                WHERE d.nav_node_id = n.node_id OR 1 = 1
                """)).isEmpty();
    }

    @Test
    void rejectsUnauthorizedTablesSchemasAndFunctionsViaAst() {
        for (String sql : List.of(
                "SELECT * FROM sys_user",
                "SELECT node_id FROM system_deployment WHERE EXISTS (SELECT 1 FROM sys_permission)",
                "SELECT * FROM information_schema.tables",
                "SELECT SLEEP(5) FROM system_deployment",
                "SELECT BENCHMARK(100000, 1) FROM system_deployment",
                "SELECT node_id FROM system_deployment FOR UPDATE",
                "SELECT FROM WHERE")) {
            assertThatThrownBy(() -> ReadOnlySql.extractAndValidate(sql, DatabaseSchema.CORE_TABLES))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void allowsWhitelistedTablesCtesAndQualifiedCoreTables() {
        String cteSql = """
                WITH active_nodes AS (
                    SELECT node_id FROM system_deployment WHERE is_deleted = 0
                )
                SELECT node_id FROM ACTIVE_NODES
                """;
        assertThat(ReadOnlySql.extractAndValidate(cteSql, DatabaseSchema.CORE_TABLES))
                .contains("active_nodes");
        assertThat(ReadOnlySql.extractAndValidate(
                "SELECT n.node_id FROM `n4_monitor`.`system_deployment` n WHERE n.is_deleted = 0",
                DatabaseSchema.CORE_TABLES))
                .contains("system_deployment");
    }

    @Test
    void normalizesSqlIgnoringFormattingCommentsAndKeywordCaseWhilePreservingStringLiterals() {
        String first = "SELECT  n.node_id\nFROM system_deployment n -- inline note\nWHERE n.node_name = 'MVP_A1';";
        String second = "select n.node_id from system_deployment n where n.node_name = 'MVP_A1'";
        String differentLiteral = "select n.node_id from system_deployment n where n.node_name = 'mvp_a1'";

        assertThat(ReadOnlySql.normalizeSql(first)).isEqualTo(ReadOnlySql.normalizeSql(second));
        assertThat(ReadOnlySql.normalizeSql(first)).isNotEqualTo(ReadOnlySql.normalizeSql(differentLiteral));
    }

    @Test
    void repairsSqlAfterExplainFailureWithMultiTurnErrorFeedback() throws Exception {
        var capturedMessages = new java.util.ArrayList<List<java.util.Map<String, String>>>();
        var responses = new java.util.ArrayDeque<>(List.of(
                new OpenAiClient.Answer("SELECT t2.device_type FROM system_deployment t1 JOIN device_deployment t2 ON t2.nav_node_id = t1.node_id JOIN device_template t3 ON t3.device_tmpl_id = t2.device_tmpl_id", 100),
                new OpenAiClient.Answer("SELECT t3.device_type FROM system_deployment t1 JOIN device_deployment t2 ON t2.nav_node_id = t1.node_id JOIN device_template t3 ON t3.device_tmpl_id = t2.device_tmpl_id", 120)));
        var explainCalls = new java.util.concurrent.atomic.AtomicInteger();

        var attempt = Nl2SqlPoc.generateValidated("list types", "{}", DatabaseSchema.CORE_TABLES, 2,
                messages -> {
                    capturedMessages.add(List.copyOf(messages));
                    return responses.removeFirst();
                },
                sql -> {
                    if (explainCalls.incrementAndGet() == 1) {
                        throw new RuntimeException("Unknown column 't2.device_type' in 'field list'");
                    }
                });

        assertThat(attempt.error()).isNull();
        assertThat(attempt.sql()).contains("t3.device_type");
        assertThat(attempt.repairs()).isEqualTo(1);
        assertThat(attempt.circuitBroken()).isFalse();
        assertThat(attempt.tokens()).isEqualTo(220);
        assertThat(explainCalls.get()).isEqualTo(2);
        assertThat(capturedMessages).hasSize(2);
        assertThat(capturedMessages.get(1)).hasSize(4);
        assertThat(capturedMessages.get(1).get(3).get("content")).contains("Unknown column 't2.device_type'");
    }

    @Test
    void tripsCircuitBreakerImmediatelyWhenRepairRepeatsFailedNormalizedSql() throws Exception {
        var responses = new java.util.ArrayDeque<>(List.of(
                new OpenAiClient.Answer("SELECT t2.device_type FROM device_deployment t2", 80),
                new OpenAiClient.Answer("select   t2.device_type\nfrom device_deployment t2;", 90),
                new OpenAiClient.Answer("SELECT device_deploy_id FROM device_deployment", 100)));
        var modelCalls = new java.util.concurrent.atomic.AtomicInteger();
        var explainCalls = new java.util.concurrent.atomic.AtomicInteger();

        var attempt = Nl2SqlPoc.generateValidated("list types", "{}", DatabaseSchema.CORE_TABLES, 2,
                messages -> {
                    modelCalls.incrementAndGet();
                    return responses.removeFirst();
                },
                sql -> {
                    explainCalls.incrementAndGet();
                    throw new RuntimeException("Unknown column 't2.device_type' in 'field list'");
                });

        assertThat(attempt.error()).contains("Duplicate failed SQL");
        assertThat(attempt.circuitBroken()).isTrue();
        assertThat(attempt.repairs()).isEqualTo(1);
        assertThat(modelCalls.get()).isEqualTo(2);
        assertThat(explainCalls.get()).isEqualTo(1);
    }

    @Test
    void feedsAstWhitelistErrorBackToModelBeforeTouchingDatabase() throws Exception {
        var responses = new java.util.ArrayDeque<>(List.of(
                new OpenAiClient.Answer("SELECT * FROM sys_user", 50),
                new OpenAiClient.Answer("SELECT node_id FROM system_deployment WHERE is_deleted = 0", 60)));
        var explainCalls = new java.util.concurrent.atomic.AtomicInteger();

        var attempt = Nl2SqlPoc.generateValidated("list nodes", "{}", DatabaseSchema.CORE_TABLES, 2,
                messages -> responses.removeFirst(),
                sql -> explainCalls.incrementAndGet());

        assertThat(attempt.error()).isNull();
        assertThat(attempt.sql()).contains("system_deployment");
        assertThat(attempt.repairs()).isEqualTo(1);
        assertThat(attempt.circuitBroken()).isFalse();
        assertThat(explainCalls.get()).isEqualTo(1);
    }
}
