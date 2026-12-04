package com.n4monitor.poc.nl2sql;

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
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

final class ReadOnlySql {
    static final int MAX_ROWS = 200;

    private static final Pattern FENCE = Pattern.compile("(?is)```(?:sql|mysql)?[ \\t]*\\R(.*?)```");
    private static final Pattern QUERY_LINE = Pattern.compile("(?im)^\\h*(?:SELECT|WITH)\\b");
    private static final Pattern TOKEN = Pattern.compile(
            "(?s)\\s+|/\\*.*?\\*/|(?:--(?=\\s)|#)[^\\r\\n]*|"
                    + "'(?:''|[^'\\\\]|\\\\.)*'|\"(?:\"\"|[^\"\\\\]|\\\\.)*\"|`(?:``|[^`])*`|"
                    + "[\\p{L}\\p{N}_$]+|.");
    private static final Set<String> FORBIDDEN = Set.of("ALTER", "ANALYZE", "CALL", "CREATE", "DELETE", "DO",
            "DROP", "EXECUTE", "GRANT", "HANDLER", "INSERT", "INTO", "LOAD", "LOCK", "OPTIMIZE", "RENAME",
            "REPAIR", "REPLACE", "REVOKE", "SET", "TRUNCATE", "UNLOCK", "UPDATE", "GET_LOCK", "RELEASE_LOCK",
            "RELEASE_ALL_LOCKS", "LOAD_FILE");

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

    List<List<Object>> query(String sql) {
        String statement = extract(sql);
        return TransactionSynchronizationManager.hasResource(dataSource)
                ? fetch(statement) : snapshot(() -> fetch(statement));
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
            if (!start.find() || tokens(output.substring(0, start.start())).stream().anyMatch(ReadOnlySql::forbidden)) {
                throw new IllegalArgumentException("Expected a statement beginning with SELECT or WITH");
            }
            output = output.substring(start.start());
        }
        String sql = output.strip();
        List<String> tokens = tokens(sql);
        if (tokens.getLast().equals(";")) {
            tokens.removeLast();
            sql = sql.substring(0, sql.length() - 1).stripTrailing();
        }
        if (tokens.stream().anyMatch(ReadOnlySql::forbidden) || topLevelKeyword(tokens, "FOR", "SHARE")) {
            throw new IllegalArgumentException("SQL contains a forbidden statement or clause");
        }
        if (!topLevelKeyword(tokens, "SELECT", null)) {
            throw new IllegalArgumentException("Expected a top-level SELECT");
        }
        return sql;
    }

    private static boolean forbidden(String token) {
        return token.equals(";") || token.equals("@") || FORBIDDEN.contains(token.toUpperCase(Locale.ROOT));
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

    private enum NullValue { INSTANCE }

    private record BinaryValue(String base64) { }
}
