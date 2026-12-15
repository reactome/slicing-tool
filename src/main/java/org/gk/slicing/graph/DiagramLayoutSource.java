package org.gk.slicing.graph;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.gk.persistence.DiagramGKBReader;
import org.gk.render.RenderablePathway;

/**
 * Where the layout of a pathway diagram is, now that diagram XML is no longer read from MySQL, and how to read it.
 * Meant to be the one place other projects (curator-tool-ws, diagram-converter and other release tools) take these
 * conventions from, and to move into a shared library once it is clear which projects use it.
 *
 * Conventions:
 * <ul>
 * <li>A diagram is identified by its PathwayDiagram dbId, as in curator-tool-ws (Cytoscape and graph-folder
 *     files).</li>
 * <li>Diagram XML (the old PathwayDiagram.storedATXML) is in &lt;xmlDir&gt;/&lt;dbId&gt;.xml, as the exact string,
 *     encoded in UTF-8 (the XML header declares UTF-8; line endings are kept as they are). This is the format of
 *     both the one-time export from the last relational gk_central (DiagramXmlExporter) and a slice's diagram
 *     folder (GraphDBSliceToGraphTool, slicingDiagramDir).</li>
 * <li>On the curation side, a diagram edited in the curator tool has a Cytoscape JSON file,
 *     &lt;cytoscapeDir&gt;/&lt;dbId&gt;.json (curator-tool-ws diagram_cytoscape_dir), which takes precedence over the
 *     XML. A slice's diagram folder has no Cytoscape directory: its XML is already final.</li>
 * </ul>
 */
public class DiagramLayoutSource {
    public static final String XML_SUFFIX = ".xml";
    public static final String CYTOSCAPE_SUFFIX = ".json";

    private final File xmlDir;
    private final File cytoscapeDir;

    /**
     * For a folder of final diagram XML, e.g. a slice's diagram folder.
     */
    public DiagramLayoutSource(File xmlDir) {
        this(xmlDir, null);
    }

    /**
     * For the curation side: Cytoscape JSON for edited diagrams, the exported XML for the others.
     * @param cytoscapeDir may be null
     */
    public DiagramLayoutSource(File xmlDir, File cytoscapeDir) {
        if (xmlDir == null)
            throw new IllegalArgumentException("The diagram XML directory is required.");
        this.xmlDir = xmlDir;
        this.cytoscapeDir = cytoscapeDir;
    }

    public File getXmlDir() {
        return xmlDir;
    }

    public File getCytoscapeDir() {
        return cytoscapeDir;
    }

    public File xmlFile(Long diagramDbId) {
        return xmlFile(xmlDir, diagramDbId);
    }

    public static File xmlFile(File dir, Long diagramDbId) {
        return new File(dir, diagramDbId + XML_SUFFIX);
    }

    public boolean hasXml(Long diagramDbId) {
        return xmlFile(diagramDbId).isFile();
    }

    /**
     * @return the diagram XML, or null if there is no file for this diagram
     */
    public String readXml(Long diagramDbId) throws IOException {
        File file = xmlFile(diagramDbId);
        if (!file.isFile())
            return null;
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    /**
     * @return the parsed diagram (reactome-base), or null if there is no file for this diagram
     */
    public RenderablePathway readDiagram(Long diagramDbId) throws Exception {
        String xml = readXml(diagramDbId);
        return xml == null ? null : new DiagramGKBReader().openDiagram(xml);
    }

    /**
     * @return the Cytoscape JSON file of a diagram edited in the curator tool, or null if there is none (or no
     * Cytoscape directory). If there is one, it takes precedence over the XML.
     */
    public File getCytoscapeFile(Long diagramDbId) {
        if (cytoscapeDir == null)
            return null;
        File file = new File(cytoscapeDir, diagramDbId + CYTOSCAPE_SUFFIX);
        return file.isFile() ? file : null;
    }

    /**
     * Writes diagram XML following the conventions above.
     * @return the number of bytes written
     */
    public static long writeXml(File dir, Long diagramDbId, String xml) throws IOException {
        byte[] content = xml.getBytes(StandardCharsets.UTF_8);
        Files.write(xmlFile(dir, diagramDbId).toPath(), content);
        return content.length;
    }
}
