package org.gk.slicing.graph;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.reactome.curation.model.SimpleInstance;
import org.reactome.server.graph.domain.model.DatabaseObject;
import org.reactome.server.graph.domain.model.Pathway;
import org.reactome.server.graph.domain.model.TopLevelPathway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.neo4j.core.schema.Relationship;

/**
 * Writes the instances of a slice, as {@link SimpleInstance}s, into a graph database through a {@link GraphSink}.
 *
 * The output follows the curator graph model (graph-core "CT"), so that the slice can be read the same way as
 * the curator graph. It is the inverse of curator-tool-ws CurationRepository.findInstanceFast(), which the
 * slicing extraction reads instances with:
 * <ul>
 * <li>Plain attributes become node properties with the same name.</li>
 * <li>Instance attributes become relationships, with the type and direction from the graph-core model
 *     (see {@link GraphModelMapper}). The reader returns a list sorted by the relationship's "order" and
 *     repeats a value "stoichiometry" times. The writer reverses this: repeated values are collapsed into one
 *     relationship with stoichiometry = number of occurrences and order = position among the distinct values,
 *     as graph-importer does.</li>
 * <li>Graph-only properties (stId, speciesName, hasDiagram, ...) are computed by {@link DerivedPropertyCalculator}.</li>
 * <li>Top-level pathways get the TopLevelPathway class: label and schemaClass "TopLevelPathway".</li>
 * </ul>
 * modified keeps only the latest InstanceEdit, as in graph-importer.
 *
 * Unlike graph-importer, reverseReaction and equivalentTo are written as declared, i.e. in both directions
 * when both instances refer to each other: the reader follows OUTGOING edges only, so a SimpleInstance has the
 * value only if the edge from it exists, and writing one edge per pair would lose the value of the other
 * instance (seen in the curator graph for equivalentTo). An inferredTo edge, which can be declared from both
 * ends (Event.orthologousEvent OUTGOING, Event.inferredFrom INCOMING), is written once.
 *
 * Writing happens in two passes, all nodes and then all relationships, so there is no recursion and every
 * reference must point to an instance in the slice. A reference to an instance outside the slice is an error
 * (checked before anything is written), unless {@link #setFailOnMissingReference(boolean)} is set to false,
 * in which case such relationships are skipped and reported.
 */
public class SliceGraphWriter {
    private static final Logger logger = LoggerFactory.getLogger(SliceGraphWriter.class);

    public static final String TOP_LEVEL_PATHWAY = "TopLevelPathway";
    private static final String STOICHIOMETRY = "stoichiometry";
    private static final String ORDER = "order";
    // Written explicitly, not from the attribute map
    private static final Set<String> BASE_PROPERTIES = Set.of("dbId", "displayName", "schemaClass");
    // Can be reached from both end nodes (Event.inferredFrom is INCOMING inferredTo,
    // Event.orthologousEvent is OUTGOING inferredTo), so written only once
    private static final Set<String> DEDUPLICATED_TYPES = Set.of("inferredTo");
    private static final int MAX_REPORTED_ERRORS = 50;

    private final GraphModelMapper mapper;
    private boolean failOnMissingReference = true;
    // dbId -> properties copied as they are (e.g. from SourcePropertyReader)
    private Map<Long, Map<String, Object>> copiedProperties = Collections.emptyMap();

    public SliceGraphWriter() {
        this(new GraphModelMapper());
    }

    public SliceGraphWriter(GraphModelMapper mapper) {
        this.mapper = mapper;
    }

    public void setFailOnMissingReference(boolean failOnMissingReference) {
        this.failOnMissingReference = failOnMissingReference;
    }

    public boolean isFailOnMissingReference() {
        return failOnMissingReference;
    }

