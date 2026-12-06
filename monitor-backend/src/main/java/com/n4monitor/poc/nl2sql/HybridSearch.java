package com.n4monitor.poc.nl2sql;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class HybridSearch {
    private static final Pattern WORDS = Pattern.compile("\\p{IsHan}+|[a-z0-9]+");
    private static final double K1 = 1.2;
    private static final double B = 0.75;
    private static final double RRF_K = 60.0;
    private static final int METRIC_TOP_K = 2;
    private static final int CANDIDATE_MULTIPLIER = 10;
    private static final int MIN_CANDIDATE_POOL = 50;

    record Cache(String fingerprint, List<double[]> vectors) { }

    private record Document(Ontology.Term term, Map<String, Integer> frequency, int length, boolean mapped) { }

    private record Score(int index, double score) { }

    private final List<Document> documents;
    private final Map<String, Integer> documentFrequency = new HashMap<>();
    private final double averageLength;
    private final List<double[]> vectors;

    HybridSearch(List<Ontology.Term> terms, List<double[]> vectors, Set<String> mappedTerms) {
        this.documents = terms.stream().map(term -> {
            List<String> words = tokenize(term.document());
            return new Document(term, frequency(words), words.size(), mappedTerms.contains(term.id()));
        }).toList();
        for (Document document : documents) {
            document.frequency().keySet().forEach(word -> documentFrequency.merge(word, 1, Integer::sum));
        }
        averageLength = documents.stream().mapToInt(Document::length).average().orElseThrow();
        this.vectors = checked(vectors, terms.size());
    }

    static HybridSearch load(Ontology ontology, OpenAiClient client, ObjectMapper json, Path cachePath)
            throws IOException, InterruptedException {
        List<Ontology.Term> terms = List.copyOf(ontology.terms.values());
        Set<String> mappedTerms = ontology.mappings.values().stream()
                .map(Ontology.Mapping::term).collect(java.util.stream.Collectors.toSet());
        List<String> input = terms.stream().map(Ontology.Term::document).toList();
        String fingerprint = fingerprint(json.writeValueAsString(List.of(client.embeddingIdentity(),
                terms.stream().map(Ontology.Term::id).toList(), input)));
        if (Files.isRegularFile(cachePath)) {
            try {
                Cache cache = json.readValue(cachePath.toFile(), Cache.class);
                if (fingerprint.equals(cache.fingerprint())) {
                    return new HybridSearch(terms, cache.vectors(), mappedTerms);
                }
            } catch (IOException | IllegalArgumentException invalid) {
                System.err.println("Ignoring invalid term embedding cache");
            }
        }
        List<double[]> vectors = client.embeddings(input);
        HybridSearch search = new HybridSearch(terms, vectors, mappedTerms);
        PocFiles.writeJson(json, cachePath, new Cache(fingerprint, vectors));
        return search;
    }

    List<Ontology.Term> recall(String question, double[] vector, int finalTopK) {
        if (finalTopK < 1 || finalTopK > documents.size()) {
            throw new IllegalArgumentException("TopK must be between 1 and the number of ontology terms");
        }
        checked(List.of(vector), 1);
        if (vector.length != vectors.getFirst().length) {
            throw new IllegalArgumentException("Query and term embeddings have different dimensions");
        }
        Set<String> query = Set.copyOf(tokenize(question));
        List<Score> lexical = new ArrayList<>();
        List<Score> semantic = new ArrayList<>();
        for (int index = 0; index < documents.size(); index++) {
            double bm25 = bm25(documents.get(index), query);
            if (bm25 > 0) {
                lexical.add(new Score(index, bm25));
            }
            semantic.add(new Score(index, cosine(vector, vectors.get(index))));
        }
        List<Ontology.Term> result = new ArrayList<>(rank(lexical, semantic, finalTopK, true));
        result.addAll(rank(lexical, semantic, METRIC_TOP_K, false));
        return List.copyOf(result);
    }

    private List<Ontology.Term> rank(List<Score> lexical, List<Score> semantic, int topK, boolean mapped) {
        int candidateTopK = Math.min(documents.size(), Math.max(topK * CANDIDATE_MULTIPLIER, MIN_CANDIDATE_POOL));
        Map<Integer, Double> fused = new HashMap<>();
        fuse(lexical, candidateTopK, mapped, fused);
        fuse(semantic, candidateTopK, mapped, fused);
        return fused.entrySet().stream().sorted(Map.Entry.<Integer, Double>comparingByValue().reversed()
                .thenComparing(entry -> documents.get(entry.getKey()).term().id()))
                .limit(topK).map(entry -> documents.get(entry.getKey()).term()).toList();
    }

    private void fuse(List<Score> scores, int limit, boolean mapped, Map<Integer, Double> fused) {
        var ranked = scores.stream().filter(score -> documents.get(score.index()).mapped() == mapped)
                .sorted(Comparator.comparingDouble(Score::score).reversed()
                        .thenComparing(score -> documents.get(score.index()).term().id()))
                .limit(limit).toList();
        for (int index = 0; index < ranked.size(); index++) {
            fused.merge(ranked.get(index).index(), 1.0 / (RRF_K + index + 1), Double::sum);
        }
    }

    private double bm25(Document document, Set<String> question) {
        double score = 0;
        for (String word : question) {
            int frequency = document.frequency().getOrDefault(word, 0);
            if (frequency > 0) {
                int count = documentFrequency.get(word);
                double idf = Math.log1p((documents.size() - count + 0.5) / (count + 0.5));
                score += idf * frequency * (K1 + 1) / (frequency + K1 * (1 - B + B * document.length() / averageLength));
            }
        }
        return score;
    }

    static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        var words = WORDS.matcher(text.toLowerCase(Locale.ROOT));
        while (words.find()) {
            String word = words.group();
            if (word.equals("id")) {
                continue;
            }
            int[] points = word.codePoints().toArray();
            if (Character.UnicodeScript.of(points[0]) != Character.UnicodeScript.HAN || points.length == 1) {
                tokens.add(word);
            } else {
                for (int index = 0; index < points.length - 1; index++) {
                    tokens.add(new String(points, index, 2));
                }
            }
        }
        return tokens;
    }

    private static Map<String, Integer> frequency(List<String> words) {
        Map<String, Integer> counts = new HashMap<>();
        words.forEach(word -> counts.merge(word, 1, Integer::sum));
        return counts;
    }

    private static double cosine(double[] left, double[] right) {
        double dot = 0;
        for (int index = 0; index < left.length; index++) {
            dot += left[index] * right[index];
        }
        return dot / (norm(left) * norm(right));
    }

    private static double norm(double[] vector) {
        double sum = 0;
        for (double value : vector) {
            sum += value * value;
        }
        return Math.sqrt(sum);
    }

    private static List<double[]> checked(List<double[]> values, int count) {
        if (values == null || values.size() != count || values.getFirst() == null || values.getFirst().length == 0) {
            throw new IllegalArgumentException("Invalid embedding count or dimension");
        }
        int dimensions = values.getFirst().length;
        for (double[] vector : values) {
            if (vector == null || vector.length != dimensions) {
                throw new IllegalArgumentException("Invalid embedding dimension");
            }
            double length = norm(vector);
            if (!Double.isFinite(length) || length == 0) {
                throw new IllegalArgumentException("Embedding must have a finite nonzero norm");
            }
        }
        return List.copyOf(values);
    }

    private static String fingerprint(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
