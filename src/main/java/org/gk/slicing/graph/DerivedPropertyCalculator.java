package org.gk.slicing.graph;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.reactome.curation.model.SimpleInstance;
import org.reactome.server.graph.domain.model.ChemicalDrug;
import org.reactome.server.graph.domain.model.DatabaseObject;
import org.reactome.server.graph.domain.model.Figure;
import org.reactome.server.graph.domain.model.OtherEntity;
import org.reactome.server.graph.domain.model.Pathway;
import org.reactome.server.graph.domain.model.Person;
import org.reactome.server.graph.domain.model.ReferenceDatabase;
import org.reactome.server.graph.domain.model.ReferenceIsoform;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Computes the node properties that exist only in the graph database. They are not curation
 * attributes, so they are not in a {@link SimpleInstance}: stId/stIdVersion/oldStId, speciesName,
 * isInDisease, isInferred, referenceType, trivial, url/databaseName, hasDiagram/diagramWidth/diagramHeight,
 * taxId, orcidId and the Person displayName.
 *
 * The rules are ported from graph-importer ReactomeAllInstancesImporter.saveDatabaseObject(), which built
 * these properties in the curator graph, and are applied only to classes that declare the corresponding
 * field, as there. Values are computed from the slice itself, so they are consistent with the slice.
 *
 * Not covered (not derivable from a SimpleInstance): DeletedInstance.deletedStId. maxDepth is filled in
 * by graph-core (MaxDepthConfig) when an application starts against the database.
 */
public class DerivedPropertyCalculator {
    private static final Logger logger = LoggerFactory.getLogger(DerivedPropertyCalculator.class);
    private static final String TRIVIAL_MOLECULES_FILE = "trivialMolecules.txt";

    private final Map<Long, SimpleInstance> instances;
    private final GraphModelMapper mapper;
    private final Set<String> trivialChebiIds;
    // Pathway dbId -> the PathwayDiagram representing it
    private Map<Long, SimpleInstance> pathway2diagram;

    public DerivedPropertyCalculator(Map<Long, SimpleInstance> instances, GraphModelMapper mapper) {
        this(instances, mapper, loadTrivialChebiIds());
    }

    public DerivedPropertyCalculator(Map<Long, SimpleInstance> instances,
                                     GraphModelMapper mapper,
                                     Set<String> trivialChebiIds) {
        this.instances = instances;
        this.mapper = mapper;
        this.trivialChebiIds = trivialChebiIds;
    }

