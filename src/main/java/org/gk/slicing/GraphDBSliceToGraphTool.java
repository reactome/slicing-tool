package org.gk.slicing;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import org.gk.persistence.MySQLAdaptor;
import org.gk.slicing.graph.BatchInserterSink;
import org.gk.slicing.graph.DiagramLayoutSource;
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
 * <li>writing the slice (SliceGraphWriter, BatchInserterSink) into slicingGraphDir, which must not exist or be empty;</li>
 * <li>then the diagram XML, as &lt;PathwayDiagram dbId&gt;.xml files, into slicingDiagramDir. The XML is not
 *     stored in the graph, to keep it as thin as the production graph, which has no diagram XML either.</li>
 * </ol>
 *
 * Properties, in addition to those shared with the relational mode (releaseTopicsFileName, speciesFileName,
 * releaseNumber, releaseDate, lastReleaseDate, cytoscapeJSJsonFolder, failOnCytoscapeConversionError,
 * setReleasedInStableIdentifier, and defaultPersonId, required with setReleasedInStableIdentifier=true for the
 * InstanceEdit of the commits to the curator graph):
 * <ul>
 * <li>slicingGraphDir: the database directory to create;</li>
 * <li>slicingDiagramDir: the directory for the slice's diagram XML files (must not exist or be empty);</li>
 * <li>diagramXmlFolder: the diagram XML exported once by DiagramXmlExporter;</li>
 * <li>previousSliceGraphDir (optional): the previous slice as a graph database directory, for the review status
 *     step. If it is not set, the relational previous slice (previousSliceDb*) is used if previousSliceDbName is
 *     set; otherwise no review status is copied. needUpdateTrackers is not used in graph mode.</li>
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
    private File sliceDiagramDir;
    // Person for the InstanceEdit created when StableIdentifiers are set released in the curator graph
    private Long defaultPersonId;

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
        // Checked here, before the long extraction, rather than when the commits fail at the end
        if (tool.setReleasedInStableIdentifier)
            tool.defaultPersonId = Long.valueOf(required(props, "defaultPersonId"));
        tool.sliceGraphDir = new File(required(props, "slicingGraphDir"));
        tool.sliceDiagramDir = new File(required(props, "slicingDiagramDir"));
        // The previous slice, for the review status step: used whenever one is configured (needUpdateTrackers,
        // which the relational mode still requires for it, plays no part here: UpdateTrackers are not created).
        String previousGraphDir = props.getProperty("previousSliceGraphDir");
        String previousDbName = props.getProperty("previousSliceDbName");
        if (previousGraphDir != null && !previousGraphDir.trim().isEmpty()) {
            tool.previousSlice = new StorePreviousSliceReader(new File(previousGraphDir.trim()));
        }
        else if (previousDbName != null && !previousDbName.trim().isEmpty()) {
            tool.previousSlice = new MySQLPreviousSliceReader(new MySQLAdaptor(required(props, "previousSliceDbHost"),
                                                                               previousDbName.trim(),
                                                                               required(props, "previousSliceDbUser"),
                                                                               required(props, "previousSliceDbPwd"),
                                                                               Integer.parseInt(required(props, "previousSliceDbPort"))));
        }
        else {
            logger.warn("No previous slice configured (previousSliceGraphDir or previousSliceDbName): " +
                        "review statuses will not be copied from it.");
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
        // Fail early, before the long extraction, if the targets cannot be written
        checkEmptyDirectory(sliceGraphDir, "slicingGraphDir");
        checkEmptyDirectory(sliceDiagramDir, "slicingDiagramDir");

        long time = System.currentTimeMillis();
        GraphDBInstanceManager manager = GraphDBInstanceManager.getInstance();
        manager.setTopLevelIDs(topLevelIds);
        manager.setSpeciesIds(speciesIds);
        manager.setDefaultPersonId(defaultPersonId);
        manager.extractInstances();
        Map<Long, SimpleInstance> slice = manager.getSliceInstances();
        logger.info("Extraction: " + slice.size() + " instances in " + seconds(time) + " s");

        time = System.currentTimeMillis();
        SlicePostProcessor processor = new SlicePostProcessor(slice);
        CytoscapJSToDiagramXMLConverter[] cytoscapeConverter = {null}; // Created only if needed
        processor.extractPathwayDiagrams(new DiagramLayoutSource(diagramXmlDir, cytoscapeDir), (file, dbId) -> {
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

        // The diagram XML goes into files, not into the graph
        Map<Long, String> diagramXmls = takeDiagramXmls(slice);

        time = System.currentTimeMillis();
        SliceGraphWriter writer = new SliceGraphWriter();
        writer.setCopiedProperties(new SourcePropertyReader(manager.getBean(Neo4jClient.class)).read(slice.keySet()));
        SliceGraphWriter.Report report;
        try (BatchInserterSink sink = new BatchInserterSink(sliceGraphDir, false)) {
            report = writer.write(slice, topLevelIds, sink);
        }
        logger.info("Writing: " + seconds(time) + " s. " + report.summary());
        writeDiagramXmls(diagramXmls);

        // As in the relational mode, the source is changed only after the slice has been written
        if (setReleasedInStableIdentifier)
            manager.setReleasedInStableIdentifiers(unreleasedStableIds);
        logger.info("Graph slicing done in " + seconds(start) / 60 + " min: " + sliceGraphDir.getAbsolutePath());
        return report;
    }

    /**
     * Removes the storedATXML attribute (set by SlicePostProcessor.extractPathwayDiagrams()) from the PathwayDiagrams
     * in the slice, so that it is not written into the graph.
     * @return PathwayDiagram dbId -> diagram XML
     */
    static Map<Long, String> takeDiagramXmls(Map<Long, SimpleInstance> slice) {
        Map<Long, String> xmls = new TreeMap<>();
        for (SimpleInstance inst : slice.values()) {
            if (!"PathwayDiagram".equals(inst.getSchemaClassName()) || inst.getAttributes() == null)
                continue;
            Object xml = inst.getAttributes().remove("storedATXML");
            if (xml != null)
                xmls.put(inst.getDbId(), xml.toString());
            else
                logger.error("PathwayDiagram " + inst.getDbId() + " has no diagram XML.");
        }
        return xmls;
    }

    private void writeDiagramXmls(Map<Long, String> xmls) throws IOException {
        if (!sliceDiagramDir.exists() && !sliceDiagramDir.mkdirs())
            throw new IOException("Cannot create " + sliceDiagramDir.getAbsolutePath());
        long bytes = 0;
        for (Map.Entry<Long, String> entry : xmls.entrySet())
            bytes += DiagramLayoutSource.writeXml(sliceDiagramDir, entry.getKey(), entry.getValue());
        logger.info("Wrote " + xmls.size() + " diagram XML files (" + bytes / 1024 + " KB) into " +
                    sliceDiagramDir.getAbsolutePath());
    }

    private static void checkEmptyDirectory(File dir, String property) {
        if (!dir.exists())
            return;
        String[] content = dir.list();
        if (content == null || content.length > 0)
            throw new IllegalStateException(property + " exists and is not an empty directory: " +
                                            dir.getAbsolutePath() + ". Remove it first or use another one.");
    }

    private static long seconds(long since) {
        return (System.currentTimeMillis() - since) / 1000;
    }
}
