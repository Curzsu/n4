package com.n4monitor.poc.nl2sql;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class PocContext {
    record Prepared(List<String> recalledTerms, List<String> seedTables, String baseline, String graph,
                    JoinGraph.Completion completion) { }

    private final Ontology ontology;
    private final DatabaseSchema schema;
    private final JoinGraph graph;
    private final ObjectMapper json;

    PocContext(Ontology ontology, DatabaseSchema schema, JoinGraph graph, ObjectMapper json) {
        this.ontology = ontology;
        this.schema = schema;
        this.graph = graph;
        this.json = json;
    }

    Prepared prepare(List<Ontology.Term> recalled) throws IOException {
        List<String> terms = recalled.stream().map(Ontology.Term::id).toList();
        List<Ontology.Mapping> mappings = terms.stream().flatMap(term -> ontology.mappings(term).stream()).toList();
        List<String> seeds = mappings.stream().map(Ontology.Mapping::table).distinct().toList();
        if (seeds.isEmpty()) {
            throw new IllegalArgumentException("No physical tables were recalled");
        }
        // An unmapped top-ranked term falls back to the first mapped term in retrieval order.
        String anchor = seeds.getFirst();
        Pattern excluded = excludedTables(seeds);
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("terms", recalled.stream().map(term -> Map.of("id", term.id(), "name", term.name(),
                "definition", redact(term.definition(), excluded), "scope", redact(term.scope(), excluded))).toList());
        context.put("mappings", mappings.stream().map(mapping -> Map.of(
                "id", mapping.id(), "term", mapping.term(), "table", mapping.table(), "columns", mapping.columns(),
                "grain", redact(mapping.grain(), excluded), "semantic_filter", redact(mapping.semanticFilter(), excluded),
                "aggregation", redact(mapping.aggregation(), excluded))).toList());
        context.put("schema", tableSchemas(seeds));
        context.put("constraints", constraints(terms, mappings, excluded));
        context.put("relations", visibleRelations(ontology, Set.copyOf(terms), excluded));
        String baseline = json.writeValueAsString(context);
        JoinGraph.Completion completion = graph.complete(anchor, seeds);
        String enhanced = baseline + "\n" + json.writeValueAsString(Map.of(
                "additional_schema", tableSchemas(completion.addedTables()),
                "join_conditions", completion.edges().stream().map(JoinGraph.Edge::condition).toList()));
        return new Prepared(terms, seeds, baseline, enhanced, completion);
    }

    static List<Ontology.Relation> visibleRelations(Ontology ontology, Set<String> recalled, Pattern excluded) {
        return ontology.relations.values().stream()
                .filter(relation -> recalled.contains(relation.source()) && recalled.contains(relation.target()))
                .filter(relation -> !excluded.matcher(relation.condition() + " " + relation.description()).find())
                .toList();
    }

    private List<Map<String, String>> constraints(List<String> terms, List<Ontology.Mapping> mappings, Pattern excluded) {
        Set<String> mappedIds = mappings.stream().map(Ontology.Mapping::id).collect(Collectors.toSet());
        return ontology.constraints.values().stream()
                .filter(constraint -> constraint.id().equals("con_soft_delete_exclusion")
                        || terms.contains(constraint.target()) || mappedIds.contains(constraint.target()))
                .map(constraint -> Map.of("id", constraint.id(), "type", constraint.type(),
                        "severity", constraint.severity(), "scope", redact(constraint.scope(), excluded),
                        "description", constraint.id().equals("con_soft_delete_exclusion")
                                ? "Exclude soft-deleted rows with is_deleted = 0 in every applicable table."
                                : redact(constraint.description(), excluded)))
                .toList();
    }

    private Map<String, List<DatabaseSchema.Column>> tableSchemas(List<String> tables) {
        Map<String, List<DatabaseSchema.Column>> selected = new LinkedHashMap<>();
        tables.forEach(table -> selected.put(table, schema.columns(table)));
        return selected;
    }

    static Pattern excludedTables(List<String> seeds) {
        String names = DatabaseSchema.CORE_TABLES.stream().filter(table -> !seeds.contains(table))
                .sorted().map(Pattern::quote).collect(Collectors.joining("|"));
        return Pattern.compile(names.isEmpty() ? "(?!)" : "(?i)\\b(?:" + names + ")\\b");
    }

    private static String redact(String text, Pattern excluded) {
        return excluded.matcher(text).replaceAll("[unavailable table]");
    }
}
