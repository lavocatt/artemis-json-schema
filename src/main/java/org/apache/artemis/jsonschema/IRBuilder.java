/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.artemis.jsonschema;

import org.apache.activemq.artemis.core.config.Configuration;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.artemis.jsonschema.annotation.ConfigProperty;
import org.apache.artemis.jsonschema.model.FactoryParameterRegistry;
import org.apache.artemis.jsonschema.model.Location;
import org.apache.artemis.jsonschema.model.SchemaGeneratorConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.beans.*;
import java.lang.reflect.*;
import java.util.*;

/**
 * IR-based JSON Schema generator using two-phase architecture.
 *
 * <p>Architecture:
 * <ol>
 *   <li>Build IR graph from reflection (track all class usage)</li>
 *   <li>Enrichers mutate IR nodes (XSD, JavaDoc, etc.)</li>
 *   <li>Analyze graph to identify $def candidates (usageCount > 1)</li>
 *   <li>Emit JSON schema with proper $ref usage</li>
 * </ol>
 *
 * <p>This prevents invalid schemas and enables K8s CRD compatibility (&lt;1MB).
 */
public class IRBuilder {

    private static final Logger LOG = LoggerFactory.getLogger(IRBuilder.class);

    private static final Set<String> IGNORED_PROPERTIES = new HashSet<>(
        SchemaGeneratorConfig.load().getIgnoredProperties()
    );

    private Configuration configInstance;
    private final SchemaIR ir = new SchemaIR();
    private final Set<String> processingClasses = new HashSet<>();
    private final FactoryParameterRegistry factoryRegistry;
    private PolymorphismResolver polymorphismResolver;
    private TransportFactoryVariantBuilder transportVariantBuilder;

    /**
     * @param factoryRegistry registry populated by FactoryDiscovery, or null to
     *                        skip factory variant generation (Netty/InVM acceptor/connector params)
     */
    public IRBuilder(FactoryParameterRegistry factoryRegistry) {
        this.factoryRegistry = factoryRegistry;
    }

    /**
     * Generate the IR graph by recursively reflecting over ConfigurationImpl and all reachable types.
     *
     * <p>Populates class nodes, property nodes, usage counts, and factory variant structures.
     * The returned IR is mutable and intended to be enriched by subsequent extractor passes
     * before being handed to {@link SchemaEmitter#emitSchema(SchemaIR)}.
     *
     * @return Populated IR graph ready for enrichment and emission
     * @throws Exception if ConfigurationImpl cannot be introspected (e.g., missing on classpath)
     */
    public void generateIR() throws Exception {
        configInstance = getConfigInstance();
        polymorphismResolver = new PolymorphismResolver(ir);
        transportVariantBuilder = new TransportFactoryVariantBuilder(ir, factoryRegistry);

        buildClassIR(ConfigurationImpl.class, Location.root(), configInstance);
    }

    /**
     * @return the populated IR graph (only valid after generateIR() has been called)
     */
    public SchemaIR getIR() {
        return ir;
    }

    /**
     * Log summary statistics about the generated IR graph.
     */
    public void logStats() {
        LOG.info("Generated IR: {} classes tracked", ir.getAllNodes().size());
        int extractable = 0;
        for (SchemaIR.ClassNode node : ir.getAllNodes()) {
            if (ir.shouldExtract(node.getClassName())) {
                extractable++;
            }
        }
        LOG.info("{} classes identified for $defs extraction (used 2+ times)", extractable);
    }

    /**
     * Log documentation coverage: how many root properties have descriptions after enrichment.
     */
    public void logDocumentationCoverage() {
        SchemaIR.ClassNode rootNode = ir.getOrCreateNode(ConfigurationImpl.class.getName());

        int totalProps = 0;
        int documentedProps = 0;
        List<String> undocumented = new ArrayList<>();

        for (SchemaIR.PropertyNode prop : rootNode.getProperties().values()) {
            totalProps++;
            Location propLocation = Location.root().child(prop);
            Map<String, Object> enrichment = ir.getEnrichment(propLocation);
            if (enrichment.containsKey("description")) {
                documentedProps++;
            } else {
                undocumented.add(prop.getName());
            }
        }

        double coverage = totalProps > 0 ? (100.0 * documentedProps / totalProps) : 0;
        LOG.info("Documentation coverage: {}/{} root properties ({} %)",
            documentedProps, totalProps, String.format("%.1f", coverage));

        if (!undocumented.isEmpty() && LOG.isDebugEnabled()) {
            LOG.debug("Undocumented root properties: {}", undocumented);
        }
    }

