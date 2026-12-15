package org.reactome.slicingtool.test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.io.FileUtils;
import org.gk.slicing.graph.BatchInserterSink;
import org.gk.slicing.graph.GraphModelMapper;
import org.gk.slicing.graph.GraphSink;
import org.gk.slicing.graph.SliceGraphWriter;
import org.junit.Test;
import org.neo4j.batchinsert.BatchInserter;
import org.neo4j.batchinsert.BatchInserters;
import org.neo4j.batchinsert.internal.BatchRelationship;
import org.neo4j.graphdb.Label;
import org.neo4j.io.layout.DatabaseLayout;
import org.reactome.curation.model.SimpleInstance;
import org.reactome.server.graph.domain.model.Event;
import org.reactome.server.graph.domain.model.Pathway;
import org.reactome.server.graph.domain.model.TopLevelPathway;
import org.springframework.data.neo4j.core.schema.Relationship;

/**
 * Tests for SliceGraphWriter with an in-memory slice. No database is needed.
 */
public class SliceGraphWriterTests {

    // ---------------------------------------------------------------- GraphModelMapper

    @Test
    public void testLabelsMatchCuratorGraph() {
        GraphModelMapper mapper = new GraphModelMapper();
        // Labels of a Pathway node in the curator graph
        assertEquals(Set.of("DatabaseObject", "Event", "Pathway", "Trackable", "Deletable"),
                     new HashSet<>(mapper.getLabels(Pathway.class)));
        // TopLevelPathway: the Pathway labels plus TopLevelPathway
        assertEquals(Set.of("DatabaseObject", "Event", "Pathway", "Trackable", "Deletable", "TopLevelPathway"),
                     new HashSet<>(mapper.getLabels(TopLevelPathway.class)));
        assertEquals(Set.of("DatabaseObject", "MetaDatabaseObject", "Release"),
                     new HashSet<>(mapper.getLabels(mapper.getModelClass("_Release"))));
    }

    @Test
    public void testRelationshipRules() {
        GraphModelMapper mapper = new GraphModelMapper();
        Map<String, Relationship> rels = mapper.getRelationships(Pathway.class);
        // INCOMING relationships declared on the instance
        assertEquals("inferredTo", GraphModelMapper.getRelationshipType("inferredFrom", rels.get("inferredFrom")));
        assertTrue(GraphModelMapper.isIncoming(rels.get("inferredFrom")));
        assertTrue(GraphModelMapper.isIncoming(rels.get("created")));
        assertTrue(GraphModelMapper.isIncoming(rels.get("modified")));
        assertTrue(GraphModelMapper.isIncoming(rels.get("authored")));
        assertFalse(GraphModelMapper.isIncoming(rels.get("hasEvent")));
        // ReadOnlyProperty reverse view: not written from the Pathway side
        assertFalse(rels.containsKey("pathwayDiagrams"));
        // Plain attributes are not relationships
        assertFalse(rels.containsKey("name"));
        assertFalse(rels.containsKey("releaseDate"));
        assertEquals(mapper.getRelationships(Event.class).keySet().size() <= rels.size(), true);
    }

    @Test
    public void testModelClassAliases() {
        GraphModelMapper mapper = new GraphModelMapper();
        assertEquals("Release", mapper.getModelClass("_Release").getSimpleName());
        assertEquals("ReactionLikeEvent", mapper.getModelClass("ReactionlikeEvent").getSimpleName());
        try {
            mapper.getModelClass("NoSuchClass");
            fail("Expected IllegalArgumentException");
        }
        catch (IllegalArgumentException e) {
            // expected
        }
    }

    // ---------------------------------------------------------------- SliceGraphWriter

