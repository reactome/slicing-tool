package org.gk.slicing;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.gk.render.Renderable;
import org.gk.render.RenderablePathway;
import org.gk.slicing.graph.DiagramLayoutSource;
import org.reactome.curation.CuratorToolWsApplication;
import org.reactome.curation.service.PathwayDiagramService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.neo4j.core.Neo4jClient;

/**
 * Generates the pathway-browser diagram files (&lt;stId&gt;.json and &lt;stId&gt;.graph.json, as diagram-converter
 * writes them) for a slice, without MySQL: for each &lt;PathwayDiagram dbId&gt;.xml in the slice's diagram folder
 * (written by graph mode, see GraphDBSliceToGraphTool), the diagram is parsed and handed to curator-tool-ws's
 * PathwayDiagramService, which reads the represented pathways and the diagram's graph from the slice database and
 * writes one pair of files per represented pathway (with disease overlays where a diagram represents several).
 *
 * The slice database must be running in a Neo4j server. curator-tool-ws is started in this JVM, pointed at it, with
 * a throwaway in-memory H2 database (so that the curator tool's own H2 database and dbId watermark are not touched).
 *
 * Usage: SliceDiagramJsonGenerator &lt;slice diagram XML folder&gt; &lt;output folder&gt;
 * Environment: SLICE_NEO4J_URI (default bolt://localhost:27687), SLICE_NEO4J_USER (default neo4j),
 * SLICE_NEO4J_PASSWORD (required), SLICE_NEO4J_DATABASE (default slice.db).
 * The output folder must not exist or be empty.
 */
public class SliceDiagramJsonGenerator {
    private static final Logger logger = LoggerFactory.getLogger(SliceDiagramJsonGenerator.class);

    public static void main(String[] args) {
        if (args.length != 2) {
            System.err.println("Usage: SliceDiagramJsonGenerator <slice diagram XML folder> <output folder>");
            System.exit(1);
        }
        int status;
        try {
            status = new SliceDiagramJsonGenerator().run(new File(args[0]), new File(args[1])) ? 0 : 2;
        }
        catch (Exception e) {
            logger.error("Diagram JSON generation failed: " + e, e);
            status = 1;
        }
        System.exit(status); // The embedded application context has non-daemon threads
    }

    /**
     * @return true if every diagram was converted
     */
    public boolean run(File xmlDir, File outputDir) throws Exception {
        if (!xmlDir.isDirectory())
            throw new IllegalArgumentException("Not a directory: " + xmlDir);
        if (outputDir.exists()) {
            String[] content = outputDir.list();
            if (content == null || content.length > 0)
                throw new IllegalArgumentException(outputDir + " exists and is not an empty directory.");
        }
        else if (!outputDir.mkdirs())
            throw new IllegalStateException("Cannot create " + outputDir);
        List<Long> diagramIds = new ArrayList<>();
        File[] files = xmlDir.listFiles((dir, name) -> name.endsWith(DiagramLayoutSource.XML_SUFFIX));
        if (files != null) {
            for (File file : files)
                diagramIds.add(Long.parseLong(file.getName().substring(0, file.getName().length() - DiagramLayoutSource.XML_SUFFIX.length())));
        }
        diagramIds.sort(null);
        logger.info(diagramIds.size() + " diagram XML files in " + xmlDir.getAbsolutePath());

        ConfigurableApplicationContext context = startCuratorToolWs(outputDir);
        try {
            PathwayDiagramService service = context.getBean(PathwayDiagramService.class);
            Neo4jClient client = context.getBean(Neo4jClient.class);
            DiagramLayoutSource layouts = new DiagramLayoutSource(xmlDir);
            Map<Long, String> failures = new TreeMap<>();
            int done = 0;
            for (Long dbId : diagramIds) {
                try {
                    RenderablePathway diagram = layouts.readDiagram(dbId);
                    if (diagram == null)
                        throw new IllegalStateException("Cannot parse the diagram XML.");
                    fillDisplayNames(diagram, client);
                    service.exportPathwayDiagramJSON(dbId, diagram);
                }
                catch (Exception e) {
                    logger.error("PathwayDiagram " + dbId + ": " + e, e);
                    failures.put(dbId, String.valueOf(e));
                }
                if (++done % 100 == 0)
                    logger.info("Diagrams processed: " + done + " / " + diagramIds.size());
            }
            String[] written = outputDir.list();
            logger.info("Diagram JSON generation done: " + (diagramIds.size() - failures.size()) + " of " +
                        diagramIds.size() + " diagrams converted, " + (written == null ? 0 : written.length) +
                        " files in " + outputDir.getAbsolutePath());
            if (!failures.isEmpty())
                logger.error("Diagrams that failed (" + failures.size() + "): " + failures);
            return failures.isEmpty();
        }
        finally {
            context.close();
        }
    }

