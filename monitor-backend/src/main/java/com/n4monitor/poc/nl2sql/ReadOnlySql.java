package com.n4monitor.poc.nl2sql;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.GroupByElement;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

final class ReadOnlySql {
    static final int MAX_ROWS = 200;

    private static final String ALLOWED_SCHEMA = "n4_monitor";
    private static final Pattern FENCE = Pattern.compile("(?is)```(?:sql|mysql)?[ \\t]*\\R(.*?)```");
    private static final Pattern QUERY_LINE = Pattern.compile("(?im)^\\h*(?:SELECT|WITH)\\b");
    private static final Pattern TOKEN = Pattern.compile(
            "(?s)\\s+|/\\*.*?\\*/|(?:--(?=\\s|$)|#)[^\\r\\n]*|"
                    + "'(?:''|[^'\\\\]|\\\\.)*'|\"(?:\"\"|[^\"\\\\]|\\\\.)*\"|`(?:``|[^`])*`|"
                    + "[\\p{L}\\p{N}_$]+|.");
    private static final Set<String> FORBIDDEN_PREFIX = Set.of("ALTER", "ANALYZE", "CALL", "CREATE", "DELETE", "DO",
            "DROP", "EXECUTE", "GRANT", "HANDLER", "INSERT", "INTO", "LOAD", "LOCK", "OPTIMIZE", "RENAME",
            "REPAIR", "REPLACE", "REVOKE", "SET", "TRUNCATE", "UNLOCK", "UPDATE");
    private static final Set<String> FORBIDDEN_FUNCTIONS = Set.of("SLEEP", "BENCHMARK", "LOAD_FILE",
            "GET_LOCK", "RELEASE_LOCK", "RELEASE_ALL_LOCKS", "IS_FREE_LOCK", "IS_USED_LOCK",
            "SYS_EXEC", "SYS_EVAL");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final DataSource dataSource;