    /**
     * Node properties to write as they are, in addition to the attributes of the SimpleInstances: graph-only
     * properties that cannot be derived, read from the source graph by {@link SourcePropertyReader}. A key that
     * is also an attribute or a derived property is ignored (the slice's own value wins). Entries for dbIds not
     * in the slice are ignored.
     */
    public void setCopiedProperties(Map<Long, Map<String, Object>> copiedProperties) {
        this.copiedProperties = copiedProperties == null ? Collections.emptyMap() : copiedProperties;
    }

    /**
     * @param instances   the final slice: dbId to fully loaded instance. Attribute values referring to other
     *                    instances may be shells; they are resolved by dbId against this map.
     * @param topLevelIds dbIds of the top-level pathways
     * @param sink        where to write. It is not closed here.
     */
    public Report write(Map<Long, SimpleInstance> instances, Collection<Long> topLevelIds, GraphSink sink) {
        long start = System.currentTimeMillis();
        Report report = new Report();
        Set<Long> topLevelSet = topLevelIds == null ? Collections.emptySet() : new HashSet<>(topLevelIds);
        for (Long id : topLevelSet) {
            if (!instances.containsKey(id))
                report.addError("Top-level pathway " + id + " is not in the slice.");
        }
        // Sort for deterministic output
        List<Long> dbIds = new ArrayList<>(instances.keySet());
        Collections.sort(dbIds);

        Map<Long, Class<? extends DatabaseObject>> id2class = resolveClasses(dbIds, instances, topLevelSet, report);
        checkReferences(dbIds, instances, id2class, report);
        if (!report.getErrors().isEmpty() ||
            (failOnMissingReference && !report.getMissingReferences().isEmpty()))
            throw new IllegalStateException("Cannot write the slice graph:\n" + report.describeProblems());

        DerivedPropertyCalculator calculator = new DerivedPropertyCalculator(instances, mapper);
        Map<Long, Long> dbId2node = writeNodes(dbIds, instances, id2class, calculator, sink, report);
        writeRelationships(dbIds, instances, id2class, dbId2node, sink, report);
        createSchema(sink);
        report.timeInMs = System.currentTimeMillis() - start;
        logger.info(report.summary());
        if (!report.getMissingReferences().isEmpty() || !report.getSkippedAttributes().isEmpty())
            logger.warn(report.describeProblems());
        return report;
    }

    private Map<Long, Class<? extends DatabaseObject>> resolveClasses(List<Long> dbIds,
                                                                     Map<Long, SimpleInstance> instances,
                                                                     Set<Long> topLevelSet,
                                                                     Report report) {
        Map<Long, Class<? extends DatabaseObject>> id2class = new HashMap<>();
        for (Long dbId : dbIds) {
            SimpleInstance inst = instances.get(dbId);
            if (inst == null || inst.getDbId() == null || !inst.getDbId().equals(dbId)) {
                report.addError("Instance for key " + dbId + " is null or has a different dbId: " + inst);
                continue;
            }
            try {
                Class<? extends DatabaseObject> cls = mapper.getModelClass(inst.getSchemaClassName());
                if (topLevelSet.contains(dbId)) {
                    if (!Pathway.class.isAssignableFrom(cls))
                        report.addError("Top-level event " + dbId + " is not a Pathway: " + inst.getSchemaClassName());
                    else
                        cls = TopLevelPathway.class;
                }
                else if (cls == TopLevelPathway.class)
                    cls = Pathway.class; // Top-level in the source, but not in this slice
                id2class.put(dbId, cls);
            }
            catch (IllegalArgumentException e) {
                report.addError("Instance " + dbId + ": " + e.getMessage());
            }
        }
        return id2class;
    }

    private void checkReferences(List<Long> dbIds,
                                 Map<Long, SimpleInstance> instances,
                                 Map<Long, Class<? extends DatabaseObject>> id2class,
                                 Report report) {
        for (Long dbId : dbIds) {
            SimpleInstance inst = instances.get(dbId);
            Class<? extends DatabaseObject> cls = id2class.get(dbId);
            if (cls == null || inst.getAttributes() == null)
                continue;
            Map<String, Relationship> relationships = mapper.getRelationships(cls);
            for (Map.Entry<String, Object> entry : inst.getAttributes().entrySet()) {
                if (!relationships.containsKey(entry.getKey()))
                    continue;
                for (Long target : toDbIdList(entry.getValue())) {
                    if (!instances.containsKey(target))
                        report.addMissingReference(dbId, entry.getKey(), target);
                }
            }
        }
    }

