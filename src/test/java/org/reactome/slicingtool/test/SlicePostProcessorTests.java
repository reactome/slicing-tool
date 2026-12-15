package org.reactome.slicingtool.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.gk.slicing.graph.PreviousSliceReader;
import org.gk.slicing.graph.SlicePostProcessor;
import org.junit.Test;
import org.reactome.curation.model.SimpleInstance;

/**
 * Unit tests for SlicePostProcessor with an in-memory slice.
 */
public class SlicePostProcessorTests {

    private final Map<Long, SimpleInstance> slice = new HashMap<>();

    private SimpleInstance add(long dbId, String cls, String displayName) {
        SimpleInstance inst = new SimpleInstance();
        inst.setDbId(dbId);
        inst.setSchemaClassName(cls);
        inst.setDisplayName(displayName);
        inst.setAttributes(new HashMap<>());
        slice.put(dbId, inst);
        return inst;
    }

    private static SimpleInstance shell(SimpleInstance inst) {
        SimpleInstance shell = new SimpleInstance();
        shell.setDbId(inst.getDbId());
        shell.setSchemaClassName(inst.getSchemaClassName());
        shell.setDisplayName(inst.getDisplayName());
        return shell;
    }

    private static List<SimpleInstance> shells(SimpleInstance... instances) {
        return java.util.Arrays.stream(instances).map(SlicePostProcessorTests::shell).collect(Collectors.toList());
    }

    private static List<Long> ids(SimpleInstance inst, String attribute) {
        Object value = inst.getAttribute(attribute);
        if (value == null)
            return List.of();
        List<?> list = value instanceof List ? (List<?>) value : List.of(value);
        return list.stream().map(v -> ((SimpleInstance) v).getDbId()).collect(Collectors.toList());
    }

    @Test
    public void testAddReleaseStatus() throws Exception {
        SimpleInstance top = add(1, "TopLevelPathway", "Top");
        SimpleInstance sub = add(2, "Pathway", "Sub");
        SimpleInstance other = add(3, "Pathway", "Other");
        SimpleInstance newReaction = add(4, "Reaction", "New reaction");
        SimpleInstance oldReaction = add(5, "Reaction", "Old reaction");
        top.setAttribute("hasEvent", shells(sub, other));
        sub.setAttribute("hasEvent", shells(newReaction));
        other.setAttribute("hasEvent", shells(oldReaction));
        newReaction.setAttribute("releaseDate", "2026-03-20");
        oldReaction.setAttribute("releaseDate", "2020-01-01");
        oldReaction.setAttribute("releaseStatus", "NEW"); // Stale value: removed
        other.setAttribute("releaseDate", "2026-03-15"); // Same day as the last release: not NEW

        new SlicePostProcessor(slice).addReleaseStatus("2026-03-15");

        assertEquals("NEW", newReaction.getAttribute("releaseStatus"));
        assertEquals("UPDATED", sub.getAttribute("releaseStatus"));
        assertEquals("UPDATED", top.getAttribute("releaseStatus"));
        assertNull(other.getAttribute("releaseStatus"));
        assertNull(oldReaction.getAttribute("releaseStatus"));
    }

    @Test
    public void testFillIncludedLocationForComplex() {
        SimpleInstance cytosol = add(100, "Compartment", "cytosol");
        SimpleInstance nucleus = add(101, "Compartment", "nucleus");
        SimpleInstance er = add(102, "Compartment", "endoplasmic reticulum");
        SimpleInstance complex = add(1, "Complex", "C1");
        SimpleInstance inner = add(2, "Complex", "C2");
        SimpleInstance e1 = add(3, "EntityWithAccessionedSequence", "E1");
        SimpleInstance e2 = add(4, "EntityWithAccessionedSequence", "E2");
        complex.setAttribute("compartment", shells(cytosol));
        complex.setAttribute("hasComponent", shells(inner, e1, e1));
        inner.setAttribute("hasComponent", shells(e2));
        inner.setAttribute("compartment", shells(er));
        e1.setAttribute("compartment", shells(cytosol));
        e2.setAttribute("compartment", shells(nucleus));

        new SlicePostProcessor(slice).fillIncludedLocationForComplex();

        // Components at any depth, minus the Complex's own compartment, sorted by displayName
        assertEquals(List.of(er.getDbId(), nucleus.getDbId()), ids(complex, "includedLocation"));
        assertEquals(List.of(nucleus.getDbId()), ids(inner, "includedLocation"));
    }