    ReadOnlySql(DataSource dataSource) {
        this.dataSource = dataSource;
        jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(10);
        jdbc.setMaxRows(MAX_ROWS);
        var manager = new DataSourceTransactionManager(dataSource) {
            @Override
            protected void prepareTransactionalConnection(Connection connection, TransactionDefinition definition)
                    throws SQLException {
                // Connector/J rejects SET after the JDBC connection is marked read-only.
                try (var statement = connection.createStatement()) {
                    statement.executeUpdate("SET TRANSACTION READ ONLY");
                }
            }
        };
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    <T> T snapshot(Supplier<T> operation) {
        return transaction.execute(status -> operation.get());
    }

    void explain(String sql) {
        String statement = extractAndValidate(sql, DatabaseSchema.CORE_TABLES);
        if (TransactionSynchronizationManager.hasResource(dataSource)) {
            runExplain(statement);
        } else {
            snapshot(() -> {
                runExplain(statement);
                return null;
            });
        }
    }

    List<List<Object>> query(String sql) {
        String statement = extractAndValidate(sql, DatabaseSchema.CORE_TABLES);
        return TransactionSynchronizationManager.hasResource(dataSource)
                ? fetch(statement) : snapshot(() -> fetch(statement));
    }

    private void runExplain(String statement) {
        jdbc.query("EXPLAIN " + statement, prepared -> { }, (ResultSetExtractor<Void>) result -> {
            while (result.next()) {
                // Drain execution plan rows so MySQL completes full query validation.
            }
            return null;
        });
    }

    private List<List<Object>> fetch(String statement) {
        return jdbc.query(statement, prepared -> { }, (ResultSetExtractor<List<List<Object>>>) result -> {
            ResultSetMetaData meta = result.getMetaData();
            List<List<Object>> rows = new ArrayList<>();
            while (result.next()) {
                List<Object> row = new ArrayList<>();
                for (int column = 1; column <= meta.getColumnCount(); column++) {
                    row.add(result.getObject(column));
                }
                rows.add(row);
            }
            return rows;
        });
    }

    static String extract(String output) {
        return extractAndValidate(output, null);
    }

    static String extractAndValidate(String output, Set<String> allowedTables) {
        if (output == null || output.isBlank()) {
            throw new IllegalArgumentException("Expected a non-empty SQL query");
        }
        var fence = FENCE.matcher(output);
        if (fence.find()) {
            String sql = fence.group(1);
            if (fence.find()) {
                throw new IllegalArgumentException("Expected exactly one SQL block");
            }
            output = sql;
        }
        output = removeComments(output).strip();
        var start = QUERY_LINE.matcher(output);
        if (!start.lookingAt()) {
            if (!start.find() || tokens(output.substring(0, start.start())).stream().anyMatch(ReadOnlySql::forbiddenPrefix)) {
                throw new IllegalArgumentException("Expected a statement beginning with SELECT or WITH");
            }
            output = output.substring(start.start());
        }
        String sql = output.strip();
        List<String> tokens = tokens(sql);
        if (tokens.isEmpty()) {
            throw new IllegalArgumentException("Expected a non-empty SQL query");
        }
        if (tokens.getLast().equals(";")) {
            tokens.removeLast();
            sql = sql.substring(0, sql.length() - 1).stripTrailing();
        }
        if (tokens.stream().anyMatch(token -> token.equals(";"))) {
            throw new IllegalArgumentException("Multiple SQL statements are not allowed");
        }
        if (tokens.stream().anyMatch(token -> token.equals("@"))) {
            throw new IllegalArgumentException("SQL user variables are not allowed");
        }
        if (topLevelKeyword(tokens, "INTO", "OUTFILE")
                || topLevelKeyword(tokens, "INTO", "DUMPFILE")
                || topLevelKeyword(tokens, "FOR", "UPDATE")
                || topLevelKeyword(tokens, "FOR", "SHARE")
                || topLevelKeyword(tokens, "LOCK", "IN")) {
            throw new IllegalArgumentException("SQL contains a forbidden locking or file export clause");
        }
        if (!topLevelKeyword(tokens, "SELECT", null)) {
            throw new IllegalArgumentException("Expected a top-level SELECT");
        }
        validateAst(sql, allowedTables);
        return sql;
    }

    static String normalizeSql(String sql) {
        if (sql == null || sql.isBlank()) {
            return "";
        }
        var fence = FENCE.matcher(sql);
        String candidate = fence.find() ? fence.group(1) : sql;
        List<String> normalized = new ArrayList<>();
        var matcher = TOKEN.matcher(candidate);
        while (matcher.find()) {
            String token = matcher.group();
            if (token.isBlank() || token.startsWith("/*") || token.startsWith("--") || token.startsWith("#")) {
                continue;
            }
            if (token.startsWith("'") || token.startsWith("\"")) {
                normalized.add(token);
            } else {
                normalized.add(token.toLowerCase(Locale.ROOT));
            }
        }
        while (!normalized.isEmpty() && normalized.getLast().equals(";")) {
            normalized.removeLast();
        }
        return String.join(" ", normalized);
    }

    private static void validateAst(String sql, Set<String> allowedTables) {
        Statement statement;
        try {
            statement = CCJSqlParserUtil.parse(sql);
        } catch (JSQLParserException failure) {
            throw new IllegalArgumentException("Invalid SQL syntax: " + parserMessage(failure), failure);
        }
        if (!(statement instanceof Select select)) {
            throw new IllegalArgumentException("Only SELECT statements are allowed, found "
                    + statement.getClass().getSimpleName());
        }
        new AstValidator(allowedTables).validate(select);
    }

    private static String parserMessage(JSQLParserException failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        if (message == null || message.isBlank()) {
            return "Unable to parse SQL statement";
        }
        String firstLine = message.strip().split("\\R", 2)[0].strip();
        return firstLine.length() > 240 ? firstLine.substring(0, 240) : firstLine;
    }

    private static boolean forbiddenPrefix(String token) {
        return token.equals(";") || token.equals("@") || FORBIDDEN_PREFIX.contains(token.toUpperCase(Locale.ROOT));
    }

    private static String removeComments(String sql) {
        StringBuilder cleaned = new StringBuilder();
        var matcher = TOKEN.matcher(sql);
        while (matcher.find()) {
            String token = matcher.group();
            if (token.startsWith("/*!") || token.startsWith("/*+")
                    || (token.equals("/") && matcher.end() < sql.length() && sql.charAt(matcher.end()) == '*')) {
                throw new IllegalArgumentException("Executable or incomplete SQL comment");
            }
            if (token.startsWith("/*") || token.startsWith("--") || token.startsWith("#")) {
                cleaned.append(' ');
            } else {
                cleaned.append(token);
            }
        }
        return cleaned.toString();
    }

    static List<String> tokens(String sql) {
        return new ArrayList<>(TOKEN.matcher(sql).results().map(match -> match.group())
                .filter(token -> !token.isBlank()).toList());
    }

    static boolean ordered(String sql) {
        return topLevelKeyword(tokens(sql), "ORDER", "BY");
    }

    private static boolean topLevelKeyword(List<String> tokens, String first, String second) {
        int depth = 0;
        for (int index = 0; index < tokens.size(); index++) {
            String token = tokens.get(index);
            if (token.equals("(")) {
                depth++;
            } else if (token.equals(")")) {
                depth--;
            } else if (depth == 0 && token.equalsIgnoreCase(first)
                    && (second == null || index + 1 < tokens.size() && tokens.get(index + 1).equalsIgnoreCase(second))) {
                return true;
            }
        }
        return false;
    }

    static boolean sameRows(List<? extends List<?>> left, List<? extends List<?>> right, boolean ordered) {
        var leftRows = left.stream().map(ReadOnlySql::normalize).toList();
        var rightRows = right.stream().map(ReadOnlySql::normalize).toList();
        return ordered ? leftRows.equals(rightRows) : frequencies(leftRows).equals(frequencies(rightRows));
    }

    private static List<Object> normalize(List<?> row) {
        return row.stream().map(value -> switch (value) {
            case BigDecimal decimal -> decimal.stripTrailingZeros();
            case Number number -> new BigDecimal(number.toString()).stripTrailingZeros();
            case java.sql.Date date -> date.toLocalDate().toString();
            case java.sql.Time time -> time.toLocalTime().toString();
            case java.sql.Timestamp timestamp -> timestamp.toLocalDateTime().toString();
            case java.time.temporal.TemporalAccessor temporal -> temporal.toString();
            case byte[] bytes -> new BinaryValue(Base64.getEncoder().encodeToString(bytes));
            case null -> NullValue.INSTANCE;
            default -> value;
        }).toList();
    }

    private static HashMap<List<Object>, Integer> frequencies(List<List<Object>> rows) {
        var counts = new HashMap<List<Object>, Integer>();
        rows.forEach(row -> counts.merge(row, 1, Integer::sum));
        return counts;
    }

    private static final class AstValidator extends TablesNamesFinder {
        private final Set<String> allowedTables;
        private final Set<String> cteNames = new HashSet<>();

        AstValidator(Set<String> allowedTables) {
            this.allowedTables = allowedTables;
        }

        void validate(Select select) {
            getTables((Statement) select);
        }

        @Override
        public void visit(WithItem withItem) {
            if (withItem.getAlias() != null && withItem.getAlias().getName() != null) {
                cteNames.add(unquoteLower(withItem.getAlias().getName()));
            }
            super.visit(withItem);
        }

        @Override
        public void visit(PlainSelect plainSelect) {
            if (plainSelect.getIntoTables() != null && !plainSelect.getIntoTables().isEmpty()) {
                throw new IllegalArgumentException("SELECT INTO is not allowed");
            }
            if (plainSelect.getIntoTempTable() != null) {
                throw new IllegalArgumentException("SELECT INTO temporary table is not allowed");
            }
            if (plainSelect.getForMode() != null || plainSelect.getForUpdateTable() != null
                    || plainSelect.getForXmlPath() != null || plainSelect.isSkipLocked()) {
                throw new IllegalArgumentException("Locking or export clauses are not allowed");
            }
            super.visit(plainSelect);
            if (plainSelect.getHaving() != null) {
                plainSelect.getHaving().accept(this);
            }
            GroupByElement groupBy = plainSelect.getGroupBy();
            if (groupBy != null && groupBy.getGroupByExpressionList() != null) {
                groupBy.getGroupByExpressionList().accept(this);
            }
            if (plainSelect.getOrderByElements() != null) {
                for (OrderByElement element : plainSelect.getOrderByElements()) {
                    if (element.getExpression() != null) {
                        element.getExpression().accept(this);
                    }
                }
            }
        }

        @Override
        public void visit(Table table) {
            if (table.getDatabase() != null && table.getDatabase().getDatabaseName() != null
                    && !table.getDatabase().getDatabaseName().isBlank()) {
                throw new IllegalArgumentException("Database catalog qualifier is not allowed: "
                        + table.getDatabase().getDatabaseName());
            }
            String rawSchema = table.getSchemaName();
            String schema = rawSchema == null || rawSchema.isBlank() ? null : unquoteLower(rawSchema);
            String name = table.getName() == null ? "" : unquoteLower(table.getName());
            if (schema == null && cteNames.contains(name)) {
                return;
            }
            if (schema != null && !ALLOWED_SCHEMA.equals(schema)) {
                throw new IllegalArgumentException("Schema is not allowed: " + schema);
            }
            if (allowedTables != null && !allowedTables.contains(name)) {
                throw new IllegalArgumentException("Table is not allowed: " + name);
            }
            super.visit(table);
        }

        @Override
        public void visit(Function function) {
            String name = function.getName();
            if (name != null) {
                String normalized = unquoteLower(name).toUpperCase(Locale.ROOT);
                if (FORBIDDEN_FUNCTIONS.contains(normalized)) {
                    throw new IllegalArgumentException("Forbidden SQL function: " + normalized);
                }
            }
            super.visit(function);
        }

        private static String unquoteLower(String identifier) {
            String trimmed = identifier.strip();
            if (trimmed.length() >= 2
                    && ((trimmed.startsWith("`") && trimmed.endsWith("`"))
                    || (trimmed.startsWith("\"") && trimmed.endsWith("\"")))) {
                trimmed = trimmed.substring(1, trimmed.length() - 1);
            }
            return trimmed.toLowerCase(Locale.ROOT);
        }
    }

    private enum NullValue { INSTANCE }

    private record BinaryValue(String base64) { }
}
