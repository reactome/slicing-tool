package org.gk.slicing.graph;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.neo4j.batchinsert.BatchInserter;
import org.neo4j.batchinsert.BatchInserters;
import org.neo4j.batchinsert.internal.BatchRelationship;
import org.neo4j.graphdb.Label;
import org.neo4j.io.layout.DatabaseLayout;
import org.springframework.data.neo4j.core.Neo4jClient;

/**
 * A graph keyed by dbId, independent of Neo4j's internal node ids, so that two graph databases can be compared
 * with {@link GraphComparator}. Property values are normalized (integral numbers as Long, arrays and lists as
 * List). A relationship is identified by "fromDbId type toDbId" and keeps its order and stoichiometry, using the
 * reader's defaults (0 and 1) when absent, as curator-written relationships may lack them.
 */
public class CanonicalGraph {

    public static class Node {
        public final Set<String> labels = new TreeSet<>();
        public final Map<String, Object> properties = new TreeMap<>();
    }

    public static class Rel {
        public final long from;
        public final String type;
        public final long to;
        public final long order;
        public final long stoichiometry;

        Rel(long from, String type, long to, Object order, Object stoichiometry) {
            this.from = from;
            this.type = type;
            this.to = to;
            this.order = order == null ? 0 : ((Number) order).longValue();
            this.stoichiometry = stoichiometry == null ? 1 : ((Number) stoichiometry).longValue();
        }

        public String key() {
            return from + " " + type + " " + to;
        }
    }

    private final String name;
    private final Map<Long, Node> nodes = new HashMap<>();
    private final Map<String, Rel> relationships = new HashMap<>();
    private int duplicatedRelationships;

    public CanonicalGraph(String name) {
        this.name = name;
    }

    public String getName() {
        return name;
    }

    public Map<Long, Node> getNodes() {
        return nodes;
    }

    public Map<String, Rel> getRelationships() {
        return relationships;
    }

    /**
     * @return relationships with the same from, type and to as one already added (kept only once)
     */
    public int getDuplicatedRelationships() {
        return duplicatedRelationships;
    }

    public void addNode(long dbId, Iterable<String> labels, Map<String, Object> properties, Set<String> ignoredProperties) {
        Node node = new Node();
        labels.forEach(node.labels::add);
        properties.forEach((k, v) -> {
            if (!ignoredProperties.contains(k))
                node.properties.put(k, normalize(v));
        });
        nodes.put(dbId, node);
    }

    public void addRelationship(long from, String type, long to, Object order, Object stoichiometry) {
        Rel rel = new Rel(from, type, to, order, stoichiometry);
        if (relationships.putIfAbsent(rel.key(), rel) != null)
            duplicatedRelationships++;
    }

    /**
     * Reads a database directory written by BatchInserter (e.g. by {@link BatchInserterSink} or graph-importer),
     * without a server. The directory must not be in use.
     */
    public static CanonicalGraph readStore(String name, File databaseDir, Set<String> ignoredProperties) throws IOException {
        CanonicalGraph graph = new CanonicalGraph(name);
        BatchInserter inserter = BatchInserters.inserter(DatabaseLayout.ofFlat(databaseDir.toPath()));
        try {
            Map<Long, Long> node2dbId = new HashMap<>();
            // BatchInserter assigns node ids from 0 without gaps
            for (long id = 0; inserter.nodeExists(id); id++) {
                Map<String, Object> props = inserter.getNodeProperties(id);
                Object dbId = props.get("dbId");
                if (dbId == null)
                    throw new IllegalStateException("Node " + id + " in " + databaseDir + " has no dbId: " + props);
                List<String> labels = new ArrayList<>();
                for (Label label : inserter.getNodeLabels(id))
                    labels.add(label.name());
                graph.addNode(((Number) dbId).longValue(), labels, props, ignoredProperties);
                node2dbId.put(id, ((Number) dbId).longValue());
            }
            for (Map.Entry<Long, Long> entry : node2dbId.entrySet()) {
                for (BatchRelationship rel : inserter.getRelationships(entry.getKey())) {
                    if (rel.getStartNode() != entry.getKey())
                        continue; // Once, from the start node
                    Map<String, Object> props = inserter.getRelationshipProperties(rel.getId());
                    graph.addRelationship(entry.getValue(), rel.getType().name(), node2dbId.get(rel.getEndNode()),
                                          props.get("order"), props.get("stoichiometry"));
                }
            }
        }
        finally {
            inserter.shutdown();
        }
        return graph;
    }

    /**
     * Reads the given nodes from a running database (e.g. the curator graph), with the relationships between
     * them only.
     */
    public static CanonicalGraph readFromServer(String name, Neo4jClient client, Collection<Long> dbIds,
                                                Set<String> ignoredProperties) {
        CanonicalGraph graph = new CanonicalGraph(name);
        Set<Long> idSet = new java.util.HashSet<>(dbIds);
        List<Long> ids = new ArrayList<>(dbIds);
        int batchSize = 2000;
        for (int i = 0; i < ids.size(); i += batchSize) {
            List<Long> batch = ids.subList(i, Math.min(i + batchSize, ids.size()));
            for (Map<String, Object> row : client.query(
                    "MATCH (n:DatabaseObject) WHERE n.dbId IN $ids RETURN n.dbId AS dbId, labels(n) AS labels, properties(n) AS props")
                    .bind(batch).to("ids").fetch().all()) {
                @SuppressWarnings("unchecked")
                Collection<String> labels = (Collection<String>) row.get("labels");
                @SuppressWarnings("unchecked")
                Map<String, Object> props = (Map<String, Object>) row.get("props");
                graph.addNode(((Number) row.get("dbId")).longValue(), labels, props, ignoredProperties);
            }
            for (Map<String, Object> row : client.query(
                    "MATCH (n:DatabaseObject)-[r]->(m:DatabaseObject) WHERE n.dbId IN $ids " +
                    "RETURN n.dbId AS from, type(r) AS type, m.dbId AS to, r.order AS order, r.stoichiometry AS stoichiometry")
                    .bind(batch).to("ids").fetch().all()) {
                long to = ((Number) row.get("to")).longValue();
                if (!idSet.contains(to))
                    continue;
                graph.addRelationship(((Number) row.get("from")).longValue(), (String) row.get("type"), to,
                                      row.get("order"), row.get("stoichiometry"));
            }
        }
        return graph;
    }

    static Object normalize(Object value) {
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
}
