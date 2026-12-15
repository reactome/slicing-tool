package org.gk.slicing.graph;

import java.awt.Dimension;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.gk.render.RenderUtility;
import org.gk.render.RenderablePathway;
import org.gk.slicing.PathwayDiagramSlicingHelper;
import org.reactome.curation.model.SimpleInstance;
import org.reactome.server.graph.domain.model.Complex;
import org.reactome.server.graph.domain.model.DatabaseObject;
import org.reactome.server.graph.domain.model.EntitySet;
import org.reactome.server.graph.domain.model.Event;
import org.reactome.server.graph.domain.model.NegativePrecedingEvent;
import org.reactome.server.graph.domain.model.Pathway;
import org.reactome.server.graph.domain.model.StableIdentifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The slicing post-processing steps, working on the extracted {@link SimpleInstance}s instead of GKInstances.
 * Each method is a port of the SlicingEngine/StarSystemHelper method with the same name and keeps its behavior,
 * except where noted.
 *
 * Attribute values referring to other instances may be shells; they are resolved by dbId against the slice.
 * Values set here are shells (dbId, displayName, schemaClassName), like the ones from the extraction.
 */
public class SlicePostProcessor {
    private static final Logger logger = LoggerFactory.getLogger(SlicePostProcessor.class);

    public static final String NEW = "NEW";
    public static final String UPDATED = "UPDATED";
    // ReviewStatus display names, from the most to the least reviewed
    public static final List<String> STARS = List.of("five stars", "four stars", "three stars", "two stars", "one star");

    // dbId -> instance: the slice. Steps may remove instances from it.
    private final Map<Long, SimpleInstance> slice;
    private final GraphModelMapper mapper;

    public SlicePostProcessor(Map<Long, SimpleInstance> slice) {
        this(slice, new GraphModelMapper());
    }

    public SlicePostProcessor(Map<Long, SimpleInstance> slice, GraphModelMapper mapper) {
        this.slice = slice;
        this.mapper = mapper;
    }

    // ------------------------------------------------------------------ releaseStatus

    /**
     * Port of SlicingEngine.addReleaseStatus(): an Event released after the last release is NEW; an Event with no
     * status containing (through hasEvent, at any depth) a NEW or UPDATED Event is UPDATED. Any old value is
     * removed first.
     * @param lastReleaseDate yyyy-MM-dd
     */
    public void addReleaseStatus(String lastReleaseDate) throws ParseException {
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
        Date lastRelease = dateFormat.parse(lastReleaseDate);
        int newCount = 0;
        for (SimpleInstance inst : slice.values()) {
            if (!isa(inst, Event.class))
                continue;
            removeAttribute(inst, "releaseStatus");
            Object releaseDate = inst.getAttribute("releaseDate");
            if (releaseDate == null)
                continue;
            if (dateFormat.parse(releaseDate.toString()).after(lastRelease)) {
                inst.setAttribute("releaseStatus", NEW);
                newCount++;
            }
        }
        int updatedCount = 0;
        for (SimpleInstance inst : slice.values()) {
            if (!isa(inst, Event.class) || !hasField(inst, "hasEvent"))
                continue;
            if (inst.getAttribute("releaseStatus") != null)
                continue;
            if (isUpdated(inst, new HashSet<>())) {
                inst.setAttribute("releaseStatus", UPDATED);
                updatedCount++;
            }
        }
        logger.info("addReleaseStatus: " + newCount + " NEW, " + updatedCount + " UPDATED");
    }

