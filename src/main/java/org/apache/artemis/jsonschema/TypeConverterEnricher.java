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

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import org.apache.artemis.jsonschema.extractors.ExtractionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Discovers and applies BeanUtils type converter enrichments to the schema.
 *
 * <p>Type converters are registered in ConfigurationImpl.populateWithProperties()
 * and define how property values are parsed at runtime. For example, Long.TYPE has
 * a converter that accepts byte notation ("25K", "1M", "2G") via ByteUtil.convertTextBytes.
 *
 * <p>This enricher:
 * <ol>
 *   <li>Parses ConfigurationImpl source to discover converter registrations</li>
 *   <li>Walks the emitted schema and applies converter metadata to matching properties</li>
 * </ol>
 */
public class TypeConverterEnricher {

    private static final Logger LOG = LoggerFactory.getLogger(TypeConverterEnricher.class);

    private final Map<String, ConverterInfo> typeConverters = new HashMap<>();

    /**
     * Discover type converters from ConfigurationImpl source, then enrich the schema.
     *
     * @param schema the emitted schema to enrich in-place
     * @param artemisRoot path to Artemis source root (for parsing ConfigurationImpl)
     */
    public void discoverAndEnrich(Map<String, Object> schema, Path artemisRoot) {
        try {
            discoverConverters(artemisRoot);
        } catch (Exception e) {
            LOG.warn("Type converter discovery failed, skipping enrichment: {}", e.getMessage());
            return;
        }

        if (!typeConverters.isEmpty()) {
            enrichSchema(schema);
            LOG.info("Applied type converter enrichments ({} converters)", typeConverters.size());
        }
    }

    /**
     * Parses ConfigurationImpl.populateWithProperties() to find all
     * {@code beanUtils.getConvertUtils().register()} calls and build the converter map.
     *
     * @param artemisRoot Artemis source root used to locate ConfigurationImpl.java
     */
    private void discoverConverters(Path artemisRoot) throws Exception {
        Path configImplFile = artemisRoot.resolve(
            "artemis-server/src/main/java/org/apache/activemq/artemis/core/config/impl/ConfigurationImpl.java"
        );

        if (!Files.exists(configImplFile)) {
            throw new ExtractionException("TypeConverterEnricher", "ConfigurationImpl.java not found");
        }

        CompilationUnit cu = StaticJavaParser.parse(configImplFile);

        Optional<MethodDeclaration> populateMethod = cu.findAll(MethodDeclaration.class).stream()
            .filter(m -> m.getNameAsString().equals("populateWithProperties"))
            .findFirst();

        if (!populateMethod.isPresent()) {
            throw new ExtractionException("TypeConverterEnricher", "populateWithProperties method not found");
        }

        extractConverterRegistrations(populateMethod.get());
    }

    /**
     * Finds all {@code register(converter, TargetType)} calls within a method and maps
     * each target type to its analyzed {@link ConverterInfo}.
     *
     * @param method the populateWithProperties method declaration to scan
     */
    private void extractConverterRegistrations(MethodDeclaration method) {
        List<MethodCallExpr> registerCalls = method.findAll(MethodCallExpr.class).stream()
            .filter(call -> call.getNameAsString().equals("register"))
            .filter(call -> call.getScope().isPresent() &&
                           call.getScope().get().toString().contains("getConvertUtils"))
            .collect(Collectors.toList());

        for (MethodCallExpr registerCall : registerCalls) {
            if (registerCall.getArguments().size() < 2) {
                continue;
            }

            Expression typeArg = registerCall.getArgument(1);
            String targetType = extractTargetType(typeArg);

            if (targetType == null) {
                continue;
            }

            Expression converterArg = registerCall.getArgument(0);
            ConverterInfo info = analyzeConverter(converterArg);

            if (info != null) {
                typeConverters.put(targetType, info);
            }
        }
    }

    /**
     * Resolves the target type name from a type expression.
     * {@code Long.TYPE} → "long" (primitive wrapper convention),
     * {@code SomeClass.class} → "SomeClass".
     *
     * @return the normalized type name, or null if the expression is unrecognized
     */
    private String extractTargetType(Expression typeExpr) {
        String typeStr = typeExpr.toString();

        if (typeStr.endsWith(".TYPE")) {
            String className = typeStr.substring(0, typeStr.length() - 5);
            return className.toLowerCase();
        }

        if (typeStr.endsWith(".class")) {
            return typeStr.substring(0, typeStr.length() - 6);
        }

        return null;
    }

