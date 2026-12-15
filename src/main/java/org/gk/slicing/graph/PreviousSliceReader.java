package org.gk.slicing.graph;

import java.util.List;
import java.util.Set;

/**
 * Reads what {@link SlicePostProcessor#copyReviewStatus(PreviousSliceReader)} needs about a pathway from the
 * previous release's slice. The previous slice is relational for the first graph-based release and a graph
 * database afterwards, hence the two implementations.
 */
public interface PreviousSliceReader {

    /**
     * What the previous slice has for one pathway.
     */
    class PriorPathway {
        public final List<Long> hasEventIds;
        // display name, e.g. "five stars"; null if none
        public final String reviewStatus;
        public final Set<Long> structureModifiedIds;

        public PriorPathway(List<Long> hasEventIds, String reviewStatus, Set<Long> structureModifiedIds) {
            this.hasEventIds = hasEventIds;
            this.reviewStatus = reviewStatus;
            this.structureModifiedIds = structureModifiedIds;
        }
    }

    /**
     * @return null if there is no Pathway with this dbId in the previous slice
     */
    PriorPathway fetchPathway(Long dbId) throws Exception;
}
