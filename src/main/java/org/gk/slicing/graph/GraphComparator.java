package org.gk.slicing.graph;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Compares two {@link CanonicalGraph}s node by node (labels, properties) and relationship by relationship
 * (type, end nodes, stoichiometry, order), and summarizes the differences by kind, e.g.
 * "property only in B: ReferenceGeneProduct.url" or "relationship only in A: equivalentTo".
 *
 * The order of a relationship is compared as its rank within the list it belongs to, not as the raw value:
 * the reader only sorts by it, and different writers number from different bases. A list belongs to the start
 * node, except for relationships stored in reverse (created, modified, author, ..., see {@link #REVERSED_TYPES}),
 * whose list belongs to the end node.
 */
public class GraphComparator {
    // Relationship types stored from the referred instance to the referring one (INCOMING in graph-core),
    // so the ordered list they come from belongs to the end node.
    public static final Set<String> REVERSED_TYPES = Set.of("author", "authored", "created", "edited", "modified",
                                                            "modifiedList", "revised", "reviewed", "structureModified",
                                                            "internalReviewed", "inferredTo");
    private static final int EXAMPLES_PER_KIND = 10;

    public static class Result {
        private final String nameA;
        private final String nameB;
        private final Map<String, Integer> kind2count = new TreeMap<>();
        private final Map<String, List<String>> kind2examples = new TreeMap<>();
        private int nodesA, nodesB, relationshipsA, relationshipsB;

        Result(String nameA, String nameB) {
            this.nameA = nameA;
            this.nameB = nameB;
        }

        void record(String kind, String example) {
            kind2count.merge(kind, 1, Integer::sum);
            List<String> examples = kind2examples.computeIfAbsent(kind, k -> new ArrayList<>());
            if (examples.size() < EXAMPLES_PER_KIND)
                examples.add(example);
        }

        public boolean isIdentical() {
            return kind2count.isEmpty();
        }

        public Map<String, Integer> getDifferenceCounts() {
            return kind2count;
        }

        public String summary() {
            StringBuilder builder = new StringBuilder();
            builder.append("A = ").append(nameA).append(": ").append(nodesA).append(" nodes, ")
                   .append(relationshipsA).append(" relationships\n");
            builder.append("B = ").append(nameB).append(": ").append(nodesB).append(" nodes, ")
                   .append(relationshipsB).append(" relationships\n");
            if (kind2count.isEmpty())
                builder.append("No differences.\n");
            kind2count.forEach((kind, count) -> builder.append(String.format("%8d  %s%n", count, kind)));
            return builder.toString();
        }

        public void write(File file) throws IOException {
            try (PrintWriter writer = new PrintWriter(file)) {
                writer.println(summary());
                kind2examples.forEach((kind, examples) -> {
                    writer.println("== " + kind + " (" + kind2count.get(kind) + ")");
                    examples.forEach(e -> writer.println("\t" + e));
                });
            }
        }
    }

    /**
     * Compares two database directories written by BatchInserter (no server needed; they must not be in use).
     * Usage: GraphComparator &lt;database dir A&gt; &lt;database dir B&gt; &lt;output file&gt; [ignored property,...]
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: GraphComparator <database dir A> <database dir B> <output file> [ignored property,...]");
            System.exit(1);
        }
        Set<String> ignored = args.length > 3 ? Set.of(args[3].split(",")) : Set.of();
        CanonicalGraph a = CanonicalGraph.readStore(args[0], new File(args[0]), ignored);
        CanonicalGraph b = CanonicalGraph.readStore(args[1], new File(args[1]), ignored);
        Result result = new GraphComparator().compare(a, b);
        result.write(new File(args[2]));
        System.out.println(result.summary());
        System.out.println("Details: " + new File(args[2]).getAbsolutePath());
    }

    public Result compare(CanonicalGraph a, CanonicalGraph b) {
        Result result = new Result(a.getName(), b.getName());
        result.nodesA = a.getNodes().size();
        result.nodesB = b.getNodes().size();
        result.relationshipsA = a.getRelationships().size();
        result.relationshipsB = b.getRelationships().size();
        if (a.getDuplicatedRelationships() > 0)
            result.record("duplicated relationships in A", String.valueOf(a.getDuplicatedRelationships()));
        if (b.getDuplicatedRelationships() > 0)
            result.record("duplicated relationships in B", String.valueOf(b.getDuplicatedRelationships()));
        compareNodes(a, b, result);
        compareRelationships(a, b, result);
        return result;
    }

    private void compareNodes(CanonicalGraph a, CanonicalGraph b, Result result) {
        Set<Long> dbIds = new TreeSet<>(a.getNodes().keySet());
        dbIds.addAll(b.getNodes().keySet());
        for (Long dbId : dbIds) {
            CanonicalGraph.Node nodeA = a.getNodes().get(dbId);
            CanonicalGraph.Node nodeB = b.getNodes().get(dbId);
            if (nodeA == null || nodeB == null) {
                CanonicalGraph.Node node = nodeA == null ? nodeB : nodeA;
                result.record("node only in " + (nodeA == null ? "B" : "A") + ": " + node.properties.get("schemaClass"),
                              dbId + " " + node.properties.get("displayName"));
                continue;
            }
            String cls = String.valueOf(nodeA.properties.get("schemaClass"));
            if (!nodeA.labels.equals(nodeB.labels))
                result.record("labels differ: " + cls, dbId + " A=" + nodeA.labels + " B=" + nodeB.labels);
            Set<String> keys = new TreeSet<>(nodeA.properties.keySet());
            keys.addAll(nodeB.properties.keySet());
            for (String key : keys) {
                Object valueA = nodeA.properties.get(key);
                Object valueB = nodeB.properties.get(key);
                if (Objects.equals(valueA, valueB))
                    continue;
                String kind = valueA == null ? "property only in B" :
                              valueB == null ? "property only in A" : "property differs";
                result.record(kind + ": " + cls + "." + key,
                              dbId + " A=" + abbreviate(valueA) + " B=" + abbreviate(valueB));
            }
        }
    }

    private void compareRelationships(CanonicalGraph a, CanonicalGraph b, Result result) {
        Map<String, Integer> ranksA = rank(a);
        Map<String, Integer> ranksB = rank(b);
        Set<String> keys = new HashSet<>(a.getRelationships().keySet());
        keys.addAll(b.getRelationships().keySet());
        for (String key : new TreeSet<>(keys)) {
            CanonicalGraph.Rel relA = a.getRelationships().get(key);
            CanonicalGraph.Rel relB = b.getRelationships().get(key);
            if (relA == null || relB == null) {
                CanonicalGraph.Rel rel = relA == null ? relB : relA;
                result.record("relationship only in " + (relA == null ? "B" : "A") + ": " + rel.type,
                              key + describeEnds(rel, a, b));
                continue;
            }
            if (relA.stoichiometry != relB.stoichiometry)
                result.record("stoichiometry differs: " + relA.type,
                              key + " A=" + relA.stoichiometry + " B=" + relB.stoichiometry);
            if (!ranksA.get(key).equals(ranksB.get(key)))
                result.record("order (rank in list) differs: " + relA.type,
                              key + " A=" + ranksA.get(key) + " (order " + relA.order + ") B=" + ranksB.get(key) +
                              " (order " + relB.order + ")");
        }
    }

    /**
     * @return relationship key -> rank in the list it belongs to (sorted by order, then by the other end's dbId)
     */
    private Map<String, Integer> rank(CanonicalGraph graph) {
        Map<String, List<CanonicalGraph.Rel>> lists = new HashMap<>();
        for (CanonicalGraph.Rel rel : graph.getRelationships().values()) {
            long owner = REVERSED_TYPES.contains(rel.type) ? rel.to : rel.from;
            lists.computeIfAbsent(owner + " " + rel.type, k -> new ArrayList<>()).add(rel);
        }
        Map<String, Integer> ranks = new HashMap<>();
        for (List<CanonicalGraph.Rel> list : lists.values()) {
            list.sort(Comparator.<CanonicalGraph.Rel>comparingLong(r -> r.order)
                                .thenComparingLong(r -> REVERSED_TYPES.contains(r.type) ? r.from : r.to));
            for (int i = 0; i < list.size(); i++)
                ranks.put(list.get(i).key(), i);
        }
        return ranks;
    }

    private String describeEnds(CanonicalGraph.Rel rel, CanonicalGraph a, CanonicalGraph b) {
        return " (" + schemaClass(rel.from, a, b) + " -> " + schemaClass(rel.to, a, b) + ")";
    }

    private Object schemaClass(long dbId, CanonicalGraph a, CanonicalGraph b) {
        CanonicalGraph.Node node = a.getNodes().containsKey(dbId) ? a.getNodes().get(dbId) : b.getNodes().get(dbId);
        return node == null ? "not in either" : node.properties.get("schemaClass");
    }

    private static String abbreviate(Object value) {
        String text = String.valueOf(value);
        return text.length() > 150 ? text.substring(0, 150) + "..." : text;
    }
}