    /**
     * Log how many classes qualify for $defs extraction (determined during IR generation).
     */
    public void logExtractionStats() {
        int total = ir.getAllNodes().size();
        int extracted = 0;
        for (SchemaIR.ClassNode node : ir.getAllNodes()) {
            if (ir.shouldExtract(node.getClassName())) {
                extracted++;
            }
        }
        LOG.info("Emitted schema with {}/{} classes extracted to $defs", extracted, total);
    }


    /**
     * Recursively build IR nodes for a class and all its bean properties.
     * Handles circular references via the processingClasses guard set.
     *
     * @param clazz the class to introspect (null is a no-op)
     * @param location typed property path from root
     * @param instance a live instance of clazz used to extract default values via getter invocation,
     *                 or null if no defaults can be extracted (e.g., nested objects without a parent instance)
     */
    private void buildClassIR(Class<?> clazz, Location location, Object instance) throws Exception {
        if (clazz == null) {
            return;
        }
        String className = clazz.getName();

        // Record usage FIRST (even for circular refs, we want to track all usage contexts)
        ir.recordUsage(className, location);

        // Circular reference check - if already processing, don't recurse
        if (processingClasses.contains(className)) {
            return;
        }

        processingClasses.add(className);

        SchemaIR.ClassNode classNode = ir.getOrCreateNode(className);

        // Store class-level metadata
        if (!className.startsWith("java.")) {
            classNode.getClassMetadata().setJavaClass(className);
        }

        // Introspect properties
        BeanInfo beanInfo = Introspector.getBeanInfo(clazz);
        PropertyDescriptor[] descriptors = beanInfo.getPropertyDescriptors();
        Arrays.sort(descriptors, Comparator.comparing(PropertyDescriptor::getName));

        for (PropertyDescriptor pd : descriptors) {
            String propName = pd.getName();

            if (IGNORED_PROPERTIES.contains(propName)) {
                continue;
            }

            try {
                buildPropertyIR(pd, location, instance, classNode);
            } catch (Exception e) {
                // Record failure but continue
                SchemaIR.PropertyNode propNode = classNode.getOrCreateProperty(propName);
                propNode.setSchemaField("type", "unknown");
                propNode.setSchemaField("x-exploration-status", "reflection-failed");
                propNode.setSchemaField("x-exploration-reason", e.getMessage());
            }
        }

        processingClasses.remove(className);
    }

    /**
     * Build an IR property node from a single JavaBean property descriptor.
     * Determines the property's JSON Schema type category (primitive, enum, map,
     * collection, or nested object) and delegates to the appropriate handler.
     * Also extracts access mode, default values via getter invocation, and
     * {@link ConfigProperty} annotation metadata.
     *
     * @param pd              the bean property descriptor; properties with a null type are skipped
     * @param parentLocation  typed path of the owning class
     * @param parentInstance  live instance of the parent class used to invoke the getter
     *                        for default value extraction, or null if unavailable
     * @param classNode       the IR class node to attach the resulting property node to
     * @throws Exception if recursive introspection of a nested/collection/map value type fails
     */
    private void buildPropertyIR(PropertyDescriptor pd, Location parentLocation, Object parentInstance, SchemaIR.ClassNode classNode)
            throws Exception {

        String propName = pd.getName();
        Location fullLocation = parentLocation.child(propName);
        String fullPath = fullLocation.toDotted();
        Class<?> propType = pd.getPropertyType();
        Method getter = pd.getReadMethod();
        Method setter = pd.getWriteMethod();

        if (propType == null) {
            return;
        }

        SchemaIR.PropertyNode propNode = classNode.getOrCreateProperty(propName);

        String access;
        if (getter != null && setter != null) {
            access = "RW";
        } else if (getter != null) {
            access = "RO";
        } else if (setter != null) {
            access = "WO";
        } else {
            access = "UNKNOWN";
            LOG.error("Property {} has neither getter nor setter — this should not happen", fullPath);
        }
        propNode.setSchemaField("x-access", access);
        propNode.setSchemaField("x-sources", Arrays.asList("REFLECTION"));

        // Process @ConfigProperty annotation if present (highest-priority metadata)
        applyConfigPropertyAnnotation(getter, setter, propNode);

        // Get default value if possible
        Object defaultValue = null;
        if (parentInstance != null && getter != null) {
            try {
                defaultValue = getter.invoke(parentInstance);
            } catch (Exception e) {
                LOG.trace("Could not extract default value for {}: {}", fullPath, e.getMessage());
            }
        }

        // Handle different property types
        if (propType.isPrimitive() || isWrapperType(propType) || isStringLikeType(propType)) {
            handlePrimitiveIR(propType, defaultValue, propNode);
        } else if (propType.isEnum()) {
            handleEnumIR(propType, defaultValue, propNode);
        } else if (Map.class.isAssignableFrom(propType)) {
            handleMapIR(getter, setter, fullLocation, propNode);
        } else if (Collection.class.isAssignableFrom(propType)) {
            handleCollectionIR(getter, setter, fullLocation, propNode);
        } else {
            // Nested object
            propNode.setTargetClassName(propType.getName());
            propNode.setPropertyType(SchemaIR.PropertyType.NESTED_OBJECT);

            // Record usage and recurse into nested class
            Object nestedInstance = defaultValue;
            ir.recordUsage(propType.getName(), fullLocation);
            buildClassIR(propType, fullLocation, nestedInstance);
        }
    }