    private Map<Long, Long> writeNodes(List<Long> dbIds,
                                       Map<Long, SimpleInstance> instances,
                                       Map<Long, Class<? extends DatabaseObject>> id2class,
                                       DerivedPropertyCalculator calculator,
                                       GraphSink sink,
                                       Report report) {
        logger.info("Writing " + dbIds.size() + " nodes...");
        Map<Long, Long> dbId2node = new HashMap<>(dbIds.size() * 2);
        for (Long dbId : dbIds) {
            SimpleInstance inst = instances.get(dbId);
            Class<? extends DatabaseObject> cls = id2class.get(dbId);
            Map<String, Object> properties = createNodeProperties(inst, cls, calculator, report);
            long nodeId = sink.createNode(properties, mapper.getLabels(cls));
            dbId2node.put(dbId, nodeId);
            report.countNode(cls.getSimpleName());
            if (dbId2node.size() % 100000 == 0)
                logger.info("Nodes written: " + dbId2node.size());
        }
        return dbId2node;
    }

    Map<String, Object> createNodeProperties(SimpleInstance inst,
                                             Class<? extends DatabaseObject> cls,
                                             DerivedPropertyCalculator calculator,
                                             Report report) {
        Map<String, Object> properties = new HashMap<>();
        properties.put("dbId", inst.getDbId());
        if (inst.getDisplayName() != null)
            properties.put("displayName", inst.getDisplayName());
        else
            report.addWarning("Instance " + inst.getDbId() + " has no displayName.");
        properties.put("schemaClass", cls.getSimpleName());
        Map<String, Relationship> relationships = mapper.getRelationships(cls);
        if (inst.getAttributes() != null) {
            for (Map.Entry<String, Object> entry : inst.getAttributes().entrySet()) {
                String name = entry.getKey();
                if (BASE_PROPERTIES.contains(name) || relationships.containsKey(name))
                    continue;
                try {
                    Object value = PropertyValues.toPropertyValue(entry.getValue());
                    if (value != null)
                        properties.put(name, value);
                }
                catch (IllegalArgumentException e) {
                    // Typically an instance attribute that is not a relationship in the graph model
                    report.addSkippedAttribute(cls.getSimpleName() + "." + name, e.getMessage());
                }
            }
        }
        calculator.addDerivedProperties(inst, cls, properties);
        Map<String, Object> copied = copiedProperties.get(inst.getDbId());
        if (copied != null) {
            for (Map.Entry<String, Object> entry : copied.entrySet()) {
                if (properties.containsKey(entry.getKey()) || relationships.containsKey(entry.getKey()))
                    continue; // The slice's own value wins
                try {
                    Object value = PropertyValues.toPropertyValue(entry.getValue());
                    if (value != null)
                        properties.put(entry.getKey(), value);
                }
                catch (IllegalArgumentException e) {
                    report.addSkippedAttribute(cls.getSimpleName() + "." + entry.getKey() + " (copied)", e.getMessage());
                }
            }
        }
        return properties;
    }

