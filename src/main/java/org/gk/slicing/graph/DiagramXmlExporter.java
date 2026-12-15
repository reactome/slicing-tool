package org.gk.slicing.graph;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;

import org.gk.persistence.MySQLAdaptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One-time export of the diagram XML (PathwayDiagram.storedATXML) from the last relational gk_central into
 * &lt;diagram dbId&gt;.xml files, so that slicing does not need MySQL for diagram layouts.
 *
 * Since the migration to the graph database, storedATXML is frozen: diagram edits are saved as Cytoscape JSON
 * (curator-tool-ws diagram_cytoscape_dir), never back into MySQL. For a diagram that has not been edited, the
 * exported XML is the layout its pathway-browser JSON (diagram_graph_dir) was generated from; for an edited one
 * the Cytoscape JSON takes over. So this export is complete and only needs to run once.
 *
 * Usage: DiagramXmlExporter &lt;property file&gt; &lt;output dir&gt;
 * The property file is slicingTool.prop: dbHost, dbName, dbUser, dbPwd, dbPort for gk_central. The output
 * directory must not exist or be empty.
 */
public class DiagramXmlExporter {
    private static final Logger logger = LoggerFactory.getLogger(DiagramXmlExporter.class);

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("Usage: DiagramXmlExporter <property file> <output dir>");
            System.exit(1);
        }
        Properties props = new Properties();
        try (InputStream is = new FileInputStream(args[0])) {
            props.load(is);
        }
        MySQLAdaptor dba = new MySQLAdaptor(props.getProperty("dbHost"),
                                            props.getProperty("dbName"),
                                            props.getProperty("dbUser"),
                                            props.getProperty("dbPwd"),
                                            Integer.parseInt(props.getProperty("dbPort", "3306")));
        new DiagramXmlExporter().export(dba, new File(args[1]));
    }

    /**
     * @return the number of files written
     */
    public int export(MySQLAdaptor dba, File outputDir) throws Exception {
        if (outputDir.exists()) {
            String[] content = outputDir.list();
            if (content == null || content.length > 0)
                throw new IOException(outputDir.getAbsolutePath() + " exists and is not an empty directory.");
        }
        else if (!outputDir.mkdirs())
            throw new IOException("Cannot create " + outputDir.getAbsolutePath());
        int written = 0, empty = 0;
        long bytes = 0;
        Connection connection = dba.getConnection();
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT DB_ID, storedATXML FROM PathwayDiagram ORDER BY DB_ID")) {
            while (rs.next()) {
                long dbId = rs.getLong(1);
                String xml = rs.getString(2);
                if (xml == null || xml.trim().isEmpty()) {
                    logger.warn("PathwayDiagram " + dbId + " has no storedATXML. Not exported.");
                    empty++;
                    continue;
                }
                byte[] content = xml.getBytes(StandardCharsets.UTF_8);
                Files.write(new File(outputDir, dbId + ".xml").toPath(), content);
                bytes += content.length;
                written++;
            }
        }
        logger.info("Exported " + written + " diagram XML files (" + bytes / 1024 / 1024 + " MB) from " +
                    dba.getDBName() + " into " + outputDir.getAbsolutePath() + ". Without XML: " + empty);
        return written;
    }
}
