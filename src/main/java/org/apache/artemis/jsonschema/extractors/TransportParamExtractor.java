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

import org.apache.artemis.jsonschema.annotation.Heuristic;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.comments.JavadocComment;
import com.github.javaparser.javadoc.Javadoc;
import org.apache.artemis.jsonschema.model.PropertyDescriptor;
import org.apache.artemis.jsonschema.model.PropertySource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class TransportParamExtractor implements Extractor {

    private static final Logger LOG = LoggerFactory.getLogger(TransportParamExtractor.class);

    /** {@inheritDoc} */
    @Override
    public List<PropertyDescriptor> extract(Path artemisRoot) throws ExtractionException {
        try {
            List<PropertyDescriptor> descriptors = new ArrayList<>();

            descriptors.addAll(extractConstantsFromFile(
                artemisRoot.resolve("artemis-core-client/src/main/java/org/apache/activemq/artemis/core/remoting/impl/netty/TransportConstants.java"),
                "acceptorConfigurations.*.params",
                "connectorConfigurations.*.params"
            ));

            descriptors.addAll(extractConstantsFromFile(
                artemisRoot.resolve("artemis-server/src/main/java/org/apache/activemq/artemis/core/remoting/impl/invm/TransportConstants.java"),
                "acceptorConfigurations.*.params",
                "connectorConfigurations.*.params"
            ));

            LOG.info("Found {} transport param properties", descriptors.size());
            return descriptors;
        } catch (ExtractionException e) {
            throw e;
        } catch (Exception e) {
            throw new ExtractionException(getName(), "Failed to extract transport param properties", e);
        }
    }

    /**
     * Extract transport param descriptors from a single TransportConstants source file.
     * Matches *_PROP_NAME constants to their DEFAULT_* counterparts and JavaDoc.
     *
     * @param sourceFile   path to the TransportConstants.java source
     * @param pathPrefixes property path prefixes to emit for each discovered param
     * @return descriptors for each param × prefix combination, or empty if the file is missing
     * @throws Exception if source parsing fails
     */
    private List<PropertyDescriptor> extractConstantsFromFile(Path sourceFile, String... pathPrefixes) throws Exception {
        if (!Files.exists(sourceFile)) {
            return Collections.emptyList();
        }

        CompilationUnit cu = StaticJavaParser.parse(sourceFile);
        List<PropertyDescriptor> descriptors = new ArrayList<>();

        Map<String, Object> propDefaults = new HashMap<>();
        Map<String, String> propDescriptions = new HashMap<>();

        cu.findAll(FieldDeclaration.class).stream()
            .filter(field -> field.isStatic() && field.isFinal() && field.isPublic())
            .forEach(field -> {
                for (VariableDeclarator var : field.getVariables()) {
                    String fieldName = var.getNameAsString();
                    if (fieldName.startsWith("DEFAULT_") && var.getInitializer().isPresent()) {
                        String initValue = var.getInitializer().get().toString();
                        Object defaultValue = parseDefaultValue(initValue, field.getElementType().asString());

                        String baseName = fieldName.substring("DEFAULT_".length());
                        String propNameConstant = baseName + "_PROP_NAME";

                        cu.findAll(FieldDeclaration.class).stream()
                            .filter(f -> f.isStatic() && f.isFinal() && f.isPublic())
                            .forEach(f -> {
                                for (VariableDeclarator v : f.getVariables()) {
                                    if (v.getNameAsString().equals(propNameConstant) && v.getInitializer().isPresent()) {
                                        String propName = v.getInitializer().get().toString().replace("\"", "");
                                        propDefaults.put(propName, defaultValue);
                                    }
                                }
                            });
                    }

                    if (fieldName.endsWith("_PROP_NAME") && var.getInitializer().isPresent()) {
                        String propName = var.getInitializer().get().toString().replace("\"", "");

                        Optional<JavadocComment> javadocOpt = field.getJavadocComment();
                        if (javadocOpt.isPresent()) {
                            try {
                                Javadoc javadoc = javadocOpt.get().parse();
                                String description = javadoc.getDescription().toText().trim();
                                if (!description.isEmpty()) {
                                    description = description.replaceAll("\\s+", " ");
                                    propDescriptions.put(propName, description);
                                }
                            } catch (Exception e) {
                                // Skip malformed JavaDoc
                            }
                        }
                    }
                }
            });

        cu.findAll(FieldDeclaration.class).stream()
            .filter(field -> field.isStatic() && field.isFinal() && field.isPublic())
            .filter(field -> field.getElementType().asString().equals("String"))
            .forEach(field -> {
                for (VariableDeclarator var : field.getVariables()) {
                    String fieldName = var.getNameAsString();
                    if (fieldName.endsWith("_PROP_NAME") && var.getInitializer().isPresent()) {
                        String propName = var.getInitializer().get().toString().replace("\"", "");
                        String type = inferTypeFromFieldName(fieldName);

                        for (String pathPrefix : pathPrefixes) {
                            PropertyDescriptor desc = new PropertyDescriptor(
                                pathPrefix + "." + propName,
                                PropertySource.ENRICHMENT
                            );
                            desc.getMetadata().setType(type);
                            desc.setEnrichmentPattern(pathPrefix);

                            if (propDefaults.containsKey(propName)) {
                                desc.getMetadata().setDefaultValue(propDefaults.get(propName));
                            }

                            if (propDescriptions.containsKey(propName)) {
                                desc.getMetadata().setDescription(propDescriptions.get(propName));
                            }

                            descriptors.add(desc);
                        }
                    }
                }
            });

        return descriptors;
    }

    /**
     * Parse a constant initializer expression into a typed default value.
     *
     * @param initValue the AST initializer string (e.g. {@code "\"localhost\""}, {@code "8080"})
     * @param type      Java type name of the field (e.g. "int", "boolean", "String")
     * @return parsed typed value, or {@code null} if parsing fails
     */
    private Object parseDefaultValue(String initValue, String type) {
        if (initValue.startsWith("\"") && initValue.endsWith("\"")) {
            return initValue.substring(1, initValue.length() - 1);
        }

        if (type.equals("int") || type.equals("Integer")) {
            try {
                return Integer.parseInt(initValue);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (type.equals("long") || type.equals("Long")) {
            try {
                String value = initValue.replaceAll("L$", "");
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (type.equals("boolean") || type.equals("Boolean")) {
            return Boolean.parseBoolean(initValue);
        }

        return initValue;
    }

    /**
     * Infer JSON Schema type from substrings in a *_PROP_NAME constant's field name.
     *
     * @param fieldName the SCREAMING_SNAKE_CASE constant name
     * @return inferred JSON Schema type ("boolean", "integer", or "string")
     */
    @Heuristic("Infers JSON type from constant field name substrings like ENABLED, PORT, TIMEOUT")
    private String inferTypeFromFieldName(String fieldName) {
        String upper = fieldName.toUpperCase();

        if (upper.contains("ENABLED") || upper.contains("DISABLE") ||
            upper.contains("USE_") || upper.contains("NEED_") ||
            upper.contains("ALLOW") || upper.contains("VERIFY") ||
            upper.contains("AUTO_")) {
            return "boolean";
        }

        if (upper.contains("PORT") || upper.contains("_ID") ||
            upper.contains("TIMEOUT") || upper.contains("SIZE") ||
            upper.contains("LIMIT") || upper.contains("COUNT") ||
            upper.contains("THREADS") || upper.contains("INTERVAL")) {
            return "integer";
        }

        return "string";
    }

    @Override
    public String getName() {
        return "TransportParamExtractor";
    }
}
