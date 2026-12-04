package com.n4monitor.poc.nl2sql;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

final class PocFiles {
    private PocFiles() { }

    static void writeJson(ObjectMapper json, Path path, Object data) throws IOException {
        write(path, json.writerWithDefaultPrettyPrinter().writeValueAsString(data) + "\n");
    }

    static void writeCsv(Path path, List<String> headers, List<? extends List<?>> rows) throws IOException {
        // Excel uses the BOM to recognize UTF-8 when opening CSV files directly.
        var csv = new StringBuilder("\uFEFF").append(csvRow(headers)).append('\n');
        rows.forEach(row -> csv.append(csvRow(row)).append('\n'));
        write(path, csv.toString());
    }

    private static String csvRow(Collection<?> row) {
        return row.stream().map(value -> value == null ? "" : value.toString())
                .map(value -> "\"" + value.replace("\"", "\"\"") + "\"")
                .collect(Collectors.joining(","));
    }

    private static void write(Path path, String text) throws IOException {
        Path temporary = Files.createTempFile(path.toAbsolutePath().getParent(), ".nl2sql-", ".tmp");
        try {
            Files.writeString(temporary, text, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
