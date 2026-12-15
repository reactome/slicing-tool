package org.gk.slicing.graph;

import java.lang.reflect.AnnotatedType;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.reactome.server.graph.domain.annotations.ReactomeTransient;
import org.reactome.server.graph.domain.model.DatabaseObject;
import org.springframework.data.annotation.ReadOnlyProperty;
import org.springframework.data.neo4j.core.schema.Relationship;

/**
 * Reads the graph-core domain model (the "CT" model used by the curator graph) by reflection to
 * answer the questions {@link SliceGraphWriter} needs: which Java class a schema class name maps to,
 * which labels a node gets, and which attributes are relationships (with their type and direction).
 *
 * The relationship rules are the same as in curator-tool-ws CurationRepository.getField2rel(), which
 * both its fast instance loader (findInstanceFast(), used by the slicing extraction) and its commit
 * path rely on. Writing with the same rules makes the writer the inverse of the reader:
 * <ul>
 * <li>a field annotated with {@link Relationship} is a relationship; its type is
 *     {@code Relationship.type()} (or the field name if empty), and its direction tells whether the edge
 *     points away from the node (OUTGOING) or to it (INCOMING, e.g. created, modified, inferredFrom);</li>
 * <li>{@link ReactomeTransient} fields are skipped, except inferredFrom;</li>
 * <li>{@link ReadOnlyProperty} fields are skipped (reverse views owned by another class, e.g.
 *     Pathway.pathwayDiagrams).</li>
 * </ul>
 * Labels follow graph-importer (ReactomeAllInstancesImporter.getLabels()): the simple names of the class,
 * its superclasses and the domain-model interfaces they implement.
 */
public class GraphModelMapper {
    public static final String MODEL_PACKAGE = DatabaseObject.class.getPackageName();

    // Schema class names that differ from graph-core's Java class names. Same as in
    // curator-tool-ws CurationRepository.SCHEMA_CLASS_NAME_ALIASES.
    private static final Map<String, String> CLASS_NAME_ALIASES = Map.of("ReactionlikeEvent", "ReactionLikeEvent");

    private final Map<String, Class<? extends DatabaseObject>> name2class = new HashMap<>();
    private final Map<Class<?>, List<String>> class2labels = new HashMap<>();
    private final Map<Class<?>, Map<String, Relationship>> class2relationships = new HashMap<>();
    private final Map<Class<?>, Map<String, Field>> class2fields = new HashMap<>();

    /**
     * @param schemaClassName e.g. "Pathway", "_Release" (the leading underscore of the relational
     *                        schema is dropped, as graph-importer does).
     * @throws IllegalArgumentException if there is no such class in the domain model.
     */
    public Class<? extends DatabaseObject> getModelClass(String schemaClassName) {
        if (schemaClassName == null)
            throw new IllegalArgumentException("Schema class name is null.");
        Class<? extends DatabaseObject> cls = name2class.get(schemaClassName);
        if (cls != null)
            return cls;
        String name = schemaClassName.startsWith("_") ? schemaClassName.substring(1) : schemaClassName;
        name = CLASS_NAME_ALIASES.getOrDefault(name, name);
        try {
            Class<?> rawClass = Class.forName(MODEL_PACKAGE + "." + name);
            if (!DatabaseObject.class.isAssignableFrom(rawClass))
                throw new IllegalArgumentException(rawClass.getName() + " is not a DatabaseObject.");
            @SuppressWarnings("unchecked")
            Class<? extends DatabaseObject> modelClass = (Class<? extends DatabaseObject>) rawClass;
            name2class.put(schemaClassName, modelClass);
            return modelClass;
        }
        catch (ClassNotFoundException e) {
            throw new IllegalArgumentException("No graph model class for schema class " + schemaClassName, e);
        }
    }

    public List<String> getLabels(Class<?> cls) {
        return class2labels.computeIfAbsent(cls, c -> {
            Set<String> labels = new LinkedHashSet<>();
            Class<?> current = c;
            while (current != null && current != Object.class) {
                labels.add(current.getSimpleName());
                for (AnnotatedType type : current.getAnnotatedInterfaces()) {
                    if (!(type.getType() instanceof Class<?>))
                        continue;
                    Class<?> itf = (Class<?>) type.getType();
                    if (itf.getPackage() != null && itf.getPackage().getName().equals(MODEL_PACKAGE))
                        labels.add(itf.getSimpleName());
                }
                current = current.getSuperclass();
            }
            return Collections.unmodifiableList(new ArrayList<>(labels));
        });
    }

    /**
     * @return attribute (field) name to its {@link Relationship} annotation, for the attributes that
     * are stored as relationships.
     */
    public Map<String, Relationship> getRelationships(Class<?> cls) {
        return class2relationships.computeIfAbsent(cls, c -> {
            Map<String, Relationship> field2rel = new HashMap<>();
            // Walk from the class up. A field declared in a subclass wins over the same name in a superclass.
            for (Class<?> current = c; current != null && current != Object.class; current = current.getSuperclass()) {
                for (Field field : current.getDeclaredFields()) {
                    if (field2rel.containsKey(field.getName()))
                        continue;
                    if (field.getAnnotation(ReactomeTransient.class) != null && !field.getName().equals("inferredFrom"))
                        continue;
                    if (field.getAnnotation(ReadOnlyProperty.class) != null)
                        continue;
                    Relationship rel = field.getAnnotation(Relationship.class);
                    if (rel != null)
                        field2rel.put(field.getName(), rel);
                }
            }
            return Collections.unmodifiableMap(field2rel);
        });
    }

    /**
     * @return the relationship type stored in the graph for the given attribute.
     */
    public static String getRelationshipType(String attributeName, Relationship rel) {
        String type = rel.type();
        if (type == null || type.isEmpty())
            type = rel.value();
        return (type == null || type.isEmpty()) ? attributeName : type;
    }

    public static boolean isIncoming(Relationship rel) {
        return rel.direction() == Relationship.Direction.INCOMING;
    }

    /**
     * @return true if the class or one of its superclasses declares a field with this name.
     */
    public boolean hasField(Class<?> cls, String fieldName) {
        return getFields(cls).containsKey(fieldName);
    }

    private Map<String, Field> getFields(Class<?> cls) {
        return class2fields.computeIfAbsent(cls, c -> {
            Map<String, Field> fields = new HashMap<>();
            for (Class<?> current = c; current != null && current != Object.class; current = current.getSuperclass()) {
                for (Field field : current.getDeclaredFields())
                    fields.putIfAbsent(field.getName(), field);
            }
            return fields;
        });
    }
}
