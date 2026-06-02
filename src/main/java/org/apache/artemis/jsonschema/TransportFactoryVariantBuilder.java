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

import org.apache.artemis.jsonschema.annotation.Heuristic;
import org.apache.artemis.jsonschema.model.FactoryParameterRegistry;
import org.apache.artemis.jsonschema.model.Location;

import java.util.*;

/**
 * Builds synthetic factory variant ClassNodes for TransportConfiguration.
 *
 * <p>TransportConfiguration is the only class in Artemis where the schema shape depends
 * on a field value: the valid "params" differ based on what factoryClassName is set to
 * (Netty has host/port/ssl, InVM only has serverId). This class builds the oneOf variant
 * nodes so the schema can express that constraint.
 *
 * <p>Must be called AFTER buildClassIR has populated the base TransportConfiguration
 * node, since variant nodes copy their base properties from it.
 */
public class TransportFactoryVariantBuilder {

    private static final String TRANSPORT_CONFIGURATION_CLASS =
        "org.apache.activemq.artemis.api.core.TransportConfiguration";

    private final SchemaIR ir;
    private final FactoryParameterRegistry factoryRegistry;

    /**
     * @param ir              the IR graph to populate with synthetic factory variant nodes
     * @param factoryRegistry registry of factories and their parameters (may be null)
     */
    public TransportFactoryVariantBuilder(SchemaIR ir, FactoryParameterRegistry factoryRegistry) {
        this.ir = ir;
        this.factoryRegistry = factoryRegistry;
    }

    /**
     * If targetClass is TransportConfiguration, build factory variant nodes.
     * No-op for any other class or when factoryRegistry is null.
     *
     * @param targetClass the class being processed
     * @param location typed property path, used to filter factories by context
     * @param propNode the property node to attach factory variant metadata to
     */
    public void detectTransportFactoryVariants(Class<?> targetClass, Location location, SchemaIR.PropertyNode propNode) {
        if (factoryRegistry == null || !targetClass.getName().equals(TRANSPORT_CONFIGURATION_CLASS)) {
            return;
        }

        String propertyName = location.leafName();
        List<String> relevantFactories = filterAcceptorOrConnectorFactories(propertyName);

        SchemaIR.ClassNode baseNode = ir.getOrCreateNode(targetClass.getName());

        for (String factoryClassName : relevantFactories) {
            List<String> params = factoryRegistry.getParameters(factoryClassName);
            propNode.addFactoryVariant(factoryClassName, params);

            createSyntheticFactoryClassNode(factoryClassName, params, baseNode, location.wildcard());
        }
    }

