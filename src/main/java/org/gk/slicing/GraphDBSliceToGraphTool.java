package org.gk.slicing;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.gk.persistence.MySQLAdaptor;
import org.gk.slicing.graph.BatchInserterSink;
import org.gk.slicing.graph.MySQLPreviousSliceReader;
import org.gk.slicing.graph.PreviousSliceReader;
import org.gk.slicing.graph.SliceGraphWriter;
import org.gk.slicing.graph.SlicePostProcessor;
import org.gk.slicing.graph.SourcePropertyReader;
import org.gk.slicing.graph.StorePreviousSliceReader;
import org.reactome.curation.model.SimpleInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.neo4j.core.Neo4jClient;

/**
 * The graph slicing mode: slices the curator graph database into a new graph database, without MySQL. Run through
 * SlicingEngine.main() with sliceTarget=graph (in slicingTool.prop or as --sliceTarget graph on the command line).
 *
 * Steps (the same as GraphDBSliceToRelTool.slice(), on SimpleInstances):
 * <ol>
 * <li>extraction from the curator graph (GraphDBInstanceManager);</li>
 * <li>post-processing (SlicePostProcessor): pathway diagrams, release status, Complex includedLocation, EntitySet
 *     compartments, review status from the previous slice, figure and NegativePrecedingEvent clean-ups;</li>
 * <li>the Release instance; with setReleasedInStableIdentifier, released = true for StableIdentifiers in the slice
 *     (and, after the slice has been written, in the source);</li>
 * <li>graph-only properties copied from the source (SourcePropertyReader);</li>
 * <li>writing the slice (SliceGraphWriter, BatchInserterSink) into slicingGraphDir, which must not exist or be empty.</li>
 * </ol>
 *
 * Properties, in addition to those shared with the relational mode (releaseTopicsFileName, speciesFileName,
 * releaseNumber, releaseDate, lastReleaseDate, cytoscapeJSJsonFolder, failOnCytoscapeConversionError,
 * setReleasedInStableIdentifier, needUpdateTrackers):
 * <ul>
 * <li>slicingGraphDir: the database directory to create;</li>
 * <li>diagramXmlFolder: the diagram XML exported once by DiagramXmlExporter;</li>
 * <li>previousSliceGraphDir (optional): the previous slice as a graph database directory, for the review status
 *     step. If it is not set, the relational previous slice (previousSliceDb*) is used. Either is used only with
 *     needUpdateTrackers=true, as in the relational mode.</li>
 * </ul>
 * The source MySQL database (dbName, ...) and the slice MySQL database (slicingDb*) are not used.
 */
public class GraphDBSliceToGraphTool {
    private static final Logger logger = LoggerFactory.getLogger(GraphDBSliceToGraphTool.class);

    private List<Long> topLevelIds;
    private List<Long> speciesIds;
    private String releaseNumber;
    private String releaseDate;
    private String lastReleaseDate;
    private File cytoscapeDir;
    private File diagramXmlDir;
    private boolean failOnCytoscapeConversionError;
    private boolean setReleasedInStableIdentifier;
    private PreviousSliceReader previousSlice;
    private File sliceGraphDir;

    public static GraphDBSliceToGraphTool fromProperties(Properties props) throws Exception {
        GraphDBSliceToGraphTool tool = new GraphDBSliceToGraphTool();
        tool.topLevelIds = readIds(required(props, "releaseTopicsFileName"));
        tool.speciesIds = readIds(required(props, "speciesFileName"));
        tool.releaseNumber = required(props, "releaseNumber");
        tool.releaseDate = required(props, "releaseDate");
        tool.lastReleaseDate = required(props, "lastReleaseDate");
        String cytoscape = props.getProperty("cytoscapeJSJsonFolder");
        tool.cytoscapeDir = cytoscape == null || cytoscape.trim().isEmpty() ? null : new File(cytoscape.trim());
        tool.diagramXmlDir = new File(required(props, "diagramXmlFolder"));
        if (!tool.diagramXmlDir.isDirectory())
            throw new IllegalArgumentException("diagramXmlFolder is not a directory: " + tool.diagramXmlDir);
        tool.failOnCytoscapeConversionError = "true".equalsIgnoreCase(props.getProperty("failOnCytoscapeConversionError"));
        tool.setReleasedInStableIdentifier = "true".equalsIgnoreCase(props.getProperty("setReleasedInStableIdentifier"));
        tool.sliceGraphDir = new File(required(props, "slicingGraphDir"));
        if ("true".equalsIgnoreCase(props.getProperty("needUpdateTrackers"))) {
            String previousGraphDir = props.getProperty("previousSliceGraphDir");
            if (previousGraphDir != null && !previousGraphDir.trim().isEmpty()) {
                tool.previousSlice = new StorePreviousSliceReader(new File(previousGraphDir.trim()));
            }
            else {
                tool.previousSlice = new MySQLPreviousSliceReader(new MySQLAdaptor(required(props, "previousSliceDbHost"),
                                                                                   required(props, "previousSliceDbName"),
                                                                                   required(props, "previousSliceDbUser"),
                                                                                   required(props, "previousSliceDbPwd"),
                                                                                   Integer.parseInt(required(props, "previousSliceDbPort"))));
            }
        }
        return tool;
    }