    /**
     * Map a Java primitive, wrapper, or string-like type to its JSON Schema
     * representation and record the default value when available.
     *
     * @param type         the Java type; must be a primitive, boxed primitive, or
     *                     string-like type (String, CharSequence, File, URL, URI)
     * @param defaultValue the value returned by the getter on the live config instance,
     *                     or null if no default could be obtained
     * @param propNode     target property node whose schema fields will be populated
     */
    private void handlePrimitiveIR(Class<?> type, Object defaultValue, SchemaIR.PropertyNode propNode) {
        propNode.setPropertyType(SchemaIR.PropertyType.PRIMITIVE);

        if (type == boolean.class || type == Boolean.class) {
            propNode.setSchemaField("type", "boolean");
        } else if (type == int.class || type == Integer.class ||
                   type == long.class || type == Long.class ||
                   type == short.class || type == Short.class ||
                   type == byte.class || type == Byte.class) {
            propNode.setSchemaField("type", "integer");
        } else if (type == double.class || type == Double.class ||
                   type == float.class || type == Float.class) {
            propNode.setSchemaField("type", "number");
        } else {
            propNode.setSchemaField("type", "string");
        }

        if (defaultValue != null) {
            Object schemaDefault = "string".equals(propNode.getSchema().get("type"))
                ? defaultValue.toString() : defaultValue;
            propNode.setSchemaField("default", schemaDefault);
        }
    }

    /**
     * Map a Java enum type to a JSON Schema string with an {@code enum} constraint
     * listing every declared constant.
     *
     * @param enumType     the enum class; its constants are serialised via {@code toString()}
     * @param defaultValue the current default enum constant, or null if unknown
     * @param propNode     target property node whose schema fields will be populated
     */
    private void handleEnumIR(Class<?> enumType, Object defaultValue, SchemaIR.PropertyNode propNode) {
        propNode.setPropertyType(SchemaIR.PropertyType.ENUM);
        propNode.setSchemaField("type", "string");

        Object[] constants = enumType.getEnumConstants();
        if (constants != null) {
            List<String> enumValues = new ArrayList<>();
            for (Object constant : constants) {
                enumValues.add(constant.toString());
            }
            propNode.setSchemaField("enum", enumValues);
        } else {
            LOG.error("Class {} is marked as enum but has no constants", enumType.getName());
        }

        if (defaultValue != null) {
            propNode.setSchemaField("default", defaultValue.toString());
        } else {
            LOG.warn("Enum property has no default value: {}", enumType.getSimpleName());
        }
    }