    /**
     * Create a synthetic ClassNode for one factory variant (e.g., NettyAcceptorFactory).
     * Copies all base TransportConfiguration properties, then overrides:
     * - factoryClassName → const with the specific factory class
     * - params → adds factory-specific parameter properties from the registry
     * The variant is recorded for $defs extraction so it can be referenced via $ref.
     *
     * @param factoryClassName fully qualified factory class name
     * @param factoryParams    parameter names this factory supports
     * @param baseNode         TransportConfiguration class node to copy base properties from
     * @param contextLocation  wildcard location for enrichment path resolution
     */
    private void createSyntheticFactoryClassNode(String factoryClassName, List<String> factoryParams, SchemaIR.ClassNode baseNode, Location contextLocation) {
        String simpleFactoryName = getSimpleClassName(factoryClassName);
        SchemaIR.ClassNode variantNode = ir.getOrCreateNode(simpleFactoryName);

        variantNode.getClassMetadata().setDescription("Configuration for " + simpleFactoryName);
        variantNode.getClassMetadata().setFactoryVariant(true);
        variantNode.getClassMetadata().setContextPath(contextLocation.toDotted());

        // No recursion needed here: buildClassIR already traversed TransportConfiguration
        // and populated all its properties. We just copy the finished schemas into the variant.
        // TransportConfiguration only has scalars and opaque maps — no nested complex objects.
        for (Map.Entry<String, SchemaIR.PropertyNode> baseProp : baseNode.getProperties().entrySet()) {
            String propName = baseProp.getKey();
            SchemaIR.PropertyNode basePropNode = baseProp.getValue();
            SchemaIR.PropertyNode variantProp = variantNode.getOrCreateProperty(propName);

            if (propName.equals("factoryClassName")) {
                // Lock factoryClassName to this specific factory (const discriminator).
                // Source is REFLECTION: this property exists as a real bean getter.
                variantProp.setSchemaField("const", factoryClassName);
                variantProp.setSchemaField("type", "string");
                variantProp.setSchemaField("x-sources", List.of("REFLECTION"));
                variantProp.setSchemaField("x-access", "RW");
            } else if (propName.equals("params")) {
                // Copy base params schema, then inject factory-specific parameters.
                // These params are NOT bean properties — they're convention-based keys
                // inside an opaque Map<String, Object>, discovered from *_PROP_NAME constants.
                // Source is FACTORY_DISCOVERY to distinguish from real bean properties.
                for (Map.Entry<String, Object> schemaEntry : basePropNode.getSchema().entrySet()) {
                    variantProp.setSchemaField(schemaEntry.getKey(), schemaEntry.getValue());
                }

                variantProp.setPropertyType(SchemaIR.PropertyType.PRIMITIVE);

                Map<String, Object> paramProperties = new LinkedHashMap<>();
                for (String paramName : factoryParams) {
                    Map<String, Object> paramSchema = new LinkedHashMap<>();
                    paramSchema.put("type", "string");
                    paramSchema.put("x-sources", List.of("FACTORY_DISCOVERY"));
                    paramSchema.put("x-access", "RW");
                    paramProperties.put(paramName, paramSchema);
                }
                variantProp.setSchemaField("properties", paramProperties);
            } else {
                // All other base properties: copy as-is from TransportConfiguration
                for (Map.Entry<String, Object> schemaEntry : basePropNode.getSchema().entrySet()) {
                    variantProp.setSchemaField(schemaEntry.getKey(), schemaEntry.getValue());
                }
                if (basePropNode.getTargetClassName() != null) {
                    variantProp.setTargetClassName(basePropNode.getTargetClassName());
                }
                variantProp.setPropertyType(basePropNode.getPropertyType());
            }
        }

        ir.recordUsage(simpleFactoryName, "factory-variant");
        ir.recordUsage(simpleFactoryName, "factory-variant-extracted");
    }

    /**
     * Filter the full factory list based on the property name context.
     * "acceptorConfigurations" → only AcceptorFactory variants.
     * "connectorConfigurations" → only ConnectorFactory variants.
     * Anything else (or ambiguous) → include all factories.
     *
     * <p>If Artemis introduces a property name that doesn't follow this convention,
     * all factories will be included (safe fallback).
     *
     * @param propertyName leaf property name used to decide acceptor vs connector
     * @return filtered list of fully qualified factory class names
     */
    @Heuristic("Relies on 'acceptor'/'connector' appearing in property names")
    private List<String> filterAcceptorOrConnectorFactories(String propertyName) {
        List<String> allFactories = factoryRegistry.getFactoriesForProperty("factoryClassName");
        List<String> filtered = new ArrayList<>();

        String lowerPropName = propertyName.toLowerCase();

        for (String factoryClass : allFactories) {
            String simpleFactoryName = getSimpleClassName(factoryClass);

            if (lowerPropName.contains("acceptor") && !lowerPropName.contains("connector")) {
                if (simpleFactoryName.contains("Acceptor") && !simpleFactoryName.contains("Connector")) {
                    filtered.add(factoryClass);
                }
            } else if (lowerPropName.contains("connector") && !lowerPropName.contains("acceptor")) {
                if (simpleFactoryName.contains("Connector") && !simpleFactoryName.contains("Acceptor")) {
                    filtered.add(factoryClass);
                }
            } else {
                filtered.add(factoryClass);
            }
        }

        return filtered;
    }

    /**
     * Extract "NettyAcceptorFactory" from "org.apache.activemq...NettyAcceptorFactory".
     *
     * @param fullClassName fully qualified class name
     * @return unqualified simple class name
     */
    private static String getSimpleClassName(String fullClassName) {
        int lastDot = fullClassName.lastIndexOf('.');
        return lastDot >= 0 ? fullClassName.substring(lastDot + 1) : fullClassName;
    }
}