    @Test
    public void testFillAttributeValuesForEntitySets() {
        SimpleInstance cytosol = add(100, "Compartment", "cytosol");
        SimpleInstance nucleus = add(101, "Compartment", "nucleus");
        SimpleInstance er = add(102, "Compartment", "endoplasmic reticulum");
        SimpleInstance set = add(1, "DefinedSet", "S1");
        SimpleInstance nested = add(2, "CandidateSet", "S2");
        SimpleInstance e1 = add(3, "EntityWithAccessionedSequence", "E1");
        SimpleInstance e2 = add(4, "EntityWithAccessionedSequence", "E2");
        set.setAttribute("compartment", shells(er)); // Replaced
        set.setAttribute("hasMember", shells(e1, nested));
        nested.setAttribute("hasCandidate", shells(e2));
        nested.setAttribute("compartment", shells(er)); // Replaced, but read as before the step by S1
        e1.setAttribute("compartment", shells(cytosol));
        e2.setAttribute("compartment", shells(nucleus));

        new SlicePostProcessor(slice).fillAttributeValuesForEntitySets();

        assertEquals(List.of(cytosol.getDbId(), er.getDbId(), nucleus.getDbId()), ids(set, "compartment"));
        assertEquals(List.of(nucleus.getDbId()), ids(nested, "compartment"));
    }

    @Test
    public void testCopyReviewStatus() throws Exception {
        SimpleInstance five = add(200, "ReviewStatus", "five stars");
        SimpleInstance three = add(201, "ReviewStatus", "three stars");
        SimpleInstance ie1 = add(300, "InstanceEdit", "IE 1");
        SimpleInstance ie2 = add(301, "InstanceEdit", "IE 2");
        SimpleInstance r1 = add(10, "Reaction", "R1");
        SimpleInstance r2 = add(11, "Reaction", "R2");
        SimpleInstance unchanged = add(1, "Pathway", "Unchanged");
        SimpleInstance changed = add(2, "Pathway", "Changed");
        SimpleInstance alreadyFive = add(3, "Pathway", "Five");
        for (SimpleInstance p : List.of(unchanged, changed, alreadyFive)) {
            p.setAttribute("hasEvent", shells(r1, r2));
            p.setAttribute("reviewStatus", shell(three));
            p.setAttribute("structureModified", shells(ie1, ie2));
        }
        changed.setAttribute("hasEvent", shells(r2, r1)); // Same events, different order: counts as changed
        alreadyFive.setAttribute("reviewStatus", shell(five));

        PreviousSliceReader previous = dbId -> new PreviousSliceReader.PriorPathway(List.of(10L, 11L), "five stars", Set.of(300L));
        List<SimpleInstance> updated = new SlicePostProcessor(slice).copyReviewStatus(previous);

        assertEquals(List.of(unchanged), updated);
        assertEquals(List.of(five.getDbId()), ids(unchanged, "reviewStatus"));
        assertEquals(List.of(ie1.getDbId()), ids(unchanged, "structureModified"));
        assertEquals(List.of(three.getDbId()), ids(changed, "reviewStatus"));
        assertEquals(List.of(ie1.getDbId(), ie2.getDbId()), ids(changed, "structureModified"));
    }

