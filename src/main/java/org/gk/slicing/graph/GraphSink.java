package org.gk.slicing.graph;

import java.util.Collection;
import java.util.Map;

/**
 * Where {@link SliceGraphWriter} sends nodes and relationships. Implementations write either
 * directly into Neo4j store files ({@link BatchInserterSink}) or into an intermediate format
 * (e.g. CSV for neo4j-admin import).
 *
 * Property values passed in are already normalized to types Neo4j can store: String, Boolean,
 * Long, Integer, Double and arrays of those (String[], long[], double[], boolean[]). No Lists.
 */
public interface GraphSink extends AutoCloseable {

    /**
     * @return the sink-specific node id to be used in {@link #createRelationship}
     */
    long createNode(Map<String, Object> properties, Collection<String> labels);

    void createRelationship(long fromNode, long toNode, String type, Map<String, Object> properties);

    /**
     * Uniqueness constraint. It may be enforced only after the sink is closed (e.g. BatchInserter).
     */
    void createUniqueConstraint(String label, String property);

    void createIndex(String label, String property);

    @Override
    void close();
}