    private void writeRelationships(List<Long> dbIds,
                                    Map<Long, SimpleInstance> instances,
                                    Map<Long, Class<? extends DatabaseObject>> id2class,
                                    Map<Long, Long> dbId2node,
                                    GraphSink sink,
                                    Report report) {
        logger.info("Writing relationships...");
        Set<String> writtenOnce = new HashSet<>();
        for (Long dbId : dbIds) {
            SimpleInstance inst = instances.get(dbId);
            if (inst.getAttributes() == null)
                continue;
            long node = dbId2node.get(dbId);
            Map<String, Relationship> relationships = mapper.getRelationships(id2class.get(dbId));
            for (Map.Entry<String, Object> entry : inst.getAttributes().entrySet()) {
                Relationship rel = relationships.get(entry.getKey());
                if (rel == null)
                    continue;
                String type = GraphModelMapper.getRelationshipType(entry.getKey(), rel);
                List<Long> targets = toDbIdList(entry.getValue());
                if (targets.isEmpty())
                    continue;
                if (type.equals("modified") && new HashSet<>(targets).size() > 1)
                    targets = List.of(pickLatestInstanceEdit(targets, instances));
                // target dbId -> {order, stoichiometry}
                Map<Long, int[]> target2props = new LinkedHashMap<>();
                for (Long target : targets) {
                    int[] props = target2props.get(target);
                    if (props == null)
                        target2props.put(target, new int[] {target2props.size(), 1});
                    else
                        props[1]++;
                }
                for (Map.Entry<Long, int[]> targetEntry : target2props.entrySet()) {
                    Long targetNode = dbId2node.get(targetEntry.getKey());
                    if (targetNode == null)
                        continue; // Reported as a missing reference already
                    long from = GraphModelMapper.isIncoming(rel) ? targetNode : node;
                    long to = GraphModelMapper.isIncoming(rel) ? node : targetNode;
                    if (DEDUPLICATED_TYPES.contains(type) && !writtenOnce.add(type + ":" + from + ":" + to))
                        continue;
                    Map<String, Object> properties = new HashMap<>(4);
                    properties.put(STOICHIOMETRY, targetEntry.getValue()[1]);
                    properties.put(ORDER, targetEntry.getValue()[0]);
                    sink.createRelationship(from, to, type, properties);
                    report.countRelationship(type);
                }
            }
        }
    }

    private Long pickLatestInstanceEdit(List<Long> ieIds, Map<Long, SimpleInstance> instances) {
        Long latest = null;
        String latestDateTime = null;
        for (Long id : ieIds) {
            SimpleInstance ie = instances.get(id);
            Object dateTime = ie == null ? null : ie.getAttribute("dateTime");
            // dateTime is "yyyy-MM-dd HH:mm:ss", so string order is time order
            String value = dateTime == null ? null : dateTime.toString();
            if (latest == null || (value != null && (latestDateTime == null || value.compareTo(latestDateTime) > 0))) {
                latest = id;
                latestDateTime = value;
            }
        }
        return latest;
    }

    /**
     * Same constraints and indexes as graph-importer ReactomeAllInstancesImporter.createConstraints().
     */
    private void createSchema(GraphSink sink) {
        sink.createUniqueConstraint("DatabaseObject", "dbId");
        sink.createUniqueConstraint("DatabaseObject", "stId");
        sink.createUniqueConstraint("DatabaseObject", "oldStId");
        for (String label : List.of("Event", "Pathway", "ReactionLikeEvent", "Reaction", "PhysicalEntity",
                                    "Complex", "EntitySet", "GenomeEncodedEntity", "ReferenceEntity")) {
            sink.createUniqueConstraint(label, "dbId");
            sink.createUniqueConstraint(label, "stId");
        }
        sink.createUniqueConstraint("Taxon", "taxId");
        sink.createUniqueConstraint("Species", "taxId");

        sink.createIndex("Person", "orcidId");
        sink.createIndex("LiteratureReference", "pubMedIdentifier");
        sink.createIndex("ReferenceEntity", "identifier");
        sink.createIndex("ReferenceEntity", "variantIdentifier");
        sink.createIndex("ReferenceIsoform", "identifier");
        sink.createIndex("ReferenceIsoform", "variantIdentifier");
        sink.createIndex("ExternalOntology", "identifier");
        sink.createIndex("Taxon", "displayName");
    }