    static Set<String> loadTrivialChebiIds() {
        InputStream is = DerivedPropertyCalculator.class.getClassLoader().getResourceAsStream(TRIVIAL_MOLECULES_FILE);
        if (is == null)
            throw new IllegalStateException("Resource not found: " + TRIVIAL_MOLECULES_FILE);
        Set<String> ids = new HashSet<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty())
                    ids.add(line.split("\t")[0]);
            }
        }
        catch (IOException e) {
            throw new IllegalStateException("Cannot read " + TRIVIAL_MOLECULES_FILE, e);
        }
        return Collections.unmodifiableSet(ids);
    }

    /**
     * Adds the derived properties of the instance to properties (overwriting values with the same key).
     * @param cls the graph model class used for the node
     */
    public void addDerivedProperties(SimpleInstance inst, Class<? extends DatabaseObject> cls, Map<String, Object> properties) {
        if (Person.class.isAssignableFrom(cls))
            addPersonDisplayName(inst, properties);
        if (mapper.hasField(cls, "stId"))
            addStableIdProperties(inst, properties);
        if (mapper.hasField(cls, "orcidId"))
            putIfNotNull(properties, "orcidId", getString(resolveFirst(inst.getAttribute("crossReference")), "identifier"));
        if (mapper.hasField(cls, "taxId")) {
            String taxId = getString(resolveFirst(inst.getAttribute("crossReference")), "identifier");
            if (taxId != null && !taxId.isEmpty())
                properties.put("taxId", taxId);
        }
        if (mapper.hasField(cls, "speciesName") &&
            !OtherEntity.class.isAssignableFrom(cls) &&
            !ChemicalDrug.class.isAssignableFrom(cls)) {
            SimpleInstance species = resolveFirst(inst.getAttribute("species"));
            if (species != null)
                putIfNotNull(properties, "speciesName", species.getDisplayName());
        }
        if (mapper.hasField(cls, "isInDisease"))
            properties.put("isInDisease", hasValue(inst.getAttribute("disease")));
        if (mapper.hasField(cls, "isInferred"))
            properties.put("isInferred", hasValue(inst.getAttribute("inferredFrom")));
        if (mapper.hasField(cls, "referenceType")) {
            SimpleInstance referenceEntity = resolveFirst(inst.getAttribute("referenceEntity"));
            if (referenceEntity != null && referenceEntity.getSchemaClassName() != null)
                properties.put("referenceType", referenceEntity.getSchemaClassName());
        }
        if (mapper.hasField(cls, "trivial")) {
            String chebiId = getString(inst, "identifier");
            properties.put("trivial", chebiId != null && trivialChebiIds.contains(chebiId));
        }
        if (mapper.hasField(cls, "url") &&
            !ReferenceDatabase.class.isAssignableFrom(cls) &&
            !Figure.class.isAssignableFrom(cls))
            addUrl(inst, cls, properties);
        if (Pathway.class.isAssignableFrom(cls))
            addDiagramProperties(inst, properties);
    }

    private void addPersonDisplayName(SimpleInstance inst, Map<String, Object> properties) {
        // Same as graph-importer: "Jupe, S" style, not "Jupe, Steven"
        String surname = getString(inst, "surname");
        if (surname == null)
            return; // Keep the original displayName
        String initial = getString(inst, "initial");
        String firstname = getString(inst, "firstname");
        String suffix = initial != null ? ", " + initial : (firstname != null ? ", " + firstname : "");
        properties.put("displayName", surname + suffix);
    }

    private void addStableIdProperties(SimpleInstance inst, Map<String, Object> properties) {
        SimpleInstance stableId = resolveFirst(inst.getAttribute("stableIdentifier"));
        if (stableId == null)
            return;
        String stId = getString(stableId, "identifier");
        if (stId == null)
            return;
        properties.put("stId", stId);
        String version = getString(stableId, "identifierVersion");
        if (version != null)
            properties.put("stIdVersion", stId + "." + version);
        String oldStId = getString(stableId, "oldIdentifier");
        if (oldStId != null && !oldStId.isEmpty())
            properties.put("oldStId", oldStId);
    }

    private void addUrl(SimpleInstance inst, Class<?> cls, Map<String, Object> properties) {
        SimpleInstance referenceDatabase = resolveFirst(inst.getAttribute("referenceDatabase"));
        if (referenceDatabase == null)
            return;
        // GO terms: graph-importer used the relational "accession", which is "identifier" in the graph
        String identifier = ReferenceIsoform.class.isAssignableFrom(cls) ?
                            getString(inst, "variantIdentifier") :
                            getString(inst, "identifier");
        String accessUrl = getString(referenceDatabase, "accessUrl");
        if (accessUrl == null || identifier == null)
            return;
        putIfNotNull(properties, "databaseName", referenceDatabase.getDisplayName());
        properties.put("url", accessUrl.replace("###ID###", identifier));
    }

    private void addDiagramProperties(SimpleInstance pathway, Map<String, Object> properties) {
        SimpleInstance diagram = getPathway2Diagram().get(pathway.getDbId());
        properties.put("hasDiagram", diagram != null);
        if (diagram == null)
            return;
        putIfNotNull(properties, "diagramWidth", PropertyValues.toPropertyValue(diagram.getAttribute("width")));
        putIfNotNull(properties, "diagramHeight", PropertyValues.toPropertyValue(diagram.getAttribute("height")));
    }

    private Map<Long, SimpleInstance> getPathway2Diagram() {
        if (pathway2diagram != null)
            return pathway2diagram;
        pathway2diagram = new HashMap<>();
        for (SimpleInstance inst : instances.values()) {
            if (!"PathwayDiagram".equals(inst.getSchemaClassName()))
                continue;
            Object represented = inst.getAttribute("representedPathway");
            if (!(represented instanceof List))
                represented = represented == null ? Collections.emptyList() : List.of(represented);
            for (Object obj : (List<?>) represented) {
                Long pathwayId = SliceGraphWriter.getDbId(obj);
                if (pathwayId == null)
                    continue;
                SimpleInstance previous = pathway2diagram.putIfAbsent(pathwayId, inst);
                if (previous != null && !previous.getDbId().equals(inst.getDbId()))
                    logger.warn("Pathway " + pathwayId + " is represented by more than one PathwayDiagram: " +
                                previous.getDbId() + ", " + inst.getDbId() + ". Using " + previous.getDbId());
            }
        }
        return pathway2diagram;
    }

    /**
     * @return the full instance from the slice for the first value of an attribute (a SimpleInstance
     * shell or a list of them), or null.
     */
    private SimpleInstance resolveFirst(Object value) {
        if (value instanceof List) {
            List<?> list = (List<?>) value;
            if (list.isEmpty())
                return null;
            value = list.get(0);
        }
        Long dbId = SliceGraphWriter.getDbId(value);
        if (dbId == null)
            return null;
        SimpleInstance full = instances.get(dbId);
        if (full != null)
            return full;
        return value instanceof SimpleInstance ? (SimpleInstance) value : null;
    }

    private static boolean hasValue(Object value) {
        if (value == null)
            return false;
        if (value instanceof List)
            return !((List<?>) value).isEmpty();
        return true;
    }

    private static String getString(SimpleInstance inst, String attributeName) {
        if (inst == null)
            return null;
        Object value = inst.getAttribute(attributeName);
        if (value instanceof List) {
            List<?> list = (List<?>) value;
            value = list.isEmpty() ? null : list.get(0);
        }
        return value == null ? null : value.toString();
    }

    private static void putIfNotNull(Map<String, Object> properties, String key, Object value) {
        if (value != null)
            properties.put(key, value);
    }
}