    /**
     * Pattern-matches the converter lambda/expression to determine what input format it accepts.
     * Recognizes ByteUtil byte notation, CSV splitting (to Set or Map), and valueOf enum parsing.
     *
     * @return a {@link ConverterInfo} describing the accepted format, or null if unrecognized
     */
    private ConverterInfo analyzeConverter(Expression converterExpr) {
        String converterCode = converterExpr.toString();

        if (converterCode.contains("ByteUtil.convertTextBytes")) {
            return new ConverterInfo(
                "string",
                "^\\d+\\s*([KkMmGg][Ii]?[Bb]?)?$",
                "Accepts byte notation: plain numbers or with units (K, M, G, KB, MB, GB)",
                "ByteUtil.convertTextBytes"
            );
        }

        if (converterCode.contains("split(\",\")")) {
            if (converterCode.contains("Set") || converterCode.contains("set")) {
                return new ConverterInfo("string", ".*", "Comma-separated values", "CSV to Set");
            } else if (converterCode.contains("Map") || converterCode.contains("map")) {
                return new ConverterInfo("string", ".*", "Comma-separated key=value pairs", "CSV to Map");
            }
        }

        if (converterCode.contains("valueOf")) {
            return new ConverterInfo("string", null, "Enum value (string name)", "String to Enum");
        }

        return null;
    }

    /**
     * Modifies a property schema in-place: widens type to a union {@code [original, "string"]},
     * attaches a regex pattern for validation, and appends the converter description.
     *
     * @param propSchema the individual property schema map to enrich
     * @param javaType   the resolved Java type name used to look up the converter
     */
    @SuppressWarnings("unchecked")
    private void enrichProperty(Map<String, Object> propSchema, String javaType) {
        if (javaType == null || !typeConverters.containsKey(javaType)) {
            return;
        }

        ConverterInfo converter = typeConverters.get(javaType);
        String currentType = (String) propSchema.get("type");

        if ("string".equals(converter.inputType) && !"string".equals(currentType)) {
            List<String> types = new ArrayList<>();
            if (currentType != null) {
                types.add(currentType);
            }
            types.add("string");
            propSchema.put("type", types);

            if (converter.pattern != null) {
                propSchema.put("pattern", converter.pattern);
            }

            String currentDesc = (String) propSchema.get("description");
            String converterNote = "\n\n" + converter.description;
            if (currentDesc != null && !currentDesc.contains(converter.description)) {
                propSchema.put("description", currentDesc + converterNote);
            } else if (currentDesc == null) {
                propSchema.put("description", converter.description);
            }

            propSchema.put("x-converter", converter.converterMethod);
        }
    }

    /**
     * Recursively walks the schema tree. For each node, infers the Java type from the JSON Schema
     * type (e.g. "integer" → "long" because Artemis uses long for all integer properties) or from
     * {@code x-java-class}, then delegates to {@link #enrichProperty} and recurses into
     * properties/items/additionalProperties.
     */
    @SuppressWarnings("unchecked")
    private void enrichSchema(Map<String, Object> schema) {
        String type = (String) schema.get("type");
        String javaClass = (String) schema.get("x-java-class");

        String javaType = null;
        if (type != null) {
            switch (type) {
                case "integer": javaType = "long"; break;
                case "number": javaType = "double"; break;
                case "boolean": javaType = "boolean"; break;
                case "string": javaType = "string"; break;
            }
        }

        if (javaClass != null) {
            String simpleName = javaClass.substring(javaClass.lastIndexOf('.') + 1);
            if (typeConverters.containsKey(simpleName)) {
                javaType = simpleName;
            }
        }

        if (javaType != null) {
            enrichProperty(schema, javaType);
        }

        if (schema.containsKey("properties")) {
            Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
            for (Object propSchema : properties.values()) {
                if (propSchema instanceof Map) {
                    enrichSchema((Map<String, Object>) propSchema);
                }
            }
        }

        if (schema.containsKey("items") && schema.get("items") instanceof Map) {
            enrichSchema((Map<String, Object>) schema.get("items"));
        }

        if (schema.containsKey("additionalProperties") && schema.get("additionalProperties") instanceof Map) {
            enrichSchema((Map<String, Object>) schema.get("additionalProperties"));
        }
    }

    /**
     * Information about a discovered type converter.
     */
    public static class ConverterInfo {
        public final String inputType;
        public final String pattern;
        public final String description;
        public final String converterMethod;

        /**
         * @param inputType       JSON Schema type the converter accepts (e.g. "string")
         * @param pattern         regex pattern for input validation, or {@code null} if unconstrained
         * @param description     human-readable description of the accepted format
         * @param converterMethod name of the underlying conversion method (for {@code x-converter})
         */
        public ConverterInfo(String inputType, String pattern, String description, String converterMethod) {
            this.inputType = inputType;
            this.pattern = pattern;
            this.description = description;
            this.converterMethod = converterMethod;
        }
    }
}