    /**
     * Build IR for a {@code Map}-typed property. The map key is always assumed to
     * be {@code String}. The value type determines the schema shape:
     * <ul>
     *   <li>Primitive/enum/Object values &rarr; {@code additionalProperties} with
     *       the corresponding inline schema</li>
     *   <li>Complex object values &rarr; a target class reference plus recursive
     *       introspection, with factory-variant detection for polymorphic maps
     *       (e.g., acceptors/connectors)</li>
     * </ul>
     *
     * @param getter   read method for the property, used to resolve generic type args;
     *                 may be null if the property is write-only
     * @param setter   write method, used as fallback for generic type resolution;
     *                 may be null if the property is read-only
     * @param fullLocation typed path of this property from the config root
     * @param propNode target property node whose schema fields will be populated
     * @throws Exception if recursive introspection of a complex value type fails
     */
    private void handleMapIR(Method getter, Method setter, Location fullLocation, SchemaIR.PropertyNode propNode)
            throws Exception {
        propNode.setSchemaField("type", "object");

        Type genericType = getter != null ? getter.getGenericReturnType() :
                          (setter != null ? setter.getGenericParameterTypes()[0] : null);

        if (genericType instanceof ParameterizedType) {
            ParameterizedType paramType = (ParameterizedType) genericType;
            Type[] typeArgs = paramType.getActualTypeArguments();

            if (typeArgs.length < 2) {
                LOG.error("Map at {} has {} type arguments (expected 2)", fullLocation, typeArgs.length);
            } else {
                Type valueType = typeArgs[1];
                Class<?> valueClass = extractClass(valueType);

                if (valueClass == null) {
                    LOG.error("Map at {} has generic value type {} that could not be resolved to a class",
                        fullLocation, valueType);
                } else {
                    // V is Object → type-erased, reflection cannot determine actual content.
                    // Default to string; enrichment extractors (XSD, Constants, factory params)
                    // refine individual properties to their real types in later phases.
                    if (valueClass == Object.class) {
                        Map<String, Object> valueSchema = new LinkedHashMap<>();
                        valueSchema.put("type", "string");
                        propNode.setSchemaField("additionalProperties", valueSchema);

                    // V is a primitive/wrapper/String → Simple scalars.
                    } else if (valueClass.isPrimitive() || isWrapperType(valueClass) || isStringLikeType(valueClass)) {
                        SchemaIR.PropertyNode tempNode = new SchemaIR.PropertyNode("temp");
                        handlePrimitiveIR(valueClass, null, tempNode);
                        propNode.setSchemaField("additionalProperties", tempNode.getSchema());

                    // V is an enum → Same as primitive but with an enum constraint.
                    } else if (valueClass.isEnum()) {
                        SchemaIR.PropertyNode tempNode = new SchemaIR.PropertyNode("temp");
                        handleEnumIR(valueClass, null, tempNode);
                        propNode.setSchemaField("additionalProperties", tempNode.getSchema());

                    // V is a complex class → The map values have their own properties
                    // (like TransportConfiguration has factoryClassName, params, name).
                    // We recurse into that class and build its IR. If it's TransportConfiguration
                    // specifically, we also detect factory polymorphism (Netty vs InVM → oneOf).
                    } else {
                        propNode.setTargetClassName(valueClass.getName());
                        propNode.setPropertyType(SchemaIR.PropertyType.MAP_VALUE);
                        Location wildcardLocation = fullLocation.wildcard();
                        ir.recordUsage(valueClass.getName(), wildcardLocation);
                        buildClassIR(valueClass, wildcardLocation, null);
                        // Must run AFTER buildClassIR: the factory variant builder copies
                        // base properties from the populated ClassNode into each variant.
                        transportVariantBuilder.detectTransportFactoryVariants(valueClass, fullLocation, propNode);
                    }
                }
            }
        } else {
            // Raw Map without generic type parameters — cannot determine value type.
            LOG.warn("Map property at {} has no generic type info, schema will be untyped", fullLocation);
            propNode.setPropertyType(SchemaIR.PropertyType.MAP_VALUE);
        }
    }

