package org.reactome.slicingtool.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.gk.persistence.MySQLAdaptor;
import org.gk.slicing.GraphDBInstanceManager;
import org.gk.slicing.RelationalSliceDumper;
import org.gk.slicing.graph.BatchInserterSink;
import org.gk.slicing.graph.SliceGraphWriter;
import org.gk.slicing.graph.SourcePropertyReader;
import org.junit.Test;
import org.reactome.curation.model.SimpleInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.neo4j.core.Neo4jClient;

/**
 * Manual test, step 1 of the comparison between the slice graph written directly and the graph converted from a
 * relational slice (validation D in docs/graph-slice-plan.md). One extraction is dumped both ways:
 * <ul>
 * <li>A: SliceGraphWriter -> &lt;work dir&gt;/direct.db</li>
 * <li>B: the existing relational path (SimpleInstance -> GKInstance -> dumpInstances() + addFrontPage()) into the
 *     new MySQL database {@link #RELATIONAL_DB_NAME}; graph-importer then converts it into
 *     &lt;work dir&gt;/converted.db (step 2, run outside this JVM because graph-importer is a separate project).</li>
 * </ul>
 * Step 3: org.gk.slicing.graph.GraphComparator &lt;work dir&gt;/direct.db &lt;work dir&gt;/converted.db diff.txt
 *
 * Post-processing is not run on either side, so differences come only from the two dump paths.
 *
 * Source and target MySQL settings are read from slicingTool.prop (dbHost/dbName/... for the source schema,
 * slicingDbHost/... for the target). Run it with the working directory set to the work dir, with the Neo4j
 * settings of .env in the environment: prepareTargetDatabase() writes its SQL dump files to the working directory.
 */
public class RelationalVsGraphSliceComparisonTests {
    private static final Logger logger = LoggerFactory.getLogger(RelationalVsGraphSliceComparisonTests.class);

    private static final List<Long> TOP_LEVEL_IDS = List.of(9612973L); // Autophagy
    // Must not exist: created by the test
    private static final String RELATIONAL_DB_NAME = "test_graph_slice_compare_20261214";

    @Test
    public void testDumpBothWays() throws Exception {
        Properties props = new Properties();
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("slicingTool.prop")) {
            props.load(is);
        }
        File workDir = new File(".").getCanonicalFile();
        logger.info("Work directory: " + workDir);

        GraphDBInstanceManager manager = GraphDBInstanceManager.getInstance();
        manager.setTopLevelIDs(TOP_LEVEL_IDS);
        manager.setSpeciesIds(readSpeciesIds());
        manager.extractInstances();
        Map<Long, SimpleInstance> instances = manager.getSliceInstances();
        logger.info("Extracted " + instances.size() + " instances");

        // A: direct
        SliceGraphWriter writer = new SliceGraphWriter();
        writer.setCopiedProperties(new SourcePropertyReader(manager.getBean(Neo4jClient.class)).read(instances.keySet()));
        SliceGraphWriter.Report report;
        try (BatchInserterSink sink = new BatchInserterSink(new File(workDir, "direct.db"), true)) {
            report = writer.write(instances, TOP_LEVEL_IDS, sink);
        }
        assertTrue(report.getErrors().isEmpty());

        // B: relational
        RelationalSliceDumper dumper = new RelationalSliceDumper();
        dumper.setInDev("true".equals(props.getProperty("isInDev")));
        dumper.setSource(new MySQLAdaptor(props.getProperty("dbHost"),
                                          props.getProperty("dbName"),
                                          props.getProperty("dbUser"),
                                          props.getProperty("dbPwd"),
                                          Integer.parseInt(props.getProperty("dbPort"))));
        int count = dumper.dump(instances, TOP_LEVEL_IDS,
                                props.getProperty("slicingDbHost"),
                                RELATIONAL_DB_NAME,
                                props.getProperty("slicingDbUser"),
                                props.getProperty("slicingDbPwd"),
                                Integer.parseInt(props.getProperty("slicingDbPort")));
        // Every instance plus the FrontPage
        assertEquals(instances.size() + 1, count);
        logger.info("Next: convert " + RELATIONAL_DB_NAME + " with graph-importer into " +
                    new File(workDir, "converted.db") + ", then run GraphComparator.");
    }

    private List<Long> readSpeciesIds() throws Exception {
        List<Long> ids = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                getClass().getClassLoader().getResourceAsStream("Species.txt")))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty() && !line.startsWith("#"))
                    ids.add(Long.parseLong(line.split("\\s+")[0]));
            }
        }
        return ids;
    }
}
