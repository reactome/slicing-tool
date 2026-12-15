package org.reactome.slicingtool.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.apache.commons.io.FileUtils;
import org.gk.persistence.DiagramGKBWriter;
import org.gk.render.RenderablePathway;
import org.gk.render.RenderableProtein;
import org.gk.slicing.graph.DiagramLayoutSource;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Unit tests for DiagramLayoutSource.
 */
public class DiagramLayoutSourceTests {
    private File dir;
    private File xmlDir;
    private File cytoscapeDir;

    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("diagram-layout-test").toFile();
        xmlDir = new File(dir, "xml");
        cytoscapeDir = new File(dir, "cytoscape");
        xmlDir.mkdirs();
        cytoscapeDir.mkdirs();
    }

    @After
    public void tearDown() throws Exception {
        FileUtils.deleteDirectory(dir);
    }

    @Test
    public void testWriteAndReadKeepTheExactString() throws Exception {
        // Line endings and non-ASCII text are kept as they are (storedATXML uses \r\n)
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n<Process reactomeDiagramId=\"42\">\r\n" +
                     "  <!-- K⁺/Na⁺, µM -->\r\n</Process>\r\n";
        long bytes = DiagramLayoutSource.writeXml(xmlDir, 42L, xml);
        assertEquals(xml.getBytes(StandardCharsets.UTF_8).length, bytes);
        assertTrue(new File(xmlDir, "42.xml").isFile());

        DiagramLayoutSource source = new DiagramLayoutSource(xmlDir);
        assertTrue(source.hasXml(42L));
        assertEquals(xml, source.readXml(42L));
    }

    @Test
    public void testMissingDiagram() throws Exception {
        DiagramLayoutSource source = new DiagramLayoutSource(xmlDir, cytoscapeDir);
        assertFalse(source.hasXml(7L));
        assertNull(source.readXml(7L));
        assertNull(source.readDiagram(7L));
        assertNull(source.getCytoscapeFile(7L));
    }

    @Test
    public void testCytoscapeFileOnlyWithACytoscapeDirectory() throws Exception {
        Files.writeString(new File(cytoscapeDir, "42.json").toPath(), "{\"elements\": []}");
        assertEquals(new File(cytoscapeDir, "42.json"), new DiagramLayoutSource(xmlDir, cytoscapeDir).getCytoscapeFile(42L));
        // A folder of final XML (e.g. a slice's diagram folder) has no Cytoscape files
        assertNull(new DiagramLayoutSource(xmlDir).getCytoscapeFile(42L));
    }

    @Test
    public void testReadDiagram() throws Exception {
        RenderablePathway diagram = new RenderablePathway();
        RenderableProtein protein = new RenderableProtein();
        protein.setReactomeId(976737L);
        protein.setDisplayName("APCS(20-223)");
        protein.setPosition(975, 77);
        diagram.addComponent(protein);
        DiagramLayoutSource.writeXml(xmlDir, 1011572L, new DiagramGKBWriter().generateXMLString(diagram));

        RenderablePathway read = new DiagramLayoutSource(xmlDir).readDiagram(1011572L);
        assertNotNull(read);
        assertEquals(1, read.getComponents().size());
        assertEquals(Long.valueOf(976737L), ((RenderableProtein) read.getComponents().get(0)).getReactomeId());
    }
}
