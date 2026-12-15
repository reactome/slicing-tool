package org.gk.slicing.graph;

import java.util.Collection;

import org.reactome.server.graph.domain.model.DatabaseObject;

/**
 * Normalizes SimpleInstance attribute values into types Neo4j can store as node properties.
 * Neo4j has a single 64-bit INTEGER and a single FLOAT type, and no list properties of mixed types, so:
 * integral numbers become Long, fractional ones Double, and collections typed arrays.
 */
public final class PropertyValues {

    private PropertyValues() {
    }

    /**
     * @return the normalized value, or null if there is nothing to store (null or an empty collection)
     * @throws IllegalArgumentException for values that cannot be a property (e.g. an instance reference)
     */
    public static Object toPropertyValue(Object value) {
        if (value == null)
            return null;
        if (value instanceof String || value instanceof Boolean)
            return value;
        if (value instanceof Long)
            return value;
        if (value instanceof Integer || value instanceof Short || value instanceof Byte)
            return ((Number) value).longValue();
        if (value instanceof Double)
            return value;
        if (value instanceof Float)
            return ((Float) value).doubleValue();
        if (value instanceof Enum<?>)
            return ((Enum<?>) value).name();
        if (value instanceof DatabaseObject)
            throw new IllegalArgumentException("An instance reference cannot be a property: " + value);
        if (value instanceof Collection<?>)
            return toArray((Collection<?>) value);
        if (value.getClass().isArray())
            return value; // Assume already normalized
        if (value instanceof Character)
            return value.toString();
        throw new IllegalArgumentException("Unsupported property value type " + value.getClass().getName() + ": " + value);
    }

    private static Object toArray(Collection<?> values) {
        int size = 0;
        boolean allStrings = true, allIntegral = true, allFloating = true, allBooleans = true;
        for (Object v : values) {
            if (v == null)
                continue;
            if (v instanceof DatabaseObject)
                throw new IllegalArgumentException("An instance reference cannot be a property: " + v);
            size++;
            allStrings &= v instanceof String;
            allIntegral &= v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte;
            allFloating &= v instanceof Double || v instanceof Float || v instanceof Long || v instanceof Integer;
            allBooleans &= v instanceof Boolean;
        }
        if (size == 0)
            return null;
        int i = 0;
        if (allStrings) {
            String[] rtn = new String[size];
            for (Object v : values)
                if (v != null)
                    rtn[i++] = (String) v;
            return rtn;
        }
        if (allIntegral) {
            long[] rtn = new long[size];
            for (Object v : values)
                if (v != null)
                    rtn[i++] = ((Number) v).longValue();
            return rtn;
        }
        if (allFloating) {
            double[] rtn = new double[size];
            for (Object v : values)
                if (v != null)
                    rtn[i++] = ((Number) v).doubleValue();
            return rtn;
        }
        if (allBooleans) {
            boolean[] rtn = new boolean[size];
            for (Object v : values)
                if (v != null)
                    rtn[i++] = (Boolean) v;
            return rtn;
        }
        throw new IllegalArgumentException("Mixed value types in a multi-valued property: " + values);
    }
}