    // Port of SlicingEngine.checkIsUpdated(), with a guard against cycles in hasEvent
    private boolean isUpdated(SimpleInstance event, Set<Long> visited) {
        if (!visited.add(event.getDbId()))
            return false;
        for (SimpleInstance sub : getValues(event, "hasEvent")) {
            Object status = sub.getAttribute("releaseStatus");
            if (NEW.equals(status) || UPDATED.equals(status))
                return true;
            if (isUpdated(sub, visited))
                return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ includedLocation, EntitySet compartment

    /**
     * Port of SlicingEngine.fillIncludedLocationForComplex(): includedLocation of a Complex = the compartments of
     * all its components at any depth (through hasComponent), minus its own compartments, sorted by displayName.
     */
    public void fillIncludedLocationForComplex() {
        int count = 0;
        for (SimpleInstance inst : slice.values()) {
            if (!isa(inst, Complex.class))
                continue;
            if (!getValues(inst, "includedLocation").isEmpty())
                logger.info(inst.getDbId() + " has value in its includedLocation. It should be empty!");
            Set<SimpleInstance> compartments = collectAttributeValues(getContained(inst, "hasComponent"), "compartment");
            Set<Long> own = getValues(inst, "compartment").stream().map(SimpleInstance::getDbId).collect(Collectors.toSet());
            compartments.removeIf(c -> own.contains(c.getDbId()));
            setValues(inst, "includedLocation", sortByDisplayName(compartments));
            if (!compartments.isEmpty())
                count++;
        }
        logger.info("fillIncludedLocationForComplex: " + count + " Complexes have includedLocation");
    }

    /**
     * Port of SlicingEngine.fillAttributeValuesForEntitySets(): the compartment of an EntitySet = the compartments
     * of all its members and candidates at any depth (through hasMember and hasCandidate), sorted by displayName.
     *
     * Difference: the old method updated the sets one by one in hash order, so a set containing another set
     * could read the nested set's compartment before or after it was replaced. Here all new values are computed
     * from the values before this step, then set.
     */
    public void fillAttributeValuesForEntitySets() {
        Map<SimpleInstance, List<SimpleInstance>> set2compartments = new HashMap<>();
        for (SimpleInstance inst : slice.values()) {
            if (!isa(inst, EntitySet.class))
                continue;
            Set<SimpleInstance> compartments = collectAttributeValues(getContained(inst, "hasMember", "hasCandidate"),
                                                                      "compartment");
            set2compartments.put(inst, sortByDisplayName(compartments));
        }
        set2compartments.forEach((set, compartments) -> setValues(set, "compartment", compartments));
        logger.info("fillAttributeValuesForEntitySets: " + set2compartments.size() + " EntitySets");
    }

    /**
     * Same as InstanceUtilities.getContainedInstances(): every instance reachable from the container through the
     * given attributes (followed on any instance having them), excluding the container itself.
     */
    private Set<SimpleInstance> getContained(SimpleInstance container, String... attributes) {
        Set<SimpleInstance> contained = new LinkedHashSet<>();
        Set<Long> checked = new HashSet<>();
        Deque<SimpleInstance> toCheck = new ArrayDeque<>();
        toCheck.add(container);
        while (!toCheck.isEmpty()) {
            SimpleInstance current = toCheck.poll();
            if (!checked.add(current.getDbId()))
                continue;
            if (current != container)
                contained.add(current);
            for (String attribute : attributes)
                toCheck.addAll(getValues(current, attribute));
        }
        return contained;
    }

    private Set<SimpleInstance> collectAttributeValues(Collection<SimpleInstance> instances, String attribute) {
        Map<Long, SimpleInstance> values = new HashMap<>();
        for (SimpleInstance inst : instances) {
            for (SimpleInstance value : getValues(inst, attribute))
                values.putIfAbsent(value.getDbId(), value);
        }
        return new HashSet<>(values.values());
    }

    // ------------------------------------------------------------------ reviewStatus

    /**
     * Port of StarSystemHelper.copyReviewStatusFromPriorSliceForPathways(): a Pathway whose hasEvent list (same
     * dbIds, same order) is unchanged since the previous slice gets back the previous reviewStatus if that one
     * was higher, and its structureModified list is reduced to the InstanceEdits the previous slice had.
     *
     * @return the pathways changed
     */
    public List<SimpleInstance> copyReviewStatus(PreviousSliceReader previousSlice) throws Exception {
        if (previousSlice == null) {
            logger.info("copyReviewStatus: no previous slice. Skipped.");
            return Collections.emptyList();
        }
        Map<String, SimpleInstance> star2instance = new HashMap<>();
        for (SimpleInstance inst : slice.values()) {
            if ("ReviewStatus".equals(inst.getSchemaClassName()))
                star2instance.put(inst.getDisplayName(), inst);
        }
        List<SimpleInstance> updated = new ArrayList<>();
        for (SimpleInstance inst : slice.values()) {
            if (!isa(inst, Pathway.class) || !hasField(inst, "reviewStatus"))
                continue;
            SimpleInstance reviewStatus = getValue(inst, "reviewStatus");
            String current = reviewStatus == null ? null : reviewStatus.getDisplayName();
            if (STARS.get(0).equals(current))
                continue; // Five stars: nothing to improve
            PreviousSliceReader.PriorPathway prior = previousSlice.fetchPathway(inst.getDbId());
            if (prior == null)
                continue;
            List<Long> hasEventIds = getValues(inst, "hasEvent").stream().map(SimpleInstance::getDbId).collect(Collectors.toList());
            if (!prior.hasEventIds.equals(hasEventIds))
                continue; // Applied to the same list of hasEvent only
            if (prior.reviewStatus == null || !STARS.contains(prior.reviewStatus))
                continue;
            if (stars(current) >= stars(prior.reviewStatus))
                continue;
            SimpleInstance priorStatus = star2instance.get(prior.reviewStatus);
            if (priorStatus == null) {
                logger.error("copyReviewStatus: ReviewStatus '" + prior.reviewStatus + "' is not in the slice. Cannot copy it to " + inst.getDbId());
                continue;
            }
            logger.info("Copying old reviewStatus for " + inst.getDbId() + " " + inst.getDisplayName() + ": " +
                        prior.reviewStatus + " -> " + current);
            inst.setAttribute("reviewStatus", shell(priorStatus));
            List<SimpleInstance> structureModified = getValues(inst, "structureModified");
            if (!structureModified.isEmpty()) {
                List<SimpleInstance> kept = structureModified.stream()
                                                             .filter(ie -> prior.structureModifiedIds.contains(ie.getDbId()))
                                                             .collect(Collectors.toList());
                if (kept.size() < structureModified.size())
                    setValues(inst, "structureModified", kept);
            }
            updated.add(inst);
        }
        logger.info("copyReviewStatus: " + updated.size() + " pathways changed");
        return updated;
    }

    // 5 for five stars, ..., 1 for one star, 0 for none or unknown
    private static int stars(String reviewStatus) {
        int index = reviewStatus == null ? -1 : STARS.indexOf(reviewStatus);
        return index < 0 ? 0 : STARS.size() - index;
    }

    // ------------------------------------------------------------------ clean-ups

    /**
     * Port of SlicingEngine.cleanUpPathwayFigures(): a Pathway keeps only its first figure.
     */
    public void cleanUpPathwayFigures() {
        int count = 0;
        for (SimpleInstance inst : slice.values()) {
            if (!isa(inst, Pathway.class))
                continue;
            List<SimpleInstance> figures = getValues(inst, "figure");
            if (figures.size() > 1) {
                setValues(inst, "figure", List.of(figures.get(0)));
                count++;
            }
        }
        logger.info("cleanUpPathwayFigures: " + count + " pathways changed");
    }

    /**
     * Port of SlicingEngine.cleanUpNegativePrecedingEvents(): NegativePrecedingEvent instances without
     * precedingEvent are removed from the slice and from the negativePrecedingEvent values referring to them.
     */
    public void cleanUpNegativePrecedingEvents() {
        Set<Long> toBeRemoved = new HashSet<>();
        for (SimpleInstance inst : slice.values()) {
            if (isa(inst, NegativePrecedingEvent.class) && getValues(inst, "precedingEvent").isEmpty())
                toBeRemoved.add(inst.getDbId());
        }
        if (toBeRemoved.isEmpty())
            return;
        for (SimpleInstance inst : slice.values()) {
            List<SimpleInstance> values = getValues(inst, "negativePrecedingEvent");
            if (values.stream().anyMatch(v -> toBeRemoved.contains(v.getDbId())))
                setValues(inst, "negativePrecedingEvent",
                          values.stream().filter(v -> !toBeRemoved.contains(v.getDbId())).collect(Collectors.toList()));
        }
        slice.keySet().removeAll(toBeRemoved);
        logger.info("cleanUpNegativePrecedingEvents: " + toBeRemoved.size() + " NegativePrecedingEvents removed");
    }

    // ------------------------------------------------------------------ release information

    /**
     * Replaces SlicingEngine.addReleaseNumber(): adds a Release instance to the slice, with the next dbId after the
     * largest one in the slice (the relational slice got the next auto-increment DB_ID, i.e. the same).
     * @return the new instance
     */
    public SimpleInstance addRelease(int releaseNumber, String releaseDate) {
        long dbId = slice.keySet().stream().mapToLong(Long::longValue).max().orElse(0L) + 1;
        SimpleInstance release = new SimpleInstance();
        release.setDbId(dbId);
        release.setSchemaClassName("Release");
        // Same as InstanceDisplayNameGenerator for _Release, e.g. "34 on 2010-09-30"
        release.setDisplayName(releaseNumber + " on " + releaseDate);
        release.setAttributes(new HashMap<>());
        release.setAttribute("releaseNumber", releaseNumber);
        release.setAttribute("releaseDate", releaseDate);
        slice.put(dbId, release);
        logger.info("Added Release " + release.getDisplayName() + " with dbId " + dbId);
        return release;
    }

    /**
     * Replaces the slice part of setStableIdReleased(): released = true for every StableIdentifier in the slice.
     * (Setting it in the source database is done separately, by GraphDBInstanceManager.)
     */
    public void setStableIdReleased() {
        int count = 0;
        for (SimpleInstance inst : slice.values()) {
            if (!isa(inst, StableIdentifier.class))
                continue;
            if (!Boolean.TRUE.equals(inst.getAttribute("released"))) {
                inst.setAttribute("released", Boolean.TRUE);
                count++;
            }
        }
        logger.info("setStableIdReleased: " + count + " StableIdentifiers set to released");
    }

    // ------------------------------------------------------------------ pathway diagrams

    /**
     * Converts a Cytoscape JSON file (curator-tool-ws diagram_cytoscape_dir) into a diagram. The default,
     * CytoscapJSToDiagramXMLConverter, needs the curator-tool-ws application context.
     */
    public interface CytoscapeConverter {
        RenderablePathway convert(File cytoscapeFile, Long diagramDbId) throws Exception;
    }

    /** What {@link #extractPathwayDiagrams} did. */
    public static class DiagramReport {
        public int fromCytoscape, fromXml, changedByReleaseFilter;
        public final List<Long> removedNoRepresentedPathway = new ArrayList<>();
        public final List<Long> removedNoLayout = new ArrayList<>();
        public final Map<Long, String> failedConversions = new LinkedHashMap<>();

        @Override
        public String toString() {
            return "Diagrams: " + fromCytoscape + " from Cytoscape JSON, " + fromXml + " from archived XML, " +
                   changedByReleaseFilter + " changed by removing unreleased events; removed: " +
                   removedNoRepresentedPathway.size() + " with no represented pathway in the slice, " +
                   removedNoLayout.size() + " with no layout " + removedNoLayout + "; failed Cytoscape conversions: " +
                   failedConversions.size();
        }
    }

    /**
     * Port of GraphDBSliceToRelTool.extractPathwayDiagrams(): for each PathwayDiagram in the slice,
     * <ol>
     * <li>keep only the represented pathways in the slice; remove the diagram if there is none;</li>
     * <li>take its layout from &lt;cytoscapeDir&gt;/&lt;dbId&gt;.json if the diagram has been edited in the
     *     curator tool, otherwise from &lt;xmlDir&gt;/&lt;dbId&gt;.xml (the storedATXML exported once by
     *     {@link DiagramXmlExporter}; the old method read it from MySQL); remove the diagram if there is neither;</li>
     * <li>remove the events that are not released, and what is drawn only for them
     *     (PathwayDiagramSlicingHelper.removeDoNotReleaseEvents(), looking things up in this slice);</li>
     * <li>store the diagram XML in the storedATXML attribute, and the new width and height if the diagram changed.
     *     (Graph mode takes the XML off before writing the graph and writes it into files; see
     *     GraphDBSliceToGraphTool.)</li>
     * </ol>
     * A Cytoscape file that cannot be converted falls back to the archived XML, and is reported; with
     * failOnConversionError, it is an error instead.
     */
    public DiagramReport extractPathwayDiagrams(File cytoscapeDir,
                                                File xmlDir,
                                                CytoscapeConverter cytoscapeConverter,
                                                boolean failOnConversionError) throws Exception {
        DiagramReport report = new DiagramReport();
        PathwayDiagramSlicingHelper helper = new PathwayDiagramSlicingHelper();
        PathwayDiagramSlicingHelper.SliceLookup lookup = this::getSliceStatus;
        List<SimpleInstance> diagrams = slice.values().stream()
                                             .filter(i -> "PathwayDiagram".equals(i.getSchemaClassName()))
                                             .sorted(Comparator.comparing(SimpleInstance::getDbId))
                                             .collect(Collectors.toList());
        for (SimpleInstance diagramInst : diagrams) {
            Long dbId = diagramInst.getDbId();
            List<SimpleInstance> represented = getValues(diagramInst, "representedPathway");
            if (represented.isEmpty()) {
                logger.info("Removing PathwayDiagram " + dbId + " since its representedPathway is not in the slice.");
                report.removedNoRepresentedPathway.add(dbId);
                continue;
            }
            setValues(diagramInst, "representedPathway", represented);
            if (represented.size() > 1 && represented.stream().allMatch(p -> !getValues(p, "disease").isEmpty())) {
                logger.error("Cannot find a normal representedPathway for PathwayDiagram " + dbId);
                report.removedNoLayout.add(dbId);
                continue; // The old method left it without XML, so it was removed
            }
            String xml = null;
            File cytoscapeFile = cytoscapeDir == null ? null : new File(cytoscapeDir, dbId + ".json");
            if (cytoscapeFile != null && cytoscapeFile.exists()) {
                try {
                    // Parsed back from this XML below, as the old method did: the converted diagram may hold
                    // objects the XML does not keep (e.g. links without both ends), which would otherwise
                    // count as removed by the release filter and make it rewrite the diagram.
                    xml = helper.generateXML(cytoscapeConverter.convert(cytoscapeFile, dbId));
                    report.fromCytoscape++;
                }
                catch (Exception e) {
                    logger.error("Cannot convert " + cytoscapeFile + " for PathwayDiagram " + dbId +
                                 ". Falling back to the archived diagram XML: " + e, e);
                    report.failedConversions.put(dbId, cytoscapeFile + ": " + e);
                    xml = null;
                }
            }
            if (xml == null) {
                File xmlFile = new File(xmlDir, dbId + ".xml");
                if (xmlFile.exists()) {
                    xml = new String(Files.readAllBytes(xmlFile.toPath()), StandardCharsets.UTF_8);
                    report.fromXml++;
                }
            }
            if (xml == null || xml.isEmpty()) {
                logger.error("No diagram XML for PathwayDiagram " + dbId + ". This instance will not be in the slice.");
                report.removedNoLayout.add(dbId);
                continue;
            }
            RenderablePathway diagram = helper.openDiagram(xml);
            if (diagram == null) {
                logger.error("Cannot parse the diagram XML of PathwayDiagram " + dbId + ". Kept as it is.");
            }
            else if (helper.removeDoNotReleaseEvents(diagram,
                                                     diagramInst.getDisplayName(),
                                                     lookup,
                                                     () -> getContainedPathwayIds(represented))) {
                xml = helper.generateXML(diagram);
                Dimension size = RenderUtility.getDimension(diagram);
                diagramInst.setAttribute("width", size.width);
                diagramInst.setAttribute("height", size.height);
                report.changedByReleaseFilter++;
            }
            diagramInst.setAttribute("storedATXML", xml);
        }
        slice.keySet().removeAll(report.removedNoRepresentedPathway);
        slice.keySet().removeAll(report.removedNoLayout);
        logger.info("extractPathwayDiagrams: " + report);
        if (!report.failedConversions.isEmpty()) {
            String text = report.failedConversions.size() + " Cytoscape JSON diagram file(s) could not be converted. " +
                          "The archived diagram XML is used for them, so recent drawing changes are NOT in the slice: " +
                          report.failedConversions;
            logger.error(text);
            if (failOnConversionError)
                throw new IllegalStateException(text);
        }
        return report;
    }

    /** The slice as seen by the diagram clean-up. */
    private PathwayDiagramSlicingHelper.SliceStatus getSliceStatus(Long dbId) {
        SimpleInstance inst = slice.get(dbId);
        if (inst == null)
            return PathwayDiagramSlicingHelper.SliceStatus.NOT_IN_SLICE;
        if (!isa(inst, Event.class))
            return PathwayDiagramSlicingHelper.SliceStatus.NO_RELEASE_FLAG;
        return Boolean.TRUE.equals(inst.getAttribute("doRelease")) ?
               PathwayDiagramSlicingHelper.SliceStatus.RELEASED :
               PathwayDiagramSlicingHelper.SliceStatus.NOT_RELEASED;
    }

    /** Same as InstanceUtilities.getContainedEvents(), Pathways only. */
    private Set<Long> getContainedPathwayIds(List<SimpleInstance> pathways) {
        Set<Long> ids = new HashSet<>();
        for (SimpleInstance pathway : pathways) {
            for (SimpleInstance event : getContained(pathway, "hasEvent", "hasMember")) {
                if (isa(event, Pathway.class))
                    ids.add(event.getDbId());
            }
        }
        return ids;
    }

    // ------------------------------------------------------------------ helpers

    private boolean isa(SimpleInstance inst, Class<? extends DatabaseObject> cls) {
        if (inst.getSchemaClassName() == null)
            return false;
        try {
            return cls.isAssignableFrom(mapper.getModelClass(inst.getSchemaClassName()));
        }
        catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean hasField(SimpleInstance inst, String field) {
        return mapper.hasField(mapper.getModelClass(inst.getSchemaClassName()), field);
    }

    /**
     * @return the full instances (from the slice) referred to by an attribute, in order. References to instances
     * not in the slice are skipped.
     */
    List<SimpleInstance> getValues(SimpleInstance inst, String attribute) {
        Object value = inst.getAttribute(attribute);
        if (value == null)
            return Collections.emptyList();
        Collection<?> values = value instanceof Collection ? (Collection<?>) value : List.of(value);
        List<SimpleInstance> rtn = new ArrayList<>(values.size());
        for (Object v : values) {
            Long dbId = SliceGraphWriter.getDbId(v);
            SimpleInstance full = dbId == null ? null : slice.get(dbId);
            if (full != null)
                rtn.add(full);
        }
        return rtn;
    }

    private SimpleInstance getValue(SimpleInstance inst, String attribute) {
        List<SimpleInstance> values = getValues(inst, attribute);
        return values.isEmpty() ? null : values.get(0);
    }

    private void setValues(SimpleInstance inst, String attribute, List<SimpleInstance> values) {
        if (values.isEmpty())
            removeAttribute(inst, attribute);
        else
            inst.setAttribute(attribute, values.stream().map(SlicePostProcessor::shell).collect(Collectors.toList()));
    }

    private static void removeAttribute(SimpleInstance inst, String attribute) {
        if (inst.getAttributes() != null)
            inst.getAttributes().remove(attribute);
    }

    static SimpleInstance shell(SimpleInstance inst) {
        SimpleInstance shell = new SimpleInstance();
        shell.setDbId(inst.getDbId());
        shell.setDisplayName(inst.getDisplayName());
        shell.setSchemaClassName(inst.getSchemaClassName());
        return shell;
    }

    /** Same order as InstanceUtilities.sortInstances(): displayName, then dbId. */
    private static List<SimpleInstance> sortByDisplayName(Collection<SimpleInstance> instances) {
        List<SimpleInstance> list = new ArrayList<>(instances);
        list.sort(Comparator.comparing((SimpleInstance i) -> i.getDisplayName() == null ? "" : i.getDisplayName())
                            .thenComparing(SimpleInstance::getDbId));
        return list;
    }
}