    /**
     * The stored diagram XML keeps no display names for most objects (diagram-converter fails on a missing name).
     * The relational diagram-converter regenerated the XML with the current names from the database; here the
     * names of all drawn objects are set from the slice, so they are current too.
     */
    @SuppressWarnings("unchecked")
    private void fillDisplayNames(RenderablePathway diagram, Neo4jClient client) {
        List<Renderable> components = diagram.getComponents();
        if (components == null)
            return;
        Set<Long> ids = new HashSet<>();
        for (Renderable r : components) {
            if (r.getReactomeId() != null)
                ids.add(r.getReactomeId());
        }
        if (ids.isEmpty())
            return;
        Map<Long, String> id2name = new HashMap<>();
        for (Map<String, Object> row : client.query("MATCH (n:DatabaseObject) WHERE n.dbId IN $ids " +
                                                    "RETURN n.dbId AS dbId, n.displayName AS name")
                                            .bind(new ArrayList<>(ids)).to("ids").fetch().all()) {
            if (row.get("name") != null)
                id2name.put(((Number) row.get("dbId")).longValue(), row.get("name").toString());
        }
        for (Renderable r : components) {
            String name = r.getReactomeId() == null ? null : id2name.get(r.getReactomeId());
            if (name != null)
                r.setDisplayName(name);
        }
    }

    private ConfigurableApplicationContext startCuratorToolWs(File outputDir) {
        String password = System.getenv("SLICE_NEO4J_PASSWORD");
        if (password == null || password.isEmpty())
            throw new IllegalStateException("Set SLICE_NEO4J_PASSWORD to the slice database's Neo4j password.");
        // System properties rank above application.properties and the imported .env file. The password is not
        // passed as a program argument so that it does not show in the process list.
        System.setProperty("spring.neo4j.uri", env("SLICE_NEO4J_URI", "bolt://localhost:27687"));
        System.setProperty("spring.neo4j.authentication.username", env("SLICE_NEO4J_USER", "neo4j"));
        System.setProperty("spring.neo4j.authentication.password", password);
        System.setProperty("spring.data.neo4j.database", env("SLICE_NEO4J_DATABASE", "slice.db"));
        // PathwayDiagramService writes its files into diagram_graph_dir
        System.setProperty("diagram_graph_dir", outputDir.getAbsolutePath());
        // Throwaway H2: the curator tool's own H2 database (users, dbId watermark) is not used
        System.setProperty("spring.datasource.url", "jdbc:h2:mem:slice_diagrams;DB_CLOSE_DELAY=-1");
        System.setProperty("spring.datasource.username", "sa");
        System.setProperty("spring.datasource.password", "");
        logger.info("Starting curator-tool-ws against " + System.getProperty("spring.neo4j.uri") + ", database " +
                    System.getProperty("spring.data.neo4j.database"));
        return new SpringApplicationBuilder(CuratorToolWsApplication.class)
                .web(WebApplicationType.SERVLET)
                .run("--server.port=-1"); // No web server needed
    }

    private static String env(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isEmpty() ? defaultValue : value;
    }
}
