package org.gk.slicing.graph;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.neo4j.batchinsert.BatchInserter;
import org.neo4j.batchinsert.BatchInserters;
import org.neo4j.batchinsert.internal.BatchRelationship;
import org.neo4j.graphdb.Label;
import org.neo4j.io.layout.DatabaseLayout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link PreviousSliceReader} for a previous slice that is a graph database, read directly from its store files
 * (the database directory written by {@link SliceGraphWriter}/{@link BatchInserterSink}). No Neo4j server is
 * needed, so slicing never needs two servers at the same time (Community edition has one user database per
 * server). The directory must not be in use by a server.
 *
 * Everything needed is loaded once, in the constructor: for each Pathway, its hasEvent targets in order, its
 * reviewStatus and its structureModified InstanceEdits.
 */
public class StorePreviousSliceReader implements PreviousSliceReader {
    private static final Logger logger = LoggerFactory.getLogger(StorePreviousSliceReader.class);
    private static final Label PATHWAY = Label.label("Pathway");

    private final Map<Long, PriorPathway> pathways = new HashMap<>();

    public StorePreviousSliceReader(File databaseDir) throws IOException {
        long time = System.currentTimeMillis();
        BatchInserter inserter = BatchInserters.inserter(DatabaseLayout.ofFlat(databaseDir.toPath()));
        try {
            Map<Long, Long> node2dbId = new HashMap<>();
            Map<Long, String> node2displayName = new HashMap<>();
            List<Long> pathwayNodes = new ArrayList<>();
            // BatchInserter assigns node ids from 0 without gaps
            for (long node = 0; inserter.nodeExists(node); node++) {
                Map<String, Object> props = inserter.getNodeProperties(node);
                node2dbId.put(node, ((Number) props.get("dbId")).longValue());
                if (inserter.nodeHasLabel(node, PATHWAY)) {
                    pathwayNodes.add(node);
                }
                else if ("ReviewStatus".equals(props.get("schemaClass")))
                    node2displayName.put(node, (String) props.get("displayName"));
            }
            for (Long node : pathwayNodes) {
                List<long[]> hasEvent = new ArrayList<>(); // {order, target dbId}
                String reviewStatus = null;
                Set<Long> structureModified = new HashSet<>();
                for (BatchRelationship rel : inserter.getRelationships(node)) {
                    String type = rel.getType().name();
                    if (type.equals("hasEvent") && rel.getStartNode() == node) {
                        Object order = inserter.getRelationshipProperties(rel.getId()).get("order");
                        hasEvent.add(new long[] {order == null ? 0 : ((Number) order).longValue(),
                                                 node2dbId.get(rel.getEndNode())});
                    }
                    else if (type.equals("reviewStatus") && rel.getStartNode() == node)
                        reviewStatus = node2displayName.get(rel.getEndNode());
                    else if (type.equals("structureModified") && rel.getEndNode() == node)
                        structureModified.add(node2dbId.get(rel.getStartNode()));
                }
                hasEvent.sort(Comparator.comparingLong(a -> a[0]));
                List<Long> hasEventIds = new ArrayList<>();
                hasEvent.forEach(a -> hasEventIds.add(a[1]));
                pathways.put(node2dbId.get(node), new PriorPathway(hasEventIds, reviewStatus, structureModified));
            }
        }
        finally {
            inserter.shutdown();
        }
        logger.info("Read " + pathways.size() + " pathways from the previous slice " + databaseDir + " in " +
                    (System.currentTimeMillis() - time) + " ms");
    }

    @Override
    public PriorPathway fetchPathway(Long dbId) {
        return pathways.get(dbId);
    }
}