    @Test
    public void testNodesAndRelationships() {
        Fixture f = new Fixture();
        RecordingSink sink = new RecordingSink();
        SliceGraphWriter.Report report = new SliceGraphWriter().write(f.instances, List.of(f.pathway.getDbId()), sink);

        assertTrue(report.getErrors().isEmpty());
        assertEquals(f.instances.size(), report.getTotalNodes());

        // Top-level pathway
        RecordingSink.Node pathway = sink.node(f.pathway.getDbId());
        assertTrue(pathway.labels.contains("TopLevelPathway"));
        assertTrue(pathway.labels.contains("Pathway"));
        assertEquals("TopLevelPathway", pathway.properties.get("schemaClass"));
        assertArrayEquals(new String[] {"Test pathway"}, (String[]) pathway.properties.get("name"));
        assertEquals("R-HSA-1", pathway.properties.get("stId"));
        assertEquals("R-HSA-1.2", pathway.properties.get("stIdVersion"));
        assertEquals("Homo sapiens", pathway.properties.get("speciesName"));
        assertEquals(Boolean.FALSE, pathway.properties.get("isInDisease"));
        assertEquals(Boolean.FALSE, pathway.properties.get("isInferred"));
        assertEquals(Boolean.TRUE, pathway.properties.get("hasDiagram"));
        assertEquals(800L, pathway.properties.get("diagramWidth"));
        assertEquals(Boolean.TRUE, pathway.properties.get("doRelease"));
        assertEquals(Long.valueOf(1L), pathway.properties.get("dbId"));
        // Not a relationship and not a property
        assertFalse(pathway.properties.containsKey("hasEvent"));

        // Reaction: input with stoichiometry 2 for the EWAS
        List<RecordingSink.Rel> inputs = sink.outgoing(f.reaction.getDbId(), "input");
        assertEquals(2, inputs.size());
        RecordingSink.Rel ewasInput = inputs.get(0);
        assertEquals(sink.nodeId(f.ewas.getDbId()), ewasInput.to);
        assertEquals(2, ewasInput.properties.get("stoichiometry"));
        assertEquals(0, ewasInput.properties.get("order"));
        RecordingSink.Rel smallInput = inputs.get(1);
        assertEquals(sink.nodeId(f.atp.getDbId()), smallInput.to);
        assertEquals(1, smallInput.properties.get("stoichiometry"));
        assertEquals(1, smallInput.properties.get("order"));

        // hasEvent from the pathway
        assertEquals(1, sink.outgoing(f.pathway.getDbId(), "hasEvent").size());

        // INCOMING: created points from the InstanceEdit to the instance
        List<RecordingSink.Rel> created = sink.outgoing(f.ie.getDbId(), "created");
        assertEquals(1, created.size());
        assertEquals(sink.nodeId(f.reaction.getDbId()), created.get(0).to);
        assertTrue(sink.outgoing(f.reaction.getDbId(), "created").isEmpty());

        // modified: only the latest InstanceEdit
        List<RecordingSink.Rel> modified = sink.incoming(f.pathway.getDbId(), "modified");
        assertEquals(1, modified.size());
        assertEquals(sink.nodeId(f.ie2.getDbId()), modified.get(0).from);

        // reverseReaction: both reactions point to each other, so one edge each way (the reader
        // follows OUTGOING edges only)
        assertEquals(1, sink.outgoing(f.reaction.getDbId(), "reverseReaction").size());
        assertEquals(1, sink.outgoing(f.reverse.getDbId(), "reverseReaction").size());

        // inferredTo declared from both ends (inferredFrom INCOMING, orthologousEvent OUTGOING): one edge
        assertEquals(1, report.getRelationshipCounts().get("inferredTo").intValue());
        List<RecordingSink.Rel> inferredTo = sink.outgoing(f.reverse.getDbId(), "inferredTo");
        assertEquals(1, inferredTo.size());
        assertEquals(sink.nodeId(f.reaction.getDbId()), inferredTo.get(0).to);

        // Derived properties
        RecordingSink.Node atp = sink.node(f.atpRef.getDbId());
        assertEquals(Boolean.TRUE, atp.properties.get("trivial"));
        assertEquals("ChEBI", atp.properties.get("databaseName"));
        assertEquals("https://www.ebi.ac.uk/chebi/searchId.do?chebiId=15422", atp.properties.get("url"));
        assertEquals("ReferenceMolecule", sink.node(f.atp.getDbId()).properties.get("referenceType"));
        assertEquals("9606", sink.node(f.human.getDbId()).properties.get("taxId"));
        assertEquals("Doe, J", sink.node(f.person.getDbId()).properties.get("displayName"));
        // Integer attribute values are stored as Long
        assertEquals(42L, sink.node(f.literature.getDbId()).properties.get("volume"));
    }

