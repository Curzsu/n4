package com.n4monitor.poc.nl2sql;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

final class Ontology {
    record Term(String id, String name, List<String> aliases, String definition, String scope) {
        String document() {
            return String.join(" ", name, String.join(" ", aliases), definition, scope);
        }
    }

    record Mapping(String id, String term, String table, String columns, String grain,
                   String semanticFilter, String aggregation) { }

    record Relation(String id, String source, String target, String kind, String condition, String description) { }

    record Constraint(String id, String target, String type, String scope, String severity, String description) { }

    final Map<String, Term> terms;
    final Map<String, Mapping> mappings;
    final Map<String, Relation> relations;
    final Map<String, Constraint> constraints;
    private final Map<String, List<Mapping>> byTerm;

    private Ontology(Map<String, Term> terms, Map<String, Mapping> mappings,
                     Map<String, Relation> relations, Map<String, Constraint> constraints) {
        this.terms = terms;
        this.mappings = mappings;
        this.relations = relations;
        this.constraints = constraints;
        this.byTerm = mappings.values().stream().collect(Collectors.groupingBy(Mapping::term));
    }

    static Ontology load(ObjectMapper json, Path path) throws IOException {
        JsonNode root = json.readTree(path.toFile());
        Map<String, Term> terms = new LinkedHashMap<>();
        section(root, "terms").forEach(node -> {
            String id = required(node, "id");
            List<String> aliases = StreamSupport.stream(node.path("aliases").spliterator(), false)
                    .map(JsonNode::asText).toList();
            terms.put(id, new Term(id, required(node, "name"), aliases,
                    required(node, "definition"), required(node, "scope")));
        });
        Map<String, Mapping> mappings = new LinkedHashMap<>();
        section(root, "mappings").forEach(node -> {
            String id = required(node, "id");
            String table = required(node, "table");
            if (!"n4_monitor".equals(required(node, "database_source")) || !DatabaseSchema.CORE_TABLES.contains(table)) {
                throw new IllegalArgumentException("Mapping outside the POC schema: " + id);
            }
            mappings.put(id, new Mapping(id, required(node, "term_id"), table, required(node, "column"),
                    required(node, "grain"), required(node, "semantic_filter"), required(node, "aggregation_semantics")));
        });
        Map<String, Relation> relations = new LinkedHashMap<>();
        section(root, "relations").forEach(node -> {
            String id = required(node, "id");
            relations.put(id, new Relation(id, required(node, "source"), required(node, "target"),
                    required(node, "relation_type"), required(node, "connection_condition"), required(node, "description")));
        });
        Map<String, Constraint> constraints = new LinkedHashMap<>();
        section(root, "constraints").forEach(node -> {
            String id = required(node, "id");
            constraints.put(id, new Constraint(id, required(node, "target"), required(node, "constraint_type"),
                    required(node, "scope"), required(node, "severity"), required(node, "description")));
        });
        return new Ontology(terms, mappings, relations, constraints);
    }

    List<Mapping> mappings(String term) {
        return byTerm.getOrDefault(term, List.of());
    }

    private static JsonNode section(JsonNode root, String key) {
        JsonNode value = root.path(key);
        if (!value.isArray() || value.isEmpty()) {
            throw new IllegalArgumentException("Missing ontology section: " + key);
        }
        return value;
    }

    private static String required(JsonNode node, String field) {
        String value = node.path(field).asText();
        if (value.isBlank()) {
            throw new IllegalArgumentException("Missing ontology field: " + field);
        }
        return value;
    }
}