    private static String required(Properties props, String name) {
        String value = props.getProperty(name);
        if (value == null || value.trim().isEmpty())
            throw new IllegalArgumentException("Property " + name + " is required for sliceTarget=graph.");
        return value.trim();
    }

    private static List<Long> readIds(String resourceName) throws Exception {
        try (InputStream is = GraphDBSliceToGraphTool.class.getClassLoader().getResourceAsStream(resourceName)) {
            if (is == null)
                throw new IllegalArgumentException("Resource not found: " + resourceName);
            return GraphDBSliceToRelTool.readDbIds(is);
        }
    }

    /**
     * @return what was written
     */
    public SliceGraphWriter.Report slice() throws Exception {
        long start = System.currentTimeMillis();
        logger.info("Graph slicing into " + sliceGraphDir.getAbsolutePath() + ". Top-level pathways: " + topLevelIds);
        // Fail early, before the long extraction, if the target cannot be written
        checkTargetDirectory();

        long time = System.currentTimeMillis();
        GraphDBInstanceManager manager = GraphDBInstanceManager.getInstance();
        manager.setTopLevelIDs(topLevelIds);
        manager.setSpeciesIds(speciesIds);
        manager.extractInstances();
        Map<Long, SimpleInstance> slice = manager.getSliceInstances();
        logger.info("Extraction: " + slice.size() + " instances in " + seconds(time) + " s");

        time = System.currentTimeMillis();
        SlicePostProcessor processor = new SlicePostProcessor(slice);
        CytoscapJSToDiagramXMLConverter[] cytoscapeConverter = {null}; // Created only if needed
        processor.extractPathwayDiagrams(cytoscapeDir, diagramXmlDir, (file, dbId) -> {
            if (cytoscapeConverter[0] == null)
                cytoscapeConverter[0] = new CytoscapJSToDiagramXMLConverter();
            return cytoscapeConverter[0].convert(file, dbId);
        }, failOnCytoscapeConversionError);
        processor.addReleaseStatus(lastReleaseDate);
        processor.fillIncludedLocationForComplex();
        processor.fillAttributeValuesForEntitySets();
        processor.copyReviewStatus(previousSlice);
        processor.cleanUpPathwayFigures();
        processor.cleanUpNegativePrecedingEvents();
        processor.addRelease(Integer.parseInt(releaseNumber), releaseDate);
        List<Long> unreleasedStableIds = new ArrayList<>();
        if (setReleasedInStableIdentifier) {
            for (SimpleInstance inst : slice.values()) {
                if ("StableIdentifier".equals(inst.getSchemaClassName()) && !Boolean.TRUE.equals(inst.getAttribute("released")))
                    unreleasedStableIds.add(inst.getDbId());
            }
            processor.setStableIdReleased();
        }
        logger.info("Post-processing: " + slice.size() + " instances in " + seconds(time) + " s");

        time = System.currentTimeMillis();
        SliceGraphWriter writer = new SliceGraphWriter();
        writer.setCopiedProperties(new SourcePropertyReader(manager.getBean(Neo4jClient.class)).read(slice.keySet()));
        SliceGraphWriter.Report report;
        try (BatchInserterSink sink = new BatchInserterSink(sliceGraphDir, false)) {
            report = writer.write(slice, topLevelIds, sink);
        }
        logger.info("Writing: " + seconds(time) + " s. " + report.summary());

        // As in the relational mode, the source is changed only after the slice has been written
        if (setReleasedInStableIdentifier)
            manager.setReleasedInStableIdentifiers(unreleasedStableIds);
        logger.info("Graph slicing done in " + seconds(start) / 60 + " min: " + sliceGraphDir.getAbsolutePath());
        return report;
    }

    private void checkTargetDirectory() {
        if (!sliceGraphDir.exists())
            return;
        String[] content = sliceGraphDir.list();
        if (content == null || content.length > 0)
            throw new IllegalStateException("slicingGraphDir exists and is not an empty directory: " +
                                            sliceGraphDir.getAbsolutePath() + ". Remove it first or use another one.");
    }

    private static long seconds(long since) {
        return (System.currentTimeMillis() - since) / 1000;
    }
}