    @Test
    public void testStorePreviousSliceReader() throws Exception {
        SimpleInstance four = add(200, "ReviewStatus", "four stars");
        SimpleInstance ie1 = add(300, "InstanceEdit", "IE 1");
        SimpleInstance ie2 = add(301, "InstanceEdit", "IE 2");
        SimpleInstance r1 = add(10, "Reaction", "R1");
        SimpleInstance r2 = add(11, "Reaction", "R2");
        SimpleInstance r3 = add(12, "Reaction", "R3");
        SimpleInstance pathway = add(1, "Pathway", "P");
        SimpleInstance top = add(2, "Pathway", "Top");
        pathway.setAttribute("hasEvent", shells(r2, r1, r3)); // Order matters
        pathway.setAttribute("reviewStatus", shell(four));
        pathway.setAttribute("structureModified", shells(ie1, ie2));
        top.setAttribute("hasEvent", shells(pathway));
        java.io.File dir = java.nio.file.Files.createTempDirectory("previous-slice-test").toFile();
        try {
            java.io.File dbDir = new java.io.File(dir, "slice.db");
            try (org.gk.slicing.graph.BatchInserterSink sink = new org.gk.slicing.graph.BatchInserterSink(dbDir, false)) {
                new org.gk.slicing.graph.SliceGraphWriter().write(slice, List.of(top.getDbId()), sink);
            }
            PreviousSliceReader reader = new org.gk.slicing.graph.StorePreviousSliceReader(dbDir);
            PreviousSliceReader.PriorPathway prior = reader.fetchPathway(pathway.getDbId());
            assertEquals(List.of(11L, 10L, 12L), prior.hasEventIds);
            assertEquals("four stars", prior.reviewStatus);
            assertEquals(Set.of(300L, 301L), prior.structureModifiedIds);
            // A TopLevelPathway is a Pathway too
            PreviousSliceReader.PriorPathway priorTop = reader.fetchPathway(top.getDbId());
            assertEquals(List.of(1L), priorTop.hasEventIds);
            assertNull(priorTop.reviewStatus);
            assertNull(reader.fetchPathway(r1.getDbId()));
        }
        finally {
            org.apache.commons.io.FileUtils.deleteDirectory(dir);
        }
    }

    @Test
    public void testCleanUps() {
        SimpleInstance pathway = add(1, "Pathway", "P");
        SimpleInstance f1 = add(2, "Figure", "F1");
        SimpleInstance f2 = add(3, "Figure", "F2");
        pathway.setAttribute("figure", shells(f1, f2));
        SimpleInstance reaction = add(4, "Reaction", "R");
        SimpleInstance goodNpe = add(5, "NegativePrecedingEvent", "good");
        SimpleInstance emptyNpe = add(6, "NegativePrecedingEvent", "empty");
        goodNpe.setAttribute("precedingEvent", shells(reaction));
        reaction.setAttribute("negativePrecedingEvent", shells(goodNpe, emptyNpe));

        SlicePostProcessor processor = new SlicePostProcessor(slice);
        processor.cleanUpPathwayFigures();
        processor.cleanUpNegativePrecedingEvents();

        assertEquals(List.of(f1.getDbId()), ids(pathway, "figure"));
        assertEquals(List.of(goodNpe.getDbId()), ids(reaction, "negativePrecedingEvent"));
        assertFalse(slice.containsKey(emptyNpe.getDbId()));
        assertTrue(slice.containsKey(goodNpe.getDbId()));
    }

    @Test
    public void testReleaseAndStableIds() {
        add(10, "Pathway", "P");
        SimpleInstance stId = add(20, "StableIdentifier", "R-HSA-10.1");
        SlicePostProcessor processor = new SlicePostProcessor(slice);
        SimpleInstance release = processor.addRelease(97, "2026-04-02");
        processor.setStableIdReleased();

        assertEquals(Long.valueOf(21L), release.getDbId());
        assertEquals("97 on 2026-04-02", release.getDisplayName());
        assertEquals(97, release.getAttribute("releaseNumber"));
        assertTrue(slice.containsKey(21L));
        assertEquals(Boolean.TRUE, stId.getAttribute("released"));
    }
}
