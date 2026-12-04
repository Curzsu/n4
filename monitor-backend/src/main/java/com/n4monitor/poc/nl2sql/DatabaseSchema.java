package com.n4monitor.poc.nl2sql;

import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class DatabaseSchema {
    static final Set<String> CORE_TABLES = Set.of("system_deployment", "device_template", "point_template",
            "device_deployment", "point_deployment", "alarm_rule_numeric", "alarm_rule_enum");

    record Column(String name, String type, boolean nullable, boolean primaryKey) { }

    record ForeignKey(String table, String column, String targetTable, String targetColumn) {
        boolean matches(JoinGraph.Edge edge) {
            return (table.equals(edge.leftTable()) && column.equals(edge.leftColumn())
                    && targetTable.equals(edge.rightTable()) && targetColumn.equals(edge.rightColumn()))
                    || (table.equals(edge.rightTable()) && column.equals(edge.rightColumn())
                    && targetTable.equals(edge.leftTable()) && targetColumn.equals(edge.leftColumn()));
        }
    }

    private final Map<String, List<Column>> tables;
    private final List<ForeignKey> foreignKeys;

    private DatabaseSchema(Map<String, List<Column>> tables, List<ForeignKey> foreignKeys) {
        this.tables = tables;
        this.foreignKeys = foreignKeys;
    }

    static DatabaseSchema load(DataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.setQueryTimeout(10);
        String catalog = jdbc.queryForObject("SELECT DATABASE()", String.class);
        if (!"n4_monitor".equals(catalog)) {
            throw new IllegalStateException("Expected the n4_monitor database");
        }

        Map<String, List<Column>> tables = new LinkedHashMap<>();
        jdbc.query("""
                SELECT c.TABLE_NAME, c.COLUMN_NAME, c.COLUMN_TYPE, c.IS_NULLABLE, k.COLUMN_NAME AS PRIMARY_COLUMN
                FROM INFORMATION_SCHEMA.TABLES t
                JOIN INFORMATION_SCHEMA.COLUMNS c ON c.TABLE_SCHEMA = t.TABLE_SCHEMA AND c.TABLE_NAME = t.TABLE_NAME
                LEFT JOIN INFORMATION_SCHEMA.KEY_COLUMN_USAGE k
                    ON k.TABLE_SCHEMA = c.TABLE_SCHEMA AND k.TABLE_NAME = c.TABLE_NAME
                    AND k.COLUMN_NAME = c.COLUMN_NAME AND k.CONSTRAINT_NAME = 'PRIMARY'
                WHERE t.TABLE_SCHEMA = DATABASE() AND t.TABLE_TYPE = 'BASE TABLE'
                ORDER BY c.TABLE_NAME, c.ORDINAL_POSITION
                """, result -> {
            String table = result.getString("TABLE_NAME");
            if (CORE_TABLES.contains(table)) {
                tables.computeIfAbsent(table, ignored -> new ArrayList<>()).add(new Column(
                        result.getString("COLUMN_NAME"), result.getString("COLUMN_TYPE"),
                        "YES".equals(result.getString("IS_NULLABLE")), result.getString("PRIMARY_COLUMN") != null));
            }
        });
        if (!tables.keySet().equals(CORE_TABLES)) {
            throw new IllegalStateException("One or more required n4_monitor tables are missing");
        }
        List<ForeignKey> foreignKeys = jdbc.query("""
                SELECT TABLE_NAME, COLUMN_NAME, REFERENCED_TABLE_NAME, REFERENCED_COLUMN_NAME
                FROM INFORMATION_SCHEMA.KEY_COLUMN_USAGE
                WHERE TABLE_SCHEMA = DATABASE() AND REFERENCED_TABLE_SCHEMA = DATABASE()
                ORDER BY TABLE_NAME, CONSTRAINT_NAME, ORDINAL_POSITION
                """, (result, row) -> new ForeignKey(result.getString(1), result.getString(2),
                result.getString(3), result.getString(4)));
        return new DatabaseSchema(tables, foreignKeys);
    }

    List<Column> columns(String table) {
        return tables.getOrDefault(table, List.of());
    }

    boolean hasColumn(String table, String column) {
        return columns(table).stream().anyMatch(candidate -> candidate.name().equals(column));
    }

    boolean foreignKey(JoinGraph.Edge edge) {
        return foreignKeys.stream().anyMatch(key -> key.matches(edge));
    }

    boolean primaryKey(String table, String column) {
        return columns(table).stream().anyMatch(candidate -> candidate.name().equals(column) && candidate.primaryKey());
    }
}