    /**
     * @return the dbIds referred to by an attribute value (a single reference or a list), in order,
     * with repeats. Values that are not references are ignored.
     */
    static List<Long> toDbIdList(Object value) {
        if (value == null)
            return Collections.emptyList();
        if (value instanceof Collection<?>) {
            List<Long> rtn = new ArrayList<>(((Collection<?>) value).size());
            for (Object v : (Collection<?>) value) {
                Long dbId = getDbId(v);
                if (dbId != null)
                    rtn.add(dbId);
            }
            return rtn;
        }
        Long dbId = getDbId(value);
        return dbId == null ? Collections.emptyList() : List.of(dbId);
    }

    static Long getDbId(Object value) {
        if (value instanceof DatabaseObject)
            return ((DatabaseObject) value).getDbId();
        return null;
    }

    /**
     * What was written, plus everything that went wrong or was skipped.
     */
    public static class Report {
        private final Map<String, Integer> nodeCounts = new TreeMap<>();
        private final Map<String, Integer> relationshipCounts = new TreeMap<>();
        private final List<String> errors = new ArrayList<>();
        private final List<String> warnings = new ArrayList<>();
        private final List<String> missingReferences = new ArrayList<>();
        // class.attribute -> reason, for attributes not written
        private final Map<String, String> skippedAttributes = new TreeMap<>();
        private final Map<String, Integer> skippedAttributeCounts = new TreeMap<>();
        private long timeInMs;

        void countNode(String cls) {
            nodeCounts.merge(cls, 1, Integer::sum);
        }

        void countRelationship(String type) {
            relationshipCounts.merge(type, 1, Integer::sum);
        }

        void addError(String error) {
            errors.add(error);
        }

        void addWarning(String warning) {
            warnings.add(warning);
        }

        void addMissingReference(Long dbId, String attribute, Long target) {
            missingReferences.add(dbId + "." + attribute + " -> " + target);
        }

        void addSkippedAttribute(String attribute, String reason) {
            skippedAttributes.putIfAbsent(attribute, reason);
            skippedAttributeCounts.merge(attribute, 1, Integer::sum);
        }

        public Map<String, Integer> getNodeCounts() {
            return nodeCounts;
        }

        public Map<String, Integer> getRelationshipCounts() {
            return relationshipCounts;
        }

        public int getTotalNodes() {
            return nodeCounts.values().stream().mapToInt(Integer::intValue).sum();
        }

        public int getTotalRelationships() {
            return relationshipCounts.values().stream().mapToInt(Integer::intValue).sum();
        }

        public List<String> getErrors() {
            return errors;
        }

        public List<String> getWarnings() {
            return warnings;
        }

        public List<String> getMissingReferences() {
            return missingReferences;
        }

        public Map<String, String> getSkippedAttributes() {
            return skippedAttributes;
        }

        public long getTimeInMs() {
            return timeInMs;
        }

        public String summary() {
            return "Slice graph written: " + getTotalNodes() + " nodes, " + getTotalRelationships() +
                   " relationships in " + timeInMs + " ms. Warnings: " + warnings.size() +
                   ", missing references: " + missingReferences.size() +
                   ", skipped attributes: " + skippedAttributes.size();
        }

        public String describeProblems() {
            StringBuilder builder = new StringBuilder();
            appendList(builder, "Errors", errors);
            appendList(builder, "References to instances not in the slice", missingReferences);
            if (!skippedAttributes.isEmpty()) {
                builder.append("Attributes not written (class.attribute: count, reason):\n");
                skippedAttributes.forEach((att, reason) -> builder.append("\t").append(att).append(": ")
                        .append(skippedAttributeCounts.get(att)).append(", ").append(reason).append("\n"));
            }
            return builder.toString();
        }

        private void appendList(StringBuilder builder, String title, List<String> list) {
            if (list.isEmpty())
                return;
            builder.append(title).append(" (").append(list.size()).append("):\n");
            builder.append(list.stream().limit(MAX_REPORTED_ERRORS).map(s -> "\t" + s).collect(Collectors.joining("\n")));
            if (list.size() > MAX_REPORTED_ERRORS)
                builder.append("\n\t...");
            builder.append("\n");
        }
    }
}
