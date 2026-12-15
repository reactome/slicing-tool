package org.gk.slicing.graph;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.neo4j.core.Neo4jClient;

/**
 * Reads node properties from the source (curator) graph that exist only in the graph and cannot be derived
 * from a SimpleInstance, so that {@link SliceGraphWriter} can copy them into the slice
 * (see {@link SliceGraphWriter#setCopiedProperties(Map)}):
 * <ul>
 * <li>DeletedInstance.deletedStId: graph-importer computed it from the relational deletedStableIdentifier,
 *     which does not exist in the graph model.</li>
 * </ul>
 * They are not added to the SimpleInstance attributes because they are not curation attributes: the
 * relational slicing path would reject them.
 *
 * ReferenceEntity.moleculeType is deliberately not copied. graph-core sets it in the constructors of the
 * ReferenceEntity classes (Protein, Entity, Chemical, ChemicalDrug), so in the curator graph only the nodes saved
 * through curator-tool-ws have it; copying would carry that patchiness into the slice. It is left out of the slice.
 */
public class SourcePropertyReader {
    private static final Logger logger = LoggerFactory.getLogger(SourcePropertyReader.class);

    public static final List<String> COPIED_PROPERTIES = List.of("deletedStId");
    private static final int BATCH_SIZE = 5000;

    private final Neo4jClient client;

    public SourcePropertyReader(Neo4jClient client) {
        this.client = client;
    }

    /**
     * @return dbId to the non-null values of {@link #COPIED_PROPERTIES}, for the dbIds having any
     */
    public Map<Long, Map<String, Object>> read(Collection<Long> dbIds) {
        return read(dbIds, COPIED_PROPERTIES);
    }

    public Map<Long, Map<String, Object>> read(Collection<Long> dbIds, List<String> keys) {
        long time = System.currentTimeMillis();
        Map<Long, Map<String, Object>> rtn = new HashMap<>();
        List<Long> ids = new ArrayList<>(dbIds);
        String query = "MATCH (n:DatabaseObject) WHERE n.dbId IN $ids " +
                       "WITH n, [k IN $keys WHERE n[k] IS NOT NULL | [k, n[k]]] AS pairs " +
                       "WHERE size(pairs) > 0 " +
                       "RETURN n.dbId AS dbId, pairs";
        for (int i = 0; i < ids.size(); i += BATCH_SIZE) {
            List<Long> batch = ids.subList(i, Math.min(i + BATCH_SIZE, ids.size()));
            for (Map<String, Object> row : client.query(query)
                                                 .bind(batch).to("ids")
                                                 .bind(keys).to("keys")
                                                 .fetch().all()) {
                Map<String, Object> properties = new HashMap<>();
                for (Object pair : (Collection<?>) row.get("pairs")) {
                    List<?> keyValue = (List<?>) pair;
                    properties.put((String) keyValue.get(0), keyValue.get(1));
                }
                rtn.put(((Number) row.get("dbId")).longValue(), properties);
            }
        }
        logger.info("Read " + keys + " from the source graph for " + rtn.size() + " of " + ids.size() +
                    " instances in " + (System.currentTimeMillis() - time) + " ms");
        return rtn;
    }
}