    /**
     * Build IR for a {@code Collection}-typed property. The element type drives
     * the schema shape:
     * <ul>
     *   <li>Primitive/enum/Object elements &rarr; {@code array} with {@code items}</li>
     *   <li>Complex object elements &rarr; {@code object} with
     *       {@code additionalProperties} (broker.properties flat-key convention),
     *       plus subclass discovery for polymorphic hierarchies</li>
     * </ul>
     *
     * @param getter   read method for the property, used to resolve generic type args;
     *                 may be null if the property is write-only
     * @param setter   write method, used as fallback for generic type resolution;
     *                 may be null if the property is read-only
     * @param fullLocation typed path of this property from the config root
     * @param propNode target property node whose schema fields will be populated
     * @throws Exception if recursive introspection of a complex element type fails
     */
    private void handleCollectionIR(Method getter, Method setter, Location fullLocation, SchemaIR.PropertyNode propNode)
            throws Exception {
        Type genericType = getter != null ? getter.getGenericReturnType() :
                          (setter != null ? setter.getGenericParameterTypes()[0] : null);

        if (genericType instanceof ParameterizedType) {
            ParameterizedType paramType = (ParameterizedType) genericType;
            Type[] typeArgs = paramType.getActualTypeArguments();

            if (typeArgs.length < 1) {
                LOG.error("Collection at {} has no type arguments", fullLocation);
                return;
            }

            Type elementType = typeArgs[0];
            Class<?> elementClass = extractClass(elementType);

            if (elementClass == null) {
                LOG.error("Collection at {} has element type {} that could not be resolved",
                    fullLocation, elementType);
                return;
            }

            boolean isComplexObject = !elementClass.isPrimitive() &&
                                     !isWrapperType(elementClass) &&
                                     !isStringLikeType(elementClass) &&
                                     !elementClass.isEnum() &&
                                     elementClass != Object.class;

            // Collections of complex objects use object/additionalProperties in the schema.
            // In broker.properties: propName.0.nestedField=value (indexed access).
            if (isComplexObject) {
                propNode.setSchemaField("type", "object");
                propNode.setTargetClassName(elementClass.getName());
                propNode.setPropertyType(SchemaIR.PropertyType.COLLECTION_ELEMENT);
                Location wildcardLocation = fullLocation.wildcard();
                ir.recordUsage(elementClass.getName(), wildcardLocation);
                buildClassIR(elementClass, wildcardLocation, null);

                // Class-based polymorphism: if the element type has concrete subclasses
                // (e.g., AMQPBrokerConnectionElement → Bridge, Mirror, Federated...),
                // discover them and build IR so the emitter can produce oneOf with $refs.
                List<Class<?>> subclasses = polymorphismResolver.findSubclasses(elementClass);
                if (subclasses.isEmpty()) {
                    // No subtypes found — element class is used directly (not polymorphic).
                    LOG.debug("No subclasses for {} at {}", elementClass.getSimpleName(), fullLocation);
                } else {
                    propNode.setSchemaField("x-polymorphic", true);
                    propNode.setSchemaField("x-subclass-count", subclasses.size());

                    SchemaIR.ClassNode baseNode = ir.getOrCreateNode(elementClass.getName());
                    for (Class<?> subclass : subclasses) {
                        ir.recordUsage(subclass.getName(), wildcardLocation);
                        buildClassIR(subclass, wildcardLocation, null);
                        baseNode.addSubclass(subclass.getName());
                        SchemaIR.ClassNode subNode = ir.getOrCreateNode(subclass.getName());
                        subNode.setSuperclass(elementClass.getName());
                    }
                }

                // Must run AFTER buildClassIR (variants copy base properties).
                transportVariantBuilder.detectTransportFactoryVariants(elementClass, fullLocation, propNode);

            // Collections of scalars/enums use the standard JSON Schema array/items format.
            // In broker.properties: propName[0]=value (simple list).
            } else {
                propNode.setSchemaField("type", "array");
                SchemaIR.PropertyNode tempNode = new SchemaIR.PropertyNode("temp");

                if (elementClass == Object.class) {
                    tempNode.setSchemaField("type", "string");
                } else if (elementClass.isPrimitive() || isWrapperType(elementClass) || isStringLikeType(elementClass)) {
                    handlePrimitiveIR(elementClass, null, tempNode);
                } else if (elementClass.isEnum()) {
                    handleEnumIR(elementClass, null, tempNode);
                } else {
                    LOG.error("Collection element at {} has unexpected scalar type: {}",
                        fullLocation, elementClass.getName());
                }

                propNode.setSchemaField("items", tempNode.getSchema());
            }
        }
    }


