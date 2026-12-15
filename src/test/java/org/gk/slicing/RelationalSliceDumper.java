package org.gk.slicing;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.gk.model.GKInstance;
import org.gk.model.InstanceDisplayNameGenerator;
import org.gk.model.ReactomeJavaConstants;
import org.gk.persistence.MySQLAdaptor;
import org.reactome.curation.model.SimpleInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Test helper: dumps a set of extracted SimpleInstances into a new relational slice database with the
 * existing relational code path, unchanged: SimpleInstance -> GKInstance (GraphToRelInstanceConvertManager),
 * then SlicingEngine.dumpInstances() and addFrontPage(). Post-processing is not run, so the result can be
 * compared with a graph written directly from the same SimpleInstances.
 *
 * In this package to reach the protected methods of the slicing engine.
 */
public class RelationalSliceDumper extends GraphDBSliceToRelTool {
    private static final Logger logger = LoggerFactory.getLogger(RelationalSliceDumper.class);

    /**
     * @param instances   the extracted slice
     * @param topLevelIds used for the FrontPage instance
     * @return the number of instances dumped
     */
    public int dump(Map<Long, SimpleInstance> instances, List<Long> topLevelIds,
                    String targetHost, String targetDbName, String targetUser, String targetPwd, int targetPort)
            throws Exception {
        setTargetDbHost(targetHost);
        setTargetDbName(targetDbName);
        setTargetDbUser(targetUser);
        setTargetDbPwd(targetPwd);
        setTargetDbPort(targetPort);
        // Fails if the database exists already (mysqladmin create)
        if (!prepareTargetDatabase())
            throw new IllegalStateException("Cannot create the relational slice database " + targetDbName);
        MySQLAdaptor targetDBA = new MySQLAdaptor(targetHost, targetDbName, targetUser, targetPwd, targetPort);
        setTargetDBA(targetDBA);
        setTopLevelIDs(topLevelIds);

        GraphToRelInstanceConvertManager converter = GraphToRelInstanceConvertManager.getInstance();
        converter.setMySQLAdaptor(targetDBA);
        for (SimpleInstance inst : instances.values())
            converter.convertGraphToRelInstance(inst, instances);
        Map<Long, GKInstance> converted = new HashMap<>(converter.getConvertedInstances());
        resetEmptyDateTimes(converted);
        logger.info("Converted " + converted.size() + " instances into GKInstances");

        sliceMap = converted;
        dumpInstances();
        addFrontPage();
        long count = targetDBA.getClassInstanceCount(ReactomeJavaConstants.DatabaseObject);
        logger.info("Instances in " + targetDbName + ": " + count + " (including the FrontPage)");
        return (int) count;
    }

    /** Same as GraphDBSliceToRelTool.resetEmptyDatetimeInInstanceEdits(), which is private. */
    private void resetEmptyDateTimes(Map<Long, GKInstance> instances) throws Exception {
        for (GKInstance instance : instances.values()) {
            if (!instance.getSchemClass().getName().equals(ReactomeJavaConstants.InstanceEdit))
                continue;
            String dateTime = (String) instance.getAttributeValue(ReactomeJavaConstants.dateTime);
            if ("0000-00-00 00:00:00".equals(dateTime)) {
                instance.setAttributeValue(ReactomeJavaConstants.dateTime, "2000-01-01 00:00:01");
                InstanceDisplayNameGenerator.setDisplayName(instance);
            }
        }
    }
}
