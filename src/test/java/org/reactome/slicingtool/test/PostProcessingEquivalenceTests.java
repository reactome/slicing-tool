package org.reactome.slicingtool.test;

import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.gk.model.GKInstance;
import org.gk.persistence.MySQLAdaptor;
import org.gk.slicing.CytoscapJSToDiagramXMLConverter;
import org.gk.slicing.GraphDBInstanceManager;
import org.gk.slicing.GraphToRelInstanceConvertManager;
import org.gk.slicing.OldPostProcessingRunner;
import org.gk.slicing.graph.DiagramLayoutSource;
import org.gk.slicing.graph.MySQLPreviousSliceReader;
import org.gk.slicing.graph.SlicePostProcessor;
import org.junit.Test;
import org.reactome.curation.model.SimpleInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manual test: checks that each SimpleInstance post-processing step (SlicePostProcessor) gives the same result as
 * the GKInstance step it ports (SlicingEngine), on a real extraction from the local curator graph.
 *
 * One extraction is copied and sent down both paths: (copy -> GKInstance -> old step) and (copy -> new step).
 * After each step, the attributes the step touches are compared for every instance, plus which instances are in
 * the slice. Differences are written to post-processing-diff.txt in the working directory.
 *
 * Needs: the curator graph (.env settings in the environment), the MySQL databases in slicingTool.prop (dbName for
 * the schema, previousSliceDbName for copyReviewStatus) and {@link #CONVERSION_DB_NAME} (or -DconversionDbName=...):
 * an EMPTY relational database with the slicing schema, as a new slice database is in the relational pipeline (the
 * old diagram step looks up drawn objects in it; objects outside the slice must not be found). It can be created
 * with mysqladmin create + the slicingDump.sql, slicingSchema.sql and slicingOntology.sql files that
 * prepareTargetDatabase() writes. Also the one-time diagram XML export (-DdiagramXmlDir=..., default: "xml" next
 * to cytoscapeJSJsonFolder).
 */
public class PostProcessingEquivalenceTests {
    private static final Logger logger = LoggerFactory.getLogger(PostProcessingEquivalenceTests.class);

    private static final List<Long> TOP_LEVEL_IDS = List.of(9612973L, 9909396L); // Autophagy, Circadian clock
    private static final String CONVERSION_DB_NAME = System.getProperty("conversionDbName", "test_graph_slice_empty_20261215");

    private final Map<String, Integer> kind2count = new TreeMap<>();
    private final Map<String, List<String>> kind2examples = new TreeMap<>();

    @Test
    public void testStepsAreEquivalent() throws Exception {
        Properties props = new Properties();
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("slicingTool.prop")) {
            props.load(is);
        }
        // -DtopLevelIds=id1,id2 to slice other pathways
        List<Long> topLevelIds = new ArrayList<>(TOP_LEVEL_IDS);
        if (System.getProperty("topLevelIds") != null) {
            topLevelIds.clear();
            for (String id : System.getProperty("topLevelIds").split(","))
                topLevelIds.add(Long.parseLong(id.trim()));
        }
        logger.info("Top-level pathways: " + topLevelIds);
        GraphDBInstanceManager manager = GraphDBInstanceManager.getInstance();
        manager.setTopLevelIDs(topLevelIds);
        manager.setSpeciesIds(readSpeciesIds());
        manager.extractInstances();
        Map<Long, SimpleInstance> extracted = manager.getSliceInstances();
        logger.info("Extracted " + extracted.size() + " instances");

        // New path
        Map<Long, SimpleInstance> newSlice = copy(extracted);
        SlicePostProcessor processor = new SlicePostProcessor(newSlice);

        // Old path
        MySQLAdaptor conversionDBA = new MySQLAdaptor(props.getProperty("slicingDbHost"), CONVERSION_DB_NAME,
                                                      props.getProperty("slicingDbUser"), props.getProperty("slicingDbPwd"),
                                                      Integer.parseInt(props.getProperty("slicingDbPort")));
        GraphToRelInstanceConvertManager converter = GraphToRelInstanceConvertManager.getInstance();
        converter.setMySQLAdaptor(conversionDBA);
        Map<Long, SimpleInstance> oldInput = copy(extracted);
        for (SimpleInstance inst : oldInput.values())
            converter.convertGraphToRelInstance(inst, oldInput);
        // In the real pipeline the conversion database is a new, empty slice database, so loading an attribute
        // not set by the conversion returns nothing. Same here, without querying the database for it.
        converter.getConvertedInstances().values().forEach(inst -> inst.setIsInflated(true));
        OldPostProcessingRunner old = new OldPostProcessingRunner();
        old.setSliceMap(new HashMap<>(converter.getConvertedInstances()));
        old.setSource(new MySQLAdaptor(props.getProperty("dbHost"), props.getProperty("dbName"),
                                       props.getProperty("dbUser"), props.getProperty("dbPwd"),
                                       Integer.parseInt(props.getProperty("dbPort"))));
        MySQLAdaptor previousSlice = new MySQLAdaptor(props.getProperty("previousSliceDbHost"),
                                                      // -DpreviousSliceDbName=... to use a real previous release
                                                      // (the property file may point at gk_central itself)
                                                      System.getProperty("previousSliceDbName",
                                                                         props.getProperty("previousSliceDbName")),
                                                      props.getProperty("previousSliceDbUser"),
                                                      props.getProperty("previousSliceDbPwd"),
                                                      Integer.parseInt(props.getProperty("previousSliceDbPort")));
        old.setPreviousSlice(previousSlice);
        String lastReleaseDate = props.getProperty("lastReleaseDate");
        old.setLastReleaseDate(lastReleaseDate);

        compare("before post-processing", old.getSliceMap(), newSlice, List.of());

        // Diagrams: the old step reads unedited diagrams' XML from MySQL (sourceDBA), the new one from the
        // one-time export (-DdiagramXmlDir=..., see DiagramXmlExporter). Both read edited ones from the
        // Cytoscape folder.
        String cytoscapeDir = props.getProperty("cytoscapeJSJsonFolder");
        File xmlDir = new File(System.getProperty("diagramXmlDir",
                                                  new File(cytoscapeDir).getParentFile() + "/xml"));
        old.setCytoscapeFolderName(cytoscapeDir);
        old.setTargetDBAField(conversionDBA); // Looks up drawn objects in the converted slice (adaptor cache)
        old.runExtractPathwayDiagrams();
        CytoscapJSToDiagramXMLConverter cytoscapeConverter = new CytoscapJSToDiagramXMLConverter();
        processor.extractPathwayDiagrams(new DiagramLayoutSource(xmlDir, new File(cytoscapeDir)), cytoscapeConverter::convert, false);
        compare("extractPathwayDiagrams", old.getSliceMap(), newSlice,
                List.of("representedPathway", "storedATXML", "width", "height"));

        old.runAddReleaseStatus();
        processor.addReleaseStatus(lastReleaseDate);
        compare("addReleaseStatus", old.getSliceMap(), newSlice, List.of("releaseStatus"));

        old.runFillIncludedLocationForComplex();
        processor.fillIncludedLocationForComplex();
        compare("fillIncludedLocationForComplex", old.getSliceMap(), newSlice, List.of("includedLocation"));

        old.runFillAttributeValuesForEntitySets();
        processor.fillAttributeValuesForEntitySets();
        compare("fillAttributeValuesForEntitySets", old.getSliceMap(), newSlice, List.of("compartment"));

        old.runCopyReviewStatus();
        processor.copyReviewStatus(new MySQLPreviousSliceReader(previousSlice));
        compare("copyReviewStatus", old.getSliceMap(), newSlice, List.of("reviewStatus", "structureModified"));

        old.runCleanUpPathwayFigures();
        processor.cleanUpPathwayFigures();
        compare("cleanUpPathwayFigures", old.getSliceMap(), newSlice, List.of("figure"));

        old.runCleanUpNegativePrecedingEvents();
        processor.cleanUpNegativePrecedingEvents();
        compare("cleanUpNegativePrecedingEvents", old.getSliceMap(), newSlice, List.of("negativePrecedingEvent"));

        StringBuilder summary = new StringBuilder("Old (GKInstance) vs new (SimpleInstance) post-processing:\n");
        if (kind2count.isEmpty())
            summary.append("No differences.\n");
        kind2count.forEach((kind, count) -> summary.append(String.format("%8d  %s%n", count, kind)));
        logger.info(summary.toString());
        try (PrintWriter writer = new PrintWriter(new File("post-processing-diff.txt"))) {
            writer.println(summary);
            kind2examples.forEach((kind, examples) -> {
                writer.println("== " + kind + " (" + kind2count.get(kind) + ")");
                examples.forEach(e -> writer.println("\t" + e));
            });
        }
        assertTrue("See post-processing-diff.txt", kind2count.isEmpty());
    }

    private void compare(String step, Map<Long, GKInstance> oldSlice, Map<Long, SimpleInstance> newSlice,
                         List<String> attributes) throws Exception {
        int before = kind2count.values().stream().mapToInt(Integer::intValue).sum();
        Set<Long> dbIds = new TreeSet<>(oldSlice.keySet());
        dbIds.addAll(newSlice.keySet());
        for (Long dbId : dbIds) {
            GKInstance oldInst = oldSlice.get(dbId);
            SimpleInstance newInst = newSlice.get(dbId);
            if (oldInst == null || newInst == null) {
                record(step + ": instance only in " + (oldInst == null ? "new" : "old"),
                       dbId + " " + (oldInst == null ? newInst.getSchemaClassName() : oldInst.getSchemClass().getName()));
                continue;
            }
            for (String attribute : attributes) {
                Object oldValue = oldInst.getSchemClass().isValidAttribute(attribute) ?
                                  normalize(oldInst.getAttributeValuesList(attribute)) : List.of();
                Object newValue = normalize(newInst.getAttribute(attribute));
                if (attribute.equals("storedATXML")) {
                    // nextId (the next free id for objects added in an editor) is taken from a process-wide
                    // counter when a diagram is regenerated, so it depends on the diagrams processed before.
                    // Both values are valid as long as they are above every id in the diagram.
                    oldValue = String.valueOf(oldValue).replaceFirst("nextId=\"\\d+\"", "nextId=\"\"");
                    newValue = String.valueOf(newValue).replaceFirst("nextId=\"\\d+\"", "nextId=\"\"");
                }
                if (Objects.equals(oldValue, newValue))
                    continue;
                if (attribute.equals("storedATXML")) {
                    // Too long for the summary: write both versions, to be compared with diff
                    File dir = new File("xml-diff");
                    dir.mkdirs();
                    java.nio.file.Files.writeString(new File(dir, dbId + ".old.xml").toPath(), String.valueOf(oldValue));
                    java.nio.file.Files.writeString(new File(dir, dbId + ".new.xml").toPath(), String.valueOf(newValue));
                    record(step + ": " + oldInst.getSchemClass().getName() + "." + attribute,
                           dbId + ": see xml-diff/" + dbId + ".old.xml and .new.xml");
                    continue;
                }
                record(step + ": " + oldInst.getSchemClass().getName() + "." + attribute,
                       dbId + " old=" + oldValue + " new=" + newValue);
            }
        }
        int after = kind2count.values().stream().mapToInt(Integer::intValue).sum();
        logger.info("Compared after " + step + ": " + (after - before) + " differences");
    }

    /** dbIds for instances, values otherwise, always as a list; null and empty are the same. */
    private List<Object> normalize(Object value) {
        List<Object> list = new ArrayList<>();
        if (value == null)
            return list;
        Collection<?> values = value instanceof Collection ? (Collection<?>) value : List.of(value);
        for (Object v : values) {
            if (v instanceof GKInstance)
                list.add(((GKInstance) v).getDBID());
            else if (v instanceof SimpleInstance)
                list.add(((SimpleInstance) v).getDbId());
            else if (v instanceof Integer || v instanceof Long || v instanceof Short)
                list.add(((Number) v).longValue()); // e.g. width: Integer in GKInstance, Long or Integer in SimpleInstance
            else
                list.add(v);
        }
        return list;
    }

    private void record(String kind, String example) {
        kind2count.merge(kind, 1, Integer::sum);
        List<String> examples = kind2examples.computeIfAbsent(kind, k -> new ArrayList<>());
        if (examples.size() < 10)
            examples.add(example);
    }

    /** Copies instances and their attribute maps and lists, so that the two paths don't share anything mutable. */
    private Map<Long, SimpleInstance> copy(Map<Long, SimpleInstance> instances) {
        Map<Long, SimpleInstance> copy = new HashMap<>();
        for (SimpleInstance inst : instances.values()) {
            SimpleInstance clone = new SimpleInstance();
            clone.setDbId(inst.getDbId());
            clone.setDisplayName(inst.getDisplayName());
            clone.setSchemaClassName(inst.getSchemaClassName());
            Map<String, Object> attributes = new HashMap<>();
            if (inst.getAttributes() != null)
                inst.getAttributes().forEach((k, v) -> attributes.put(k, v instanceof List ? new ArrayList<>((List<?>) v) : v));
            clone.setAttributes(attributes);
            copy.put(clone.getDbId(), clone);
        }
        return copy;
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
