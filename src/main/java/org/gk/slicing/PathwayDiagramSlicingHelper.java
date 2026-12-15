/*
 * Created on Mar 17, 2010
 *
 */
package org.gk.slicing;

import java.awt.Dimension;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.gk.model.GKInstance;
import org.gk.model.InstanceUtilities;
import org.gk.model.ReactomeJavaConstants;
import org.gk.persistence.DiagramGKBReader;
import org.gk.persistence.DiagramGKBWriter;
import org.gk.persistence.MySQLAdaptor;
import org.gk.persistence.Project;
import org.gk.render.EntitySetAndEntitySetLink;
import org.gk.render.EntitySetAndMemberLink;
import org.gk.render.FlowLine;
import org.gk.render.HyperEdge;
import org.gk.render.Node;
import org.gk.render.ProcessNode;
import org.gk.render.RenderUtility;
import org.gk.render.Renderable;
import org.gk.render.RenderableCompartment;
import org.gk.render.RenderablePathway;
import org.gk.schema.InvalidAttributeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * This class is used to handle pathway diagram related activities during slicing.
 * @author wgm
 *
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public class PathwayDiagramSlicingHelper {
    // Logger for this class.
    private final static Logger logger = LoggerFactory.getLogger(PathwayDiagramSlicingHelper.class);
    protected boolean isInDev = false;
    // Cached for helping diagram processing
    private DiagramGKBReader diagramReader;
    private DiagramGKBWriter diagramWriter;
    
    public PathwayDiagramSlicingHelper() {
        diagramReader = new DiagramGKBReader();
        diagramWriter = new DiagramGKBWriter();
    }
    
    /**
     * How the slice sees an object drawn in a diagram.
     */
    public enum SliceStatus {
        NOT_IN_SLICE,
        RELEASED,        // _doRelease is true
        NOT_RELEASED,    // _doRelease is false or not set
        NO_RELEASE_FLAG  // In the slice, but not an Event (no _doRelease)
    }

    /**
     * Looks up objects drawn in a diagram in the slice. Lets the diagram clean-up work on any representation of
     * the slice: GKInstances (relational) or SimpleInstances (graph).
     */
    public interface SliceLookup {
        SliceStatus getStatus(Long dbId) throws Exception;
    }

    /**
     * Supplies the dbIds of the pathways contained (through hasEvent and hasMember, at any depth) by the pathways a
     * diagram represents. Only called when the diagram has something to remove.
     */
    public interface ContainedPathwayIds {
        Set<Long> get() throws Exception;
    }

    public void removeDoNotReleaseEvents(GKInstance diagramInstance,
                                         MySQLAdaptor dba) throws Exception {
        RenderablePathway diagram = diagramReader.openDiagram(diagramInstance);
        if (diagram == null) {
            logger.error("Cannot parse diagram. No XML string or empty string: " + diagramInstance);
            return;
        }
        removeDoNotReleaseEvents(diagram, diagramInstance, dba);
    }

    /**
     * This method is used to remove doNotRelease events and its linked objects.
     * @param diagram
     * @param diagramInstance
     * @throws Exception
     */
    public void removeDoNotReleaseEvents(RenderablePathway diagram,
                                         GKInstance diagramInstance,
                                         MySQLAdaptor dba) throws Exception {
        boolean changed = removeDoNotReleaseEvents(diagram,
                                                   diagramInstance.getDisplayName(),
                                                   createLookup(dba),
                                                   () -> getContainedPathwayIds(diagramInstance));
        if (!changed)
            return;
        // Make changes to the diagram instance
        // Dimension may be changed because of the above removable
        Dimension size = RenderUtility.getDimension(diagram);
        // Make sure these changes should never be written back to the sourceDBA during slicing
        diagramInstance.setAttributeValue(ReactomeJavaConstants.width,
                                          size.width);
        diagramInstance.setAttributeValue(ReactomeJavaConstants.height,
                                          size.height);
        diagramInstance.setAttributeValue(ReactomeJavaConstants.storedATXML,
                                          generateXML(diagram));
    }

    /**
     * The slice as seen through a MySQLAdaptor: an instance is in the slice if the adaptor can fetch it (during
     * slicing, from its cache of the converted slice instances).
     */
    private SliceLookup createLookup(MySQLAdaptor dba) {
        return dbId -> {
            GKInstance instance = dba.fetchInstance(dbId);
            if (instance == null)
                return SliceStatus.NOT_IN_SLICE;
            if (instance.getSchemClass() == null) {
                // e.g. a GKInstance converted from a graph instance whose class has no relational counterpart
                logger.warn("Instance " + dbId + " (" + instance.getDisplayName() + ") has no schema class. Treated as not in the slice.");
                return SliceStatus.NOT_IN_SLICE;
            }
            if (!instance.getSchemClass().isValidAttribute(ReactomeJavaConstants._doRelease))
                return SliceStatus.NO_RELEASE_FLAG;
            Boolean doRelease = (Boolean) instance.getAttributeValue(ReactomeJavaConstants._doRelease);
            return doRelease != null && doRelease ? SliceStatus.RELEASED : SliceStatus.NOT_RELEASED;
        };
    }

    private Set<Long> getContainedPathwayIds(GKInstance diagramInstance) throws Exception {
        List<GKInstance> representedPathways = diagramInstance.getAttributeValuesList(ReactomeJavaConstants.representedPathway);
        if (representedPathways == null)
            return Collections.emptySet();
        return InstanceUtilities.getContainedEvents(representedPathways).stream()
                .filter(e -> e.getSchemClass().isa(ReactomeJavaConstants.Pathway))
                .map(e -> e.getDBID())
                .collect(Collectors.toSet());
    }

    public RenderablePathway openDiagram(String xml) throws Exception {
        return diagramReader.openDiagram(xml);
    }

    public String generateXML(RenderablePathway diagram) throws Exception {
        return diagramWriter.generateXMLString(new Project(diagram));
    }

    /**
     * Removes events that are not released (not in the slice, or _doRelease not true) from a diagram, with the
     * objects drawn only for them, then orphan pathway nodes and empty compartments.
     * @param diagramName for logging
     * @return true if the diagram has been changed
     */
    public boolean removeDoNotReleaseEvents(RenderablePathway diagram,
                                            String diagramName,
                                            SliceLookup lookup,
                                            ContainedPathwayIds containedPathwayIds) throws Exception {
        List<Renderable> components = diagram.getComponents();
        if (components == null || components.size() == 0)
            return false;
        Set<Renderable> toBeRemoved = new HashSet<Renderable>();
        for (Renderable r : components) {
            if (r.getReactomeId() == null)
                continue;
            SliceStatus status = lookup.getStatus(r.getReactomeId());
            if (status == SliceStatus.NOT_IN_SLICE) {
                logger.warn(r.getReactomeId() + " in " +  diagramName + " is not in the slice databasae!");
                // Remove it if it is an Event. RenderablePathway is included here too since a Reaction
                // or BlackBoxEvent can end up rendered as a RenderablePathway node in storedATXML.
                if (r instanceof ProcessNode || r instanceof RenderablePathway || r instanceof HyperEdge) {
                    processDoNotReleaseEvent(r,
                                             toBeRemoved,
                                             lookup);
                }
                continue;
            }
            if (status == SliceStatus.NO_RELEASE_FLAG || status == SliceStatus.RELEASED)
                continue;
            processDoNotReleaseEvent(r,
                                     toBeRemoved,
                                     lookup);
        }
        // Sanity check: some nodes may be linked to doNotRelease ProcessNode via FlowLines. These nodes should
        // be removed too.
        List<Node> more = new ArrayList<Node>();
        for (Renderable r : toBeRemoved) {
            if (r instanceof FlowLine) {
                FlowLine line = (FlowLine) r;
                List<Node> nodes = line.getConnectedNodes();
                for (Node node : nodes) {
                    if (toBeRemoved.contains(node))
                        continue;
                    // If it is a ProcessNode, it should be kept since it should be
                    // tested before
                    if (node instanceof ProcessNode)
                        continue;
                    List<HyperEdge> edges = node.getConnectedReactions();
                    if (isToBeRemoved(edges, toBeRemoved))
                        more.add(node);
                }
            }
        }
        toBeRemoved.addAll(more);
        if (toBeRemoved.size() == 0)
            return false; // Nothing has been done
        // Clear-up EntitySetAndMember links if any
        List<FlowLine> linksToBeRemoved = new ArrayList<FlowLine>();
        for (Renderable r : components) {
            if (r instanceof FlowLine) {
                FlowLine link = (FlowLine) r;
                Node input = link.getInputNode(0);
                Node output = link.getOutputNode(0);
                if (input == null || output == null ||
                    toBeRemoved.contains(input) || toBeRemoved.contains(output))
                    linksToBeRemoved.add(link);
            }
        }
        toBeRemoved.addAll(linksToBeRemoved);
        // Remove all links 
        for (Renderable r : toBeRemoved)
            r.clearConnectWidgets();
        diagram.getComponents().removeAll(toBeRemoved);
        
        // Two more extra steps to do cleaning.
        checkOrphanProcessNodes(diagram, containedPathwayIds.get());
        checkCompartments(diagram);
        return true;
    }
    
    /**
     * Check compartments and remove those compartments don't contain any objects.
     * @param diagram
     * @throws Exception
     */
    private void checkCompartments(RenderablePathway diagram) throws Exception {
        // Get the current compartments
        List<RenderableCompartment> compartments = new ArrayList<>();
        for (Object r : diagram.getComponents()) {
            if (r instanceof RenderableCompartment) {
                compartments.add((RenderableCompartment)r);
            }
        }
        // Check at least once
        int currentSize = 0;
        do {
            currentSize = compartments.size();
            for (Iterator<RenderableCompartment> it = compartments.iterator(); it.hasNext();) {
                RenderableCompartment compartment = it.next();
                List<Renderable> contained = compartment.getComponents();
                if (contained == null)
                    contained = Collections.EMPTY_LIST;
                boolean removed = true;
                for (Renderable node : contained) {
                    if (diagram.getComponents().contains(node)) {
                        removed = false;
                        break;
                    }
                }
                if (removed) {
                    diagram.getComponents().remove(compartment);
                    it.remove();
                }
            }
        }
        while (currentSize > compartments.size()); // Means some compartments have been deleted.
    }
    
    /**
     * Check ProcessNodes (pathways) and delete orphan ProcessNodes that are not contained by pathways
     * represented by diagramInstance.
     * @param diagram
     * @param diagramInstance
     * @throws Exception
     */
    private void checkOrphanProcessNodes(RenderablePathway diagram,
                                         Set<Long> containedEventDBIDs) throws Exception {
        List<Renderable> toBeRemoved = new ArrayList<>();
        for (Object r : diagram.getComponents()) {
            if (r instanceof ProcessNode) {
                ProcessNode processNode = (ProcessNode) r;
                List<HyperEdge> edges = processNode.getConnectedReactions();
                if (edges.size() == 0 && !containedEventDBIDs.contains(processNode.getReactomeId())) {
                    toBeRemoved.add(processNode);
                }
            }
        }
        // There is no need to clear up connections. Just remove these nodes.
        diagram.getComponents().removeAll(toBeRemoved); 
    }
    
    private boolean isToBeRemoved(List<HyperEdge> edges,
                                  Set<Renderable> toBeRemoved) {
        for (HyperEdge edge : edges) {
            if (!toBeRemoved.contains(edge))
                return false;
        }
        return true;
    }
    
    /**
     * A helper method to grep objects should be removed.
     * @param r
     * @param toBeRemoved
     */
    private void processDoNotReleaseEvent(Renderable r,
                                          Set<Renderable> toBeRemoved,
                                          SliceLookup lookup) throws Exception {
        toBeRemoved.add(r);
        // There are only two types of renderables that have _doRelease = False
        if (r instanceof ProcessNode) {
            List<HyperEdge> edges = ((ProcessNode)r).getConnectedReactions();
            for (HyperEdge edge : edges) {
                if (edge instanceof FlowLine) {
                    toBeRemoved.add(edge);
                }
            }
        }
        else if (r instanceof HyperEdge) {
            HyperEdge edge = (HyperEdge) r;
            // Want to check linked nodes
            List<Node> linked = edge.getConnectedNodes();
            for (Node node : linked) {
                // Check if node should be removed. If a node is linked to doNotRelease events only,
                // this node should be removed. Otherwise, keep it.
                List<HyperEdge> connectedReactions = node.getConnectedReactions();
                boolean needRemove = true;
                for (HyperEdge connectedEdge : connectedReactions) {
                    if (connectedEdge instanceof EntitySetAndMemberLink ||
                        connectedEdge instanceof EntitySetAndEntitySetLink)
                        continue; // Should not be considered a valid criteria to keep a Node.
                    // As of October 17, 2023: A node connected to others via FlowLine may need to be deleted
                    // regardless if it is connected to a ProcessNode with _doRelease = True.
                    if (connectedEdge.getReactomeId() == null) { // Just a flowline
//                        needRemove = false;
                        continue;
                    }
                    SliceStatus status = lookup.getStatus(connectedEdge.getReactomeId());
                    if (status == SliceStatus.NOT_IN_SLICE) {
//                        needRemove = false;
//                        break; // This has been linked to some FlowLines
                        continue; // Check others. Should not come here really. Maybe there is some reaction deleted.
                    }
                    if (status == SliceStatus.RELEASED) {
                        needRemove = false;
                        break; // Nothing to worry
                    }
                }
                if (needRemove)
                    toBeRemoved.add(node);
            }
        }
    }
    
    
    /**
     * This method is used to load contained sub-pathway diagrams for a passed diagram.
     * @param diagram
     * @return
     * @throws Exception
     */
    public Set<GKInstance> loadContainedSubPathways(GKInstance diagram,
                                                    MySQLAdaptor dba) throws Exception {
        Set<GKInstance> subDiagrams = new HashSet<GKInstance>();
        // Read the diagram
        loadContainedSubPathways(diagram, 
                                 dba,
                                 subDiagrams);
        return subDiagrams;
    }

    private void loadContainedSubPathways(GKInstance diagram, 
                                          MySQLAdaptor dba,
                                          Set<GKInstance> subDiagrams) throws InvalidAttributeException, Exception {
        String xml = (String) diagram.getAttributeValue(ReactomeJavaConstants.storedATXML);
        RenderablePathway rDiagram = diagramReader.openDiagram(xml);
        //removeDoNotReleaseEvents(rDiagram, diagram, dba);
        List components = rDiagram.getComponents();
        if (components != null) {
            for (Iterator it = components.iterator(); it.hasNext();) {
                Renderable r = (Renderable) it.next();
                Long reactomeId = r.getReactomeId();
                if (reactomeId == null)
                    continue; // In case for notes
                GKInstance instance = dba.fetchInstance(reactomeId);
                if (instance == null) { // Want to make it work in is in dev
                    logger.warn(diagram.getDisplayName() + " has an object not in the database: " + reactomeId); // Should never occur
                    continue;
                    //throw new IllegalStateException(diagram.getDisplayName() + " has an object not in the database: " + reactomeId); // Should never occur
                }
                if (instance.getSchemClass().isa(ReactomeJavaConstants.Pathway)) {
                    // Check if this is a releasable pathway
                    Boolean doRelease = (Boolean) instance.getAttributeValue(ReactomeJavaConstants._doRelease);
                    if (doRelease == null || !doRelease)
                        continue; // It is a _doRelease false pathway
                    GKInstance subDiagram = fetchDiagramForPathway(instance, dba);
                    if (subDiagram == null) {
                        //if (isInDev)
                        //    continue;
                        logger.warn("\"" + diagram.getDisplayName() + "\" has a pathway node has no diagram associated: " + reactomeId);
                        continue; 
                        //throw new IllegalStateException("\"" + diagram.getDisplayName() + "\" has a pathway node has no diagram associated: " + reactomeId);
                    }
                    if (!subDiagrams.contains(subDiagram)) {
                        subDiagrams.add(subDiagram);
                        loadContainedSubPathways(subDiagram,
                                                 dba,
                                                 subDiagrams);
                    }
                }
            }
        }
    }
    
    protected GKInstance fetchDiagramForPathway(GKInstance pathway,
                                                MySQLAdaptor dba) throws Exception {
        Collection collection = dba.fetchInstanceByAttribute(ReactomeJavaConstants.PathwayDiagram,
                                                             ReactomeJavaConstants.representedPathway,
                                                             "=",
                                                             pathway);    
        if (collection == null || collection.size() == 0)
            return null;
        // Pick up the first one only
        return (GKInstance) collection.iterator().next();
    }

    
}
