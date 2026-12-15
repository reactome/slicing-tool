package org.reactome.slicingtool.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.gk.slicing.GraphDBInstanceManager;
import org.gk.slicing.graph.BatchInserterSink;
import org.gk.slicing.graph.SliceGraphWriter;
import org.gk.slicing.graph.SourcePropertyReader;
import org.junit.Test;
import org.neo4j.batchinsert.BatchInserter;
import org.neo4j.batchinsert.BatchInserters;
import org.neo4j.batchinsert.internal.BatchRelationship;
import org.neo4j.graphdb.Label;
import org.neo4j.io.layout.DatabaseLayout;
import org.reactome.curation.model.SimpleInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.neo4j.core.Neo4jClient;

/**
 * Manual integration test: extracts a small slice from the local curator graph (the Neo4j database configured
 * in .env / curator-tool-ws application.properties), writes it with SliceGraphWriter + BatchInserterSink in the
 * same JVM as the curator-tool-ws Spring context, reads the written store back and compares every node and
 * relationship with the source graph.
 *
 * Only extraction runs here (no post-processing), so the slice should match the source except for:
 * relationships to instances outside the slice, instances created or changed by the extraction (Persons from
 * author names, _Deleted handling), the TopLevelPathway class, and graph-only properties the writer does not
 * produce. The differences are summarized in the log and written in detail to target/slice-graph-it/diff.txt.
 *
 * Run from the slicing-tool directory so that .env is found.
 */
public class SliceGraphWriterIntegrationTests {
    private static final Logger logger = LoggerFactory.getLogger(SliceGraphWriterIntegrationTests.class);

    private static final List<Long> TOP_LEVEL_IDS = List.of(9612973L); // Autophagy
    private static final File OUTPUT_DIR = new File("target/slice-graph-it");
    // Set by graph-core at application start-up, or artifacts of Spring Data Neo4j: not written by the writer
    private static final Set<String> IGNORED_SOURCE_PROPERTIES = Set.of("maxDepth", "isLoaded", "preventLazyLoading");

    @Test
    public void testWriteExtractedSlice() throws Exception {
        GraphDBInstanceManager manager = GraphDBInstanceManager.getInstance();
        manager.setTopLevelIDs(TOP_LEVEL_IDS);
        manager.setSpeciesIds(readSpeciesIds());
        long time = System.currentTimeMillis();
        manager.extractInstances();
        Map<Long, SimpleInstance> instances = manager.getSliceInstances();
        logger.info("Extracted " + instances.size() + " instances in " + (System.currentTimeMillis() - time) / 1000 + " s");

        File dbDir = new File(OUTPUT_DIR, "slice.db");
        Neo4jClient client = manager.getBean(Neo4jClient.class);
        SliceGraphWriter writer = new SliceGraphWriter(); // Fails on references outside the slice
        writer.setCopiedProperties(new SourcePropertyReader(client).read(instances.keySet()));
        SliceGraphWriter.Report report;
        try (BatchInserterSink sink = new BatchInserterSink(dbDir, true)) {
            report = writer.write(instances, TOP_LEVEL_IDS, sink);
        }
        logger.info(report.summary());
        logger.info("Nodes per class: " + report.getNodeCounts());
        logger.info("Relationships per type: " + report.getRelationshipCounts());
        if (!report.getMissingReferences().isEmpty() || !report.getSkippedAttributes().isEmpty())
            logger.warn(report.describeProblems());

        Graph slice = readStore(dbDir);
        assertEquals(instances.size(), slice.nodes.size());
        assertEquals(report.getTotalRelationships(), slice.relationshipCount());

        Graph source = readSource(client, slice.nodes.keySet());
        compare(source, slice, new File(OUTPUT_DIR, "diff.txt"));
        assertTrue(report.getErrors().isEmpty());
    }