    @Test
    public void testMissingReferenceFails() {
        Fixture f = new Fixture();
        f.instances.remove(f.atp.getDbId());
        try {
            new SliceGraphWriter().write(f.instances, List.of(f.pathway.getDbId()), new RecordingSink());
            fail("Expected IllegalStateException for a reference outside the slice");
        }
        catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(f.reaction.getDbId() + ".input -> " + f.atp.getDbId()));
        }
    }

    @Test
    public void testMissingReferenceSkippedWhenAllowed() {
        Fixture f = new Fixture();
        f.instances.remove(f.atp.getDbId());
        RecordingSink sink = new RecordingSink();
        SliceGraphWriter writer = new SliceGraphWriter();
        writer.setFailOnMissingReference(false);
        SliceGraphWriter.Report report = writer.write(f.instances, List.of(f.pathway.getDbId()), sink);
        assertEquals(1, report.getMissingReferences().size());
        assertEquals(1, sink.outgoing(f.reaction.getDbId(), "input").size());
    }

    @Test
    public void testCopiedProperties() {
        Fixture f = new Fixture();
        RecordingSink sink = new RecordingSink();
        SliceGraphWriter writer = new SliceGraphWriter();
        Map<Long, Map<String, Object>> copied = new HashMap<>();
        copied.put(f.atpRef.getDbId(), Map.of("moleculeType", "Chemical",
                                              "trivial", Boolean.FALSE)); // Derived in the slice: ignored
        copied.put(f.pathway.getDbId(), Map.of("name", List.of("Stale name"))); // Attribute in the slice: ignored
        copied.put(999L, Map.of("moleculeType", "Protein")); // Not in the slice: ignored
        writer.setCopiedProperties(copied);
        SliceGraphWriter.Report report = writer.write(f.instances, List.of(f.pathway.getDbId()), sink);

        assertEquals(f.instances.size(), report.getTotalNodes());
        RecordingSink.Node atpRef = sink.node(f.atpRef.getDbId());
        assertEquals("Chemical", atpRef.properties.get("moleculeType"));
        assertEquals(Boolean.TRUE, atpRef.properties.get("trivial"));
        assertArrayEquals(new String[] {"Test pathway"}, (String[]) sink.node(f.pathway.getDbId()).properties.get("name"));
        assertNull(sink.node(f.ewas.getDbId()).properties.get("moleculeType"));
    }

    @Test
    public void testSourceTopLevelPathwayNotTopLevelInSlice() {
        Fixture f = new Fixture();
        f.pathway.setSchemaClassName("TopLevelPathway"); // As stored in the curator graph
        RecordingSink sink = new RecordingSink();
        new SliceGraphWriter().write(f.instances, List.of(), sink);
        RecordingSink.Node pathway = sink.node(f.pathway.getDbId());
        assertEquals("Pathway", pathway.properties.get("schemaClass"));
        assertFalse(pathway.labels.contains("TopLevelPathway"));
    }

    @Test
    public void testBatchInserterRoundTrip() throws Exception {
        Fixture f = new Fixture();
        File dir = Files.createTempDirectory("slice-graph-test").toFile();
        try {
            SliceGraphWriter.Report report;
            try (BatchInserterSink sink = new BatchInserterSink(new File(dir, "slice.db"), false)) {
                report = new SliceGraphWriter().write(f.instances, List.of(f.pathway.getDbId()), sink);
            }
            // Read the store back
            BatchInserter inserter = BatchInserters.inserter(DatabaseLayout.ofFlat(new File(dir, "slice.db").toPath()));
            try {
                Map<Long, Long> dbId2node = new HashMap<>();
                int relationships = 0;
                for (long node = 0; inserter.nodeExists(node); node++) {
                    Map<String, Object> props = inserter.getNodeProperties(node);
                    dbId2node.put(((Number) props.get("dbId")).longValue(), node);
                }
                assertEquals(f.instances.size(), dbId2node.size());
                long reactionNode = dbId2node.get(f.reaction.getDbId());
                Set<String> labels = new HashSet<>();
                for (Label label : inserter.getNodeLabels(reactionNode))
                    labels.add(label.name());
                assertTrue(labels.containsAll(Set.of("DatabaseObject", "Event", "ReactionLikeEvent", "Reaction")));
                for (long node : dbId2node.values()) {
                    for (BatchRelationship rel : inserter.getRelationships(node)) {
                        if (rel.getStartNode() == node)
                            relationships++;
                    }
                }
                assertEquals(report.getTotalRelationships(), relationships);
                int ewasStoichiometry = -1;
                for (BatchRelationship rel : inserter.getRelationships(reactionNode)) {
                    if (rel.getType().name().equals("input") && rel.getEndNode() == dbId2node.get(f.ewas.getDbId()))
                        ewasStoichiometry = ((Number) inserter.getRelationshipProperties(rel.getId()).get("stoichiometry")).intValue();
                }
                assertEquals(2, ewasStoichiometry);
            }
            finally {
                inserter.shutdown();
            }
        }
        finally {
            FileUtils.deleteDirectory(dir);
        }
    }

    @Test
    public void testBatchInserterSinkRefusesNonEmptyDirectory() throws Exception {
        File dir = Files.createTempDirectory("slice-graph-test").toFile();
        try {
            Files.writeString(new File(dir, "something.txt").toPath(), "keep me");
            try {
                new BatchInserterSink(dir, false);
                fail("Expected an IOException for a non-empty directory");
            }
            catch (java.io.IOException e) {
                assertTrue(new File(dir, "something.txt").exists());
            }
        }
        finally {
            FileUtils.deleteDirectory(dir);
        }
    }

    // ---------------------------------------------------------------- Fixture

    private static SimpleInstance inst(long dbId, String cls, String displayName) {
        SimpleInstance inst = new SimpleInstance();
        inst.setDbId(dbId);
        inst.setSchemaClassName(cls);
        inst.setDisplayName(displayName);
        inst.setAttributes(new HashMap<>());
        return inst;
    }

    /** A shell, as returned by the extraction for referenced instances. */
    private static SimpleInstance shell(SimpleInstance inst) {
        SimpleInstance shell = new SimpleInstance();
        shell.setDbId(inst.getDbId());
        shell.setSchemaClassName(inst.getSchemaClassName());
        shell.setDisplayName(inst.getDisplayName());
        return shell;
    }

    private static class Fixture {
        final Map<Long, SimpleInstance> instances = new HashMap<>();
        final SimpleInstance pathway = add(inst(1L, "Pathway", "Test pathway"));
        final SimpleInstance reaction = add(inst(2L, "Reaction", "Test reaction"));
        final SimpleInstance reverse = add(inst(3L, "Reaction", "Reverse reaction"));
        final SimpleInstance ewas = add(inst(4L, "EntityWithAccessionedSequence", "TP53 [cytosol]"));
        final SimpleInstance atp = add(inst(5L, "SimpleEntity", "ATP [cytosol]"));
        final SimpleInstance atpRef = add(inst(6L, "ReferenceMolecule", "ATP [ChEBI:15422]"));
        final SimpleInstance chebi = add(inst(7L, "ReferenceDatabase", "ChEBI"));
        final SimpleInstance human = add(inst(8L, "Species", "Homo sapiens"));
        final SimpleInstance taxonRef = add(inst(9L, "DatabaseIdentifier", "NCBI_taxonomy:9606"));
        final SimpleInstance ie = add(inst(10L, "InstanceEdit", "Doe, J, 2020-01-01"));
        final SimpleInstance ie2 = add(inst(11L, "InstanceEdit", "Doe, J, 2021-01-01"));
        final SimpleInstance person = add(inst(12L, "Person", "Doe, John"));
        final SimpleInstance stId = add(inst(13L, "StableIdentifier", "R-HSA-1.2"));
        final SimpleInstance diagram = add(inst(14L, "PathwayDiagram", "Diagram of Test pathway"));
        final SimpleInstance literature = add(inst(15L, "LiteratureReference", "A paper"));

        Fixture() {
            pathway.setAttribute("name", List.of("Test pathway"));
            pathway.setAttribute("doRelease", Boolean.TRUE);
            pathway.setAttribute("hasEvent", List.of(shell(reaction)));
            pathway.setAttribute("species", List.of(shell(human)));
            pathway.setAttribute("stableIdentifier", shell(stId));
            pathway.setAttribute("modified", List.of(shell(ie), shell(ie2)));
            pathway.setAttribute("literatureReference", List.of(shell(literature)));

            reaction.setAttribute("input", List.of(shell(ewas), shell(ewas), shell(atp)));
            reaction.setAttribute("created", shell(ie));
            reaction.setAttribute("reverseReaction", shell(reverse));
            reaction.setAttribute("species", List.of(shell(human)));
            reverse.setAttribute("reverseReaction", shell(reaction));
            // The same inferredTo edge (reverse -> reaction) declared from both ends
            reaction.setAttribute("inferredFrom", List.of(shell(reverse)));
            reverse.setAttribute("orthologousEvent", List.of(shell(reaction)));

            ewas.setAttribute("species", shell(human));
            atp.setAttribute("referenceEntity", shell(atpRef));
            atpRef.setAttribute("identifier", "15422");
            atpRef.setAttribute("referenceDatabase", shell(chebi));
            chebi.setAttribute("accessUrl", "https://www.ebi.ac.uk/chebi/searchId.do?chebiId=###ID###");

            human.setAttribute("crossReference", List.of(shell(taxonRef)));
            taxonRef.setAttribute("identifier", "9606");

            ie.setAttribute("dateTime", "2020-01-01 10:00:00");
            ie.setAttribute("author", List.of(shell(person)));
            ie2.setAttribute("dateTime", "2021-01-01 10:00:00");
            person.setAttribute("surname", "Doe");
            person.setAttribute("firstname", "John");
            person.setAttribute("initial", "J");

            stId.setAttribute("identifier", "R-HSA-1");
            stId.setAttribute("identifierVersion", "2");

            diagram.setAttribute("representedPathway", List.of(shell(pathway)));
            diagram.setAttribute("width", 800);
            diagram.setAttribute("height", 600);

            literature.setAttribute("volume", 42); // Integer from the extraction
        }

        private SimpleInstance add(SimpleInstance inst) {
            instances.put(inst.getDbId(), inst);
            return inst;
        }
    }

    // ---------------------------------------------------------------- RecordingSink

    private static class RecordingSink implements GraphSink {
        static class Node {
            long id;
            Map<String, Object> properties;
            List<String> labels;
        }

        static class Rel {
            long from;
            long to;
            String type;
            Map<String, Object> properties;
        }

        final List<Node> nodes = new ArrayList<>();
        final List<Rel> rels = new ArrayList<>();
        final Map<Long, Node> dbId2node = new HashMap<>();

        @Override
        public long createNode(Map<String, Object> properties, Collection<String> labels) {
            Node node = new Node();
            node.id = nodes.size();
            node.properties = properties;
            node.labels = new ArrayList<>(labels);
            nodes.add(node);
            dbId2node.put((Long) properties.get("dbId"), node);
            return node.id;
        }

        @Override
        public void createRelationship(long fromNode, long toNode, String type, Map<String, Object> properties) {
            Rel rel = new Rel();
            rel.from = fromNode;
            rel.to = toNode;
            rel.type = type;
            rel.properties = properties;
            rels.add(rel);
        }

        @Override
        public void createUniqueConstraint(String label, String property) {
        }

        @Override
        public void createIndex(String label, String property) {
        }

        @Override
        public void close() {
        }

        Node node(Long dbId) {
            Node node = dbId2node.get(dbId);
            if (node == null)
                fail("No node for dbId " + dbId);
            return node;
        }

        long nodeId(Long dbId) {
            return node(dbId).id;
        }

        List<Rel> outgoing(Long dbId, String type) {
            long id = nodeId(dbId);
            List<Rel> list = new ArrayList<>();
            for (Rel rel : rels)
                if (rel.from == id && rel.type.equals(type))
                    list.add(rel);
            list.sort((a, b) -> Integer.compare((Integer) a.properties.get("order"), (Integer) b.properties.get("order")));
            return list;
        }

        List<Rel> incoming(Long dbId, String type) {
            long id = nodeId(dbId);
            List<Rel> list = new ArrayList<>();
            for (Rel rel : rels)
                if (rel.to == id && rel.type.equals(type))
                    list.add(rel);
            return list;
        }
    }
}
