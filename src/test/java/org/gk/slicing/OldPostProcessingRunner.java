package org.gk.slicing;

import java.util.List;
import java.util.Map;

import org.gk.model.GKInstance;

/**
 * Test helper: runs the existing GKInstance post-processing steps of SlicingEngine one at a time, unchanged, on a
 * given slice, so that they can be compared with their SimpleInstance ports (SlicePostProcessor).
 *
 * In this package to reach the protected methods of the slicing engine.
 */
public class OldPostProcessingRunner extends GraphDBSliceToRelTool {

    public void setSliceMap(Map<Long, GKInstance> sliceMap) {
        this.sliceMap = sliceMap;
    }

    /**
     * Sets the targetDBA field itself. GraphDBSliceToRelTool.setTargetDBA() only configures the conversion
     * manager; in the real pipeline the field is set as a side effect of prepareTargetDatabase().
     */
    public void setTargetDBAField(org.gk.persistence.MySQLAdaptor dba) {
        this.targetDBA = dba;
    }

    public Map<Long, GKInstance> getSliceMap() {
        return sliceMap;
    }

    public void runExtractPathwayDiagrams() throws Exception {
        extractPathwayDiagrams();
    }

    public void runAddReleaseStatus() throws Exception {
        addReleaseStatus();
    }

    public void runFillIncludedLocationForComplex() throws Exception {
        fillIncludedLocationForComplex();
    }

    public void runFillAttributeValuesForEntitySets() throws Exception {
        fillAttributeValuesForEntitySets();
    }

    public List<GKInstance> runCopyReviewStatus() throws Exception {
        return copyReviewStatus();
    }

    public void runCleanUpPathwayFigures() throws Exception {
        cleanUpPathwayFigures();
    }

    public void runCleanUpNegativePrecedingEvents() throws Exception {
        cleanUpNegativePrecedingEvents();
    }
}
