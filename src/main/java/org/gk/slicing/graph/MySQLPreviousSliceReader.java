package org.gk.slicing.graph;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.gk.model.GKInstance;
import org.gk.model.ReactomeJavaConstants;
import org.gk.persistence.MySQLAdaptor;

/**
 * {@link PreviousSliceReader} for a relational previous slice: the same lookups as
 * StarSystemHelper.copyReviewStatusFromPriorSliceForPathways().
 */
public class MySQLPreviousSliceReader implements PreviousSliceReader {
    private final MySQLAdaptor dba;

    public MySQLPreviousSliceReader(MySQLAdaptor dba) {
        this.dba = dba;
    }

    @Override
    public PriorPathway fetchPathway(Long dbId) throws Exception {
        GKInstance inst = dba.fetchInstance(dbId);
        if (inst == null || !inst.getSchemClass().isa(ReactomeJavaConstants.Pathway))
            return null;
        if (!inst.getSchemClass().isValidAttribute("reviewStatus"))
            return null; // Old model
        List<Long> hasEventIds = new ArrayList<>();
        List<?> hasEvent = inst.getAttributeValuesList(ReactomeJavaConstants.hasEvent);
        if (hasEvent != null)
            hasEvent.forEach(e -> hasEventIds.add(((GKInstance) e).getDBID()));
        GKInstance reviewStatus = (GKInstance) inst.getAttributeValue("reviewStatus");
        Set<Long> structureModifiedIds = new HashSet<>();
        List<?> structureModified = inst.getAttributeValuesList("structureModified");
        if (structureModified != null)
            structureModified.forEach(e -> structureModifiedIds.add(((GKInstance) e).getDBID()));
        return new PriorPathway(hasEventIds,
                                reviewStatus == null ? null : reviewStatus.getDisplayName(),
                                structureModifiedIds);
    }
}
