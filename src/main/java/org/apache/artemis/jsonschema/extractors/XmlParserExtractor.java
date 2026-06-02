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

package org.apache.artemis.jsonschema.extractors;


import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import org.apache.artemis.jsonschema.model.PropertyDescriptor;
import org.apache.artemis.jsonschema.model.PropertySource;
import org.apache.artemis.jsonschema.model.SchemaGeneratorConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Extracts property metadata by analyzing FileConfigurationParser.java getAttribute() calls.
 *
 * <p>Uses JavaParser AST for source code analysis. This extractor analyzes how the
 * XML configuration parser reads attributes to discover property names and their usage patterns.
 *
 * <p>Strategy:
 * <ol>
 *   <li>Find all getAttribute(), getAttributeProperty(), getBoolean(), getInteger(), etc. calls</li>
 *   <li>Extract XML attribute names from string literals</li>
 *   <li>Map parseXxxConfiguration() method names to property paths</li>
 *   <li>Auto-detect path prefixes from method naming conventions</li>
 * </ol>
 */
public class XmlParserExtractor implements Extractor {

    private static final Map<String, String> METHOD_TO_PATH_PREFIX =
        SchemaGeneratorConfig.load().getXmlParserMethodToPath();

    private static final Set<String> ATTRIBUTE_GETTER_METHODS = new HashSet<>(Arrays.asList(
        "getAttribute", "getAttributeProperty", "getBoolean", "getInteger", "getLong",
        "getPrimitiveBoolean", "getPrimitiveLong", "getTextContent", "getString"
    ));

    /** {@inheritDoc} */
    @Override
    public List<PropertyDescriptor> extract(Path artemisRoot) throws ExtractionException {
        try {
            List<PropertyDescriptor> descriptors = new ArrayList<>();

            SchemaGeneratorConfig config = SchemaGeneratorConfig.load();
            Path parserFile = null;
            for (String dir : config.getJavadocSourceDirs()) {
                Path candidate = artemisRoot.resolve(dir).resolve(config.getXmlParserSource());
                if (Files.exists(candidate)) {
                    parserFile = candidate;
                    break;
                }
            }
            if (parserFile == null) {
                throw new ExtractionException(getName(), "FileConfigurationParser.java not found");
            }

            CompilationUnit cu = StaticJavaParser.parse(parserFile);

            // Find methods listed in config + parseMain (top-level properties)
            List<MethodDeclaration> parseMethods = cu.findAll(MethodDeclaration.class).stream()
                .filter(m -> METHOD_TO_PATH_PREFIX.containsKey(m.getNameAsString()) ||
                            m.getNameAsString().equals("parseMain"))
                .collect(java.util.stream.Collectors.toList());

            for (MethodDeclaration method : parseMethods) {
                descriptors.addAll(extractFromMethod(method));
            }

            return descriptors;
        } catch (ExtractionException e) {
            throw e;
        } catch (Exception e) {
            throw new ExtractionException(getName(), "Failed to parse FileConfigurationParser.java", e);
        }
    }

    /**
     * Extract property descriptors from a parseXxxConfiguration method.
     *
     * @param method the AST method declaration to scan for getAttribute calls
     * @return descriptors for each discovered XML attribute property
     */
    private List<PropertyDescriptor> extractFromMethod(MethodDeclaration method) {
        List<PropertyDescriptor> descriptors = new ArrayList<>();
        String methodName = method.getNameAsString();

        // Determine property path prefix for this method
        String pathPrefix = determinePathPrefix(methodName);

        // Find all getAttribute* calls in this method
        List<MethodCallExpr> getAttrCalls = method.findAll(MethodCallExpr.class).stream()
            .filter(call -> ATTRIBUTE_GETTER_METHODS.contains(call.getNameAsString()))
            .collect(java.util.stream.Collectors.toList());

        for (MethodCallExpr call : getAttrCalls) {
            // Extract XML attribute name from first string literal argument
            Optional<String> attrNameOpt = extractAttributeName(call);
            if (!attrNameOpt.isPresent()) {
                continue;
            }

            String xmlAttrName = attrNameOpt.get();

            // Convert XML attribute name to property name
            // node-id → nodeId
            // max-size-bytes → maxSizeBytes
            String propertyName = xmlAttributeToPropertyName(xmlAttrName);

            // Build full property path
            String fullPath = pathPrefix.isEmpty() ? propertyName : pathPrefix + "." + propertyName;

            // Infer type from getter method name
            String type = inferTypeFromGetter(call.getNameAsString());

            // Create descriptor
            PropertyDescriptor descriptor = new PropertyDescriptor(fullPath, PropertySource.XML_PARSER);
            descriptor.getMetadata().setType(type);

            descriptors.add(descriptor);
        }

        return descriptors;
    }

    /**
     * Look up property path prefix from config. parseMain returns empty (root level).
     *
     * @param methodName parser method name (e.g. "parseAddressSettings")
     * @return dotted path prefix, or empty string for root-level methods
     */
    private String determinePathPrefix(String methodName) {
        if ("parseMain".equals(methodName)) {
            return "";
        }
        return METHOD_TO_PATH_PREFIX.getOrDefault(methodName, "");
    }

    /**
     * Extract XML attribute name from getAttribute() call.
     * Returns the string literal from the first or second argument.
     *
     * @param call the getAttribute/getBoolean/etc. AST call expression
     * @return the attribute name string, or empty if not resolvable
     */
    private Optional<String> extractAttributeName(MethodCallExpr call) {
        // getAttribute(element, "attribute-name")
        // getBoolean(element, "attribute-name")
        // etc.

        if (call.getArguments().size() < 2) {
            return Optional.empty();
        }

        // Second argument is usually the attribute name
        if (call.getArgument(1) instanceof StringLiteralExpr) {
            return Optional.of(((StringLiteralExpr) call.getArgument(1)).getValue());
        }

        // Some methods have attribute name as third argument
        if (call.getArguments().size() >= 3 && call.getArgument(2) instanceof StringLiteralExpr) {
            return Optional.of(((StringLiteralExpr) call.getArgument(2)).getValue());
        }

        return Optional.empty();
    }

    /**
     * Convert XML attribute name to Java property name.
     * node-id → nodeId, max-size-bytes → maxSizeBytes
     *
     * @param xmlAttrName hyphenated XML attribute name
     * @return camelCase property name
     */
    private String xmlAttributeToPropertyName(String xmlAttrName) {
        if (!xmlAttrName.contains("-")) {
            return xmlAttrName;
        }

        String[] parts = xmlAttrName.split("-");
        StringBuilder result = new StringBuilder(parts[0].toLowerCase());

        for (int i = 1; i < parts.length; i++) {
            String part = parts[i].toLowerCase();
            if (!part.isEmpty()) {
                result.append(Character.toUpperCase(part.charAt(0)));
                result.append(part.substring(1));
            }
        }

        return result.toString();
    }

    /**
     * Infer JSON Schema type from getter method name.
     *
     * @param getterName the parser method name (e.g. "getBoolean", "getLong")
     * @return JSON Schema type string
     */
    private String inferTypeFromGetter(String getterName) {
        switch (getterName) {
            case "getBoolean":
            case "getPrimitiveBoolean":
                return "boolean";
            case "getInteger":
            case "getLong":
            case "getPrimitiveLong":
                return "integer";
            case "getDouble":
            case "getFloat":
                return "number";
            case "getAttribute":
            case "getAttributeProperty":
            case "getString":
            case "getTextContent":
            default:
                return "string";
        }
    }

    @Override
    public String getName() {
        return "XmlParserExtractor";
    }
}