    /**
     * Extract metadata from a {@link ConfigProperty} annotation on the getter or
     * setter and apply it to the property node. Setter annotations take precedence.
     * If neither method carries the annotation, this is a no-op.
     *
     * @param getter   read method, or null if the property is write-only
     * @param setter   write method, or null if the property is read-only
     * @param propNode target property node to enrich with annotation-derived fields
     *                 (description, deprecated, hot-reloadable, min/max)
     */
    private void applyConfigPropertyAnnotation(Method getter, Method setter, SchemaIR.PropertyNode propNode) {
        // Look for @ConfigProperty on setter first (more specific), then getter.
        // Most properties won't have this annotation — it's opt-in for explicit metadata.
        ConfigProperty annotation = null;
        if (setter != null) {
            annotation = setter.getAnnotation(ConfigProperty.class);
        }
        if (annotation == null && getter != null) {
            annotation = getter.getAnnotation(ConfigProperty.class);
        }
        if (annotation == null) {
            return;
        }

        // Each annotation field is applied only if it differs from its "unset" default.
        // This allows partial annotation: you can set just description without touching min/max.
        if (!annotation.description().isEmpty()) {
            propNode.setSchemaField("description", annotation.description());
        }
        if (annotation.deprecated()) {
            propNode.setSchemaField("x-deprecated", true);
        }
        if (annotation.hotReloadable()) {
            propNode.setSchemaField("x-hot-reloadable", true);
        }
        if (annotation.min() != Long.MIN_VALUE) {
            propNode.setSchemaField("minimum", annotation.min());
        }
        if (annotation.max() != Long.MAX_VALUE) {
            propNode.setSchemaField("maximum", annotation.max());
        }
    }

    /**
     * Lazily instantiate and cache a {@link ConfigurationImpl} used to read
     * default property values via getter invocation. If instantiation fails,
     * returns null and the generator proceeds without defaults.
     *
     * <p>Runtime dependencies for successful instantiation:
     * <ul>
     *   <li>artemis-server (ConfigurationImpl itself)</li>
     *   <li>artemis-core-client (TransportConfiguration, QueueConfiguration, etc.)</li>
     *   <li>commons-beanutils (used by ConfigurationImpl.populateWithProperties)</li>
     *   <li>SLF4J (logging inside ConfigurationImpl constructor)</li>
     * </ul>
     *
     * <p>If any of these are missing from the classpath, instantiation will throw
     * and the schema will be generated without default values (types and structure
     * are still correct, only "default" fields will be absent).
     *
     * @return a live {@link Configuration} instance, or null if construction failed
     */
    private Configuration getConfigInstance() {
        if (configInstance == null) {
            try {
                configInstance = new ConfigurationImpl();
                LOG.debug("ConfigurationImpl instantiated for default value extraction");
            } catch (Throwable e) {
                throw new IllegalStateException(
                    "Cannot instantiate ConfigurationImpl. Ensure artemis-server, " +
                    "artemis-core-client, and commons-beanutils are on the classpath.", e);
            }
        }
        return configInstance;
    }

    /**
     * True if the type is a boxed primitive (Boolean, Integer, Long, etc.).
     * These map to JSON Schema primitive types the same way their unboxed counterparts do.
     */
    private boolean isWrapperType(Class<?> type) {
        return type == Boolean.class || type == Integer.class || type == Long.class ||
               type == Double.class || type == Float.class || type == Short.class ||
               type == Byte.class || type == Character.class;
    }

    /**
     * True if the type should be represented as a JSON Schema "string".
     * Includes String, CharSequence, and path/URL types that serialize to string
     * in broker.properties.
     */
    private boolean isStringLikeType(Class<?> type) {
        return type == String.class || type == CharSequence.class ||
               type.getName().equals("java.io.File") ||
               type.getName().equals("java.net.URL") ||
               type.getName().equals("java.net.URI");
    }

    /**
     * Resolve a {@link Type} to a raw {@link Class}, unwrapping parameterised types.
     *
     * @param type the type to resolve (may be a Class, ParameterizedType, or other)
     * @return the raw class, or {@code null} if resolution fails (e.g. TypeVariable, WildcardType)
     */
    private Class<?> extractClass(Type type) {
        if (type instanceof Class) {
            return (Class<?>) type;
        } else if (type instanceof ParameterizedType) {
            return extractClass(((ParameterizedType) type).getRawType());
        }
        return null;
    }

}
