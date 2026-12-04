package com.n4monitor.poc.nl2sql;

import org.jgrapht.alg.shortestpath.DijkstraShortestPath;
import org.jgrapht.graph.WeightedMultigraph;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class JoinGraph {
    private static final Pattern REFERENCE = Pattern.compile(
            "\\b([a-z_][a-z_0-9]*)\\.([a-z_][a-z_0-9]*)\\s+(?:references|=)\\s+"
                    + "([a-z_][a-z_0-9]*)\\.([a-z_][a-z_0-9]*)\\b");
    private static final Comparator<Edge> EDGE_ORDER =
            Comparator.comparing(Edge::relationId).thenComparing(Edge::condition);

    record Edge(String relationId, String leftTable, String leftColumn, String rightTable,
                String rightColumn, String operator) {
        String condition() {
            return leftTable + "." + leftColumn + operator + rightTable + "." + rightColumn;
        }

        String other(String table) {
            return leftTable.equals(table) ? rightTable : leftTable;
        }
    }

    record Review(String relationId, String sourceTerm, String targetTerm, String condition, String status,
                  String join, String verification) { }

    record Build(JoinGraph graph, List<Review> review) { }

    record Route(String target, List<Edge> edges) { }

    record Completion(List<String> addedTables, List<Edge> edges, List<Route> routes, List<String> disconnected) { }

    private final WeightedMultigraph<String, Edge> graph = new WeightedMultigraph<>(null, null);

    JoinGraph(Collection<String> tables, List<Edge> edges) {
        tables.forEach(graph::addVertex);
        for (Edge edge : edges) {
            graph.addEdge(edge.leftTable(), edge.rightTable(), edge);
            graph.setEdgeWeight(edge, 1.0);
        }
    }

    static Build build(Ontology ontology, DatabaseSchema schema) {
        List<Edge> edges = new ArrayList<>();
        List<Review> review = new ArrayList<>();
        for (Ontology.Relation relation : ontology.relations.values()) {
            Set<String> source = tables(ontology.mappings(relation.source()));
            Set<String> target = tables(ontology.mappings(relation.target()));
            var reference = REFERENCE.matcher(relation.condition());
            if (Set.of("hierarchy", "derivation").contains(relation.kind())) {
                review.add(review(relation, "skipped", "", "Classification or metric derivation"));
            } else if (reference.find()) {
                var edge = new Edge(relation.id(), reference.group(1), reference.group(2), reference.group(3),
                        reference.group(4), "=");
                recordEdge(relation, edge, source, target, schema, edges, review);
            } else if (relation.id().equals("rel_alarm_code_equiv_name")
                    && relation.condition().contains("alarm_code") && relation.condition().contains("alarm_name")) {
                addPolicyEdges(ontology, schema, relation, source, target, edges, review);
            } else if (source.isEmpty() || target.isEmpty()) {
                review.add(review(relation, "skipped", "", "At least one endpoint is a logical term without a table"));
            } else if (source.stream().anyMatch(target::contains)) {
                review.add(review(relation, "skipped", "", "Shared physical table and no explicit cross-table condition"));
            } else {
                review.add(review(relation, "pending_review", "", "Different mapped tables but no explicit column pair"));
            }
        }
        return new Build(new JoinGraph(DatabaseSchema.CORE_TABLES, edges), List.copyOf(review));
    }

    private static void addPolicyEdges(Ontology ontology, DatabaseSchema schema, Ontology.Relation relation,
                                       Set<String> source, Set<String> target, List<Edge> edges, List<Review> review) {
        // The ontology scopes device-level references to communication enum policies.
        var deviceScope = ontology.relations.get("rel_device_has_policy_ref");
        boolean deviceEnum = deviceScope != null && deviceScope.condition().contains("Enum Alarm Policy");
        for (String from : source.stream().sorted().toList()) {
            for (String to : target.stream().sorted().toList()) {
                var edge = new Edge(relation.id(), from, "alarm_code", to, "alarm_name", "=");
                boolean pointPolicy = from.equals("point_deployment")
                        && Set.of("alarm_rule_numeric", "alarm_rule_enum").contains(to);
                if (from.equals("device_deployment") && to.equals("alarm_rule_numeric") && deviceEnum) {
                    review.add(review(relation, "skipped", edge.condition(),
                            "Device-level alarm codes are scoped to enum communication policies"));
                } else if (pointPolicy || from.equals("device_deployment") && to.equals("alarm_rule_enum") && deviceEnum) {
                    boolean mapped = mapsColumn(ontology.mappings(relation.source()), from, edge.leftColumn())
                            && mapsColumn(ontology.mappings(relation.target()), to, edge.rightColumn());
                    if (mapped) {
                        recordEdge(relation, edge, source, target, schema, edges, review);
                    } else {
                        review.add(review(relation, "pending_review", edge.condition(), "Business-key mapping not found"));
                    }
                } else {
                    review.add(review(relation, "pending_review", edge.condition(), "Unconfirmed alarm policy scope"));
                }
            }
        }
    }

    private static boolean mapsColumn(List<Ontology.Mapping> mappings, String table, String column) {
        return mappings.stream().anyMatch(mapping -> mapping.table().equals(table)
                && List.of(mapping.columns().split("\\s*,\\s*")).contains(column));
    }

    private static Set<String> tables(List<Ontology.Mapping> mappings) {
        return mappings.stream().map(Ontology.Mapping::table).collect(Collectors.toSet());
    }

    private static void recordEdge(Ontology.Relation relation, Edge edge, Set<String> source, Set<String> target,
                                   DatabaseSchema schema, List<Edge> edges, List<Review> review) {
        boolean mapped = (source.contains(edge.leftTable()) && target.contains(edge.rightTable()))
                || (source.contains(edge.rightTable()) && target.contains(edge.leftTable()));
        if (edge.leftTable().equals(edge.rightTable())) {
            review.add(review(relation, "skipped", edge.condition(), "Same physical table"));
        } else if (!mapped || !schema.hasColumn(edge.leftTable(), edge.leftColumn())
                || !schema.hasColumn(edge.rightTable(), edge.rightColumn())) {
            review.add(review(relation, "pending_review", edge.condition(), "Mapped endpoints or live columns do not match"));
        } else {
            edges.add(edge);
            String evidence = schema.foreignKey(edge) ? "Declared foreign key"
                    : schema.primaryKey(edge.rightTable(), edge.rightColumn()) ? "Ontology reference to a live primary key"
                    : "Ontology business-key equivalence and live columns";
            review.add(review(relation, "candidate", edge.condition(), evidence));
        }
    }

    private static Review review(Ontology.Relation relation, String status, String join, String verification) {
        return new Review(relation.id(), relation.source(), relation.target(), relation.condition(),
                status, join, verification);
    }

    Completion complete(String anchor, List<String> seedTables) {
        Set<String> additions = new LinkedHashSet<>();
        Set<Edge> edges = new LinkedHashSet<>();
        List<Route> routes = new ArrayList<>();
        List<String> disconnected = new ArrayList<>();
        if (anchor != null) {
            var dijkstra = new DijkstraShortestPath<>(graph);
            for (String seed : seedTables) {
                if (anchor.equals(seed)) {
                    continue;
                }
                var distances = dijkstra.getPaths(seed);
                if (!Double.isFinite(distances.getWeight(anchor))) {
                    disconnected.add(seed);
                    continue;
                }
                List<Edge> route = new ArrayList<>();
                String current = anchor;
                while (!current.equals(seed)) {
                    String table = current;
                    Edge next = graph.edgesOf(table).stream()
                            .filter(edge -> distances.getWeight(edge.other(table)) + graph.getEdgeWeight(edge)
                                    == distances.getWeight(table))
                            .min(EDGE_ORDER).orElseThrow();
                    current = next.other(table);
                    if (!seedTables.contains(current)) {
                        additions.add(current);
                    }
                    route.add(next);
                    edges.add(next);
                }
                routes.add(new Route(seed, List.copyOf(route)));
            }
        }
        return new Completion(List.copyOf(additions), List.copyOf(edges), List.copyOf(routes), List.copyOf(disconnected));
    }
}