    private List<Long> readSpeciesIds() throws Exception {
        List<Long> ids = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                getClass().getClassLoader().getResourceAsStream("Species.txt")))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#"))
                    continue;
                ids.add(Long.parseLong(line.split("\\s+")[0]));
            }
        }
        return ids;
    }

    // ------------------------------------------------------------------ reading

    private static class Node {
        Set<String> labels = new TreeSet<>();
        Map<String, Object> properties = new TreeMap<>();
    }

    private static class Graph {
        Map<Long, Node> nodes = new HashMap<>();
        // "fromDbId type toDbId" -> "order/stoichiometry"
        Map<String, String> relationships = new HashMap<>();

        int relationshipCount() {
            return relationships.size();
        }
    }

    private Graph readStore(File dbDir) throws java.io.IOException {
        Graph graph = new Graph();
        BatchInserter inserter = BatchInserters.inserter(DatabaseLayout.ofFlat(dbDir.toPath()));
        try {
            Map<Long, Long> node2dbId = new HashMap<>();
            for (long id = 0; inserter.nodeExists(id); id++) {
                Node node = new Node();
                inserter.getNodeProperties(id).forEach((k, v) -> node.properties.put(k, normalize(v)));
                for (Label label : inserter.getNodeLabels(id))
                    node.labels.add(label.name());
                Long dbId = (Long) node.properties.get("dbId");
                graph.nodes.put(dbId, node);
                node2dbId.put(id, dbId);
            }
            for (Map.Entry<Long, Long> entry : node2dbId.entrySet()) {
                for (BatchRelationship rel : inserter.getRelationships(entry.getKey())) {
                    if (rel.getStartNode() != entry.getKey())
                        continue; // Count each relationship once, from its start node
                    Map<String, Object> props = inserter.getRelationshipProperties(rel.getId());
                    String key = node2dbId.get(rel.getStartNode()) + " " + rel.getType().name() + " " +
                                 node2dbId.get(rel.getEndNode());
                    graph.relationships.put(key, relValue(props.get("order"), props.get("stoichiometry")));
                }
            }
        }
        finally {
            inserter.shutdown();
        }
        return graph;
    }

    private Graph readSource(Neo4jClient client, Set<Long> sliceIds) {
        Graph graph = new Graph();
        List<Long> ids = new ArrayList<>(sliceIds);
        int batchSize = 2000;
        for (int i = 0; i < ids.size(); i += batchSize) {
            List<Long> batch = ids.subList(i, Math.min(i + batchSize, ids.size()));
            for (Map<String, Object> row : client.query(
                    "MATCH (n:DatabaseObject) WHERE n.dbId IN $ids RETURN n.dbId AS dbId, labels(n) AS labels, properties(n) AS props")
                    .bind(batch).to("ids").fetch().all()) {
                Node node = new Node();
                node.labels.addAll((Collection<String>) row.get("labels"));
                ((Map<String, Object>) row.get("props")).forEach((k, v) -> {
                    if (!IGNORED_SOURCE_PROPERTIES.contains(k))
                        node.properties.put(k, normalize(v));
                });
                graph.nodes.put(((Number) row.get("dbId")).longValue(), node);
            }
            // Relationships between two slice nodes only
            for (Map<String, Object> row : client.query(
                    "MATCH (n:DatabaseObject)-[r]->(m:DatabaseObject) WHERE n.dbId IN $ids " +
                    "RETURN n.dbId AS from, type(r) AS type, m.dbId AS to, r.order AS order, r.stoichiometry AS stoichiometry")
                    .bind(batch).to("ids").fetch().all()) {
                Long to = ((Number) row.get("to")).longValue();
                if (!sliceIds.contains(to))
                    continue;
                String key = ((Number) row.get("from")).longValue() + " " + row.get("type") + " " + to;
                graph.relationships.put(key, relValue(row.get("order"), row.get("stoichiometry")));
            }
            if ((i / batchSize) % 20 == 0)
                logger.info("Read source: " + Math.min(i + batchSize, ids.size()) + " / " + ids.size());
        }
        return graph;
    }

    /** Curator-written relationships may have no order/stoichiometry: use the reader's defaults. */
    private String relValue(Object order, Object stoichiometry) {
        long o = order == null ? 0 : ((Number) order).longValue();
        long s = stoichiometry == null ? 1 : ((Number) stoichiometry).longValue();
        return o + "/" + s;
    }

    private Object normalize(Object value) {
        if (value == null)
            return null;
        if (value instanceof Integer || value instanceof Short || value instanceof Byte)
            return ((Number) value).longValue();
        if (value instanceof Float)
            return ((Float) value).doubleValue();
        if (value.getClass().isArray()) {
            List<Object> list = new ArrayList<>();
            for (int i = 0; i < Array.getLength(value); i++)
                list.add(normalize(Array.get(value, i)));
            return list;
        }
        if (value instanceof Collection) {
            List<Object> list = new ArrayList<>();
            for (Object v : (Collection<?>) value)
                list.add(normalize(v));
            return list;
        }
        return value;
    }

    // ------------------------------------------------------------------ comparing

    private void compare(Graph source, Graph slice, File diffFile) throws Exception {
        Map<String, Integer> summary = new TreeMap<>();
        Map<String, List<String>> examples = new TreeMap<>();
        for (Map.Entry<Long, Node> entry : slice.nodes.entrySet()) {
            Long dbId = entry.getKey();
            Node sliceNode = entry.getValue();
            Node sourceNode = source.nodes.get(dbId);
            String cls = String.valueOf(sliceNode.properties.get("schemaClass"));
            if (sourceNode == null) {
                record(summary, examples, "node not in source: " + cls, String.valueOf(dbId));
                continue;
            }
            if (!sliceNode.labels.equals(sourceNode.labels))
                record(summary, examples, "labels differ: " + cls,
                       dbId + " source=" + sourceNode.labels + " slice=" + sliceNode.labels);
            Set<String> keys = new TreeSet<>(sourceNode.properties.keySet());
            keys.addAll(sliceNode.properties.keySet());
            for (String key : keys) {
                Object sourceValue = sourceNode.properties.get(key);
                Object sliceValue = sliceNode.properties.get(key);
                if (Objects.equals(sourceValue, sliceValue))
                    continue;
                String kind = sourceValue == null ? "property only in slice" :
                              sliceValue == null ? "property only in source" : "property differs";
                record(summary, examples, kind + ": " + cls + "." + key,
                       dbId + " source=" + abbreviate(sourceValue) + " slice=" + abbreviate(sliceValue));
            }
        }
        Set<String> relKeys = new HashSet<>(source.relationships.keySet());
        relKeys.addAll(slice.relationships.keySet());
        for (String key : relKeys) {
            String sourceValue = source.relationships.get(key);
            String sliceValue = slice.relationships.get(key);
            if (Objects.equals(sourceValue, sliceValue))
                continue;
            String type = key.split(" ")[1];
            String kind = sourceValue == null ? "relationship only in slice" :
                          sliceValue == null ? "relationship only in source" : "relationship order/stoichiometry differs";
            record(summary, examples, kind + ": " + type,
                   key + " source=" + sourceValue + " slice=" + sliceValue);
        }
        StringBuilder builder = new StringBuilder("Slice vs source: " + slice.nodes.size() + " nodes, " +
                                                  slice.relationshipCount() + " relationships in the slice, " +
                                                  source.relationshipCount() + " source relationships between slice nodes\n");
        if (summary.isEmpty())
            builder.append("No differences.\n");
        summary.forEach((kind, count) -> builder.append(String.format("%8d  %s%n", count, kind)));
        logger.info(builder.toString());
        try (PrintWriter writer = new PrintWriter(diffFile)) {
            writer.println(builder);
            examples.forEach((kind, list) -> {
                writer.println("== " + kind + " (" + summary.get(kind) + ")");
                list.forEach(e -> writer.println("\t" + e));
            });
        }
        logger.info("Differences written to " + diffFile.getAbsolutePath());
    }

    private void record(Map<String, Integer> summary, Map<String, List<String>> examples, String kind, String example) {
        summary.merge(kind, 1, Integer::sum);
        List<String> list = examples.computeIfAbsent(kind, k -> new ArrayList<>());
        if (list.size() < 10)
            list.add(example);
    }

    private String abbreviate(Object value) {
        String text = String.valueOf(value);
        return text.length() > 150 ? text.substring(0, 150) + "..." : text;
    }
}
