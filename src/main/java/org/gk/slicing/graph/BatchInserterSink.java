package org.gk.slicing.graph;

import java.io.File;
import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

import org.apache.commons.io.FileUtils;
import org.neo4j.batchinsert.BatchInserter;
import org.neo4j.batchinsert.BatchInserters;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.RelationshipType;
import org.neo4j.io.layout.DatabaseLayout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A {@link GraphSink} writing Neo4j store files directly with the Neo4j BatchInserter: no transactions,
 * no server. This is the same mechanism graph-importer used to build the curator graph database.
 *
 * The database directory is created with a flat layout (store files and transaction logs in the same
 * directory), the same way graph-importer does it. To use it, copy the directory into
 * {@code <neo4j>/data/databases/<name>} and point {@code dbms.default_database} at it. Constraints and
 * indexes are deferred: they are built, and uniqueness is checked, when the server opens the database
 * for the first time. Check that they are ONLINE afterwards (a FAILED constraint means duplicates).
 *
 * Not thread-safe.
 */
public class BatchInserterSink implements GraphSink {
    private static final Logger logger = LoggerFactory.getLogger(BatchInserterSink.class);

    private final File databaseDir;
    private final BatchInserter inserter;
    private final Map<String, Label> labelCache = new HashMap<>();
    private final Map<String, RelationshipType> typeCache = new HashMap<>();

    /**
     * @param databaseDir the directory of the new database. It must not exist or be empty, unless
     *                    overwrite is true, in which case its content is deleted first.
     */
    public BatchInserterSink(File databaseDir, boolean overwrite) throws IOException {
        this.databaseDir = databaseDir;
        prepareDirectory(databaseDir, overwrite);
        logger.info("Opening BatchInserter at " + databaseDir.getAbsolutePath());
        this.inserter = BatchInserters.inserter(DatabaseLayout.ofFlat(databaseDir.toPath()));
    }

    private void prepareDirectory(File dir, boolean overwrite) throws IOException {
        if (!dir.exists()) {
            FileUtils.forceMkdir(dir);
            return;
        }
        if (!dir.isDirectory())
            throw new IOException(dir.getAbsolutePath() + " exists and is not a directory.");
        String[] content = dir.list();
        if (content == null || content.length == 0)
            return;
        if (!overwrite)
            throw new IOException(dir.getAbsolutePath() + " is not empty. Remove it first, or allow overwriting.");
        logger.warn("Deleting the content of " + dir.getAbsolutePath() + " (" + content.length + " entries)");
        FileUtils.cleanDirectory(dir);
    }

    public File getDatabaseDir() {
        return databaseDir;
    }

    @Override
    public long createNode(Map<String, Object> properties, Collection<String> labels) {
        Label[] neoLabels = new Label[labels.size()];
        int i = 0;
        for (String label : labels)
            neoLabels[i++] = labelCache.computeIfAbsent(label, Label::label);
        return inserter.createNode(properties, neoLabels);
    }

    @Override
    public void createRelationship(long fromNode, long toNode, String type, Map<String, Object> properties) {
        RelationshipType relType = typeCache.computeIfAbsent(type, RelationshipType::withName);
        inserter.createRelationship(fromNode, toNode, relType, properties);
    }

    @Override
    public void createUniqueConstraint(String label, String property) {
        try {
            inserter.createDeferredConstraint(labelCache.computeIfAbsent(label, Label::label))
                    .assertPropertyIsUnique(property)
                    .create();
        }
        catch (Exception e) {
            // Keep going, as graph-importer does, but make it visible
            logger.error("Cannot create the unique constraint on " + label + "." + property + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void createIndex(String label, String property) {
        try {
            inserter.createDeferredSchemaIndex(labelCache.computeIfAbsent(label, Label::label))
                    .on(property)
                    .create();
        }
        catch (Exception e) {
            logger.error("Cannot create the index on " + label + "." + property + ": " + e.getMessage(), e);
        }
    }

    /**
     * Flushes everything to disk. The store is not usable until this is called.
     */
    @Override
    public void close() {
        logger.info("Shutting down BatchInserter (flushing the store to disk)...");
        long time = System.currentTimeMillis();
        inserter.shutdown();
        logger.info("BatchInserter shut down: " + (System.currentTimeMillis() - time) + " ms");
    }
}
