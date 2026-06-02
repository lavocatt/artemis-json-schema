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
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.apache.artemis.jsonschema.model.PropertyDescriptor;
import org.apache.artemis.jsonschema.model.PropertySource;
import org.apache.artemis.jsonschema.model.SchemaGeneratorConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * Discovers JAAS LoginModule configuration options by parsing source code.
 *
 * <p>Scans Java files in the JAAS source directory for classes implementing
 * {@code LoginModule}, then finds {@code options.get("key")} and
 * {@code options.getOrDefault("key", ...)} calls to extract the option names
 * each module expects.
 *
 * <p>This is source-parsing based (not reflection) because JAAS options are
 * retrieved at runtime from an opaque {@code Map<String, ?>} — there are no
 * static fields or annotations to reflect on.
 */
public class JaasOptionExtractor implements Extractor {

    private static final Logger LOG = LoggerFactory.getLogger(JaasOptionExtractor.class);

    /**
     * Scan JAAS LoginModule source files for {@code options.get("key")} calls.
     *
     * @param artemisRoot path to Artemis source root
     * @return descriptors for each discovered JAAS option, keyed to {@code jaasConfigs.*.<key>}
     */
    @Override
    public List<PropertyDescriptor> extract(Path artemisRoot) throws ExtractionException {
        try {
            List<PropertyDescriptor> descriptors = new ArrayList<>();

            String jaasPath = SchemaGeneratorConfig.load().getJaasSourceDir();
            Path jaasDir = artemisRoot.resolve(jaasPath);
            if (!Files.exists(jaasDir)) {
                return descriptors;
            }

            try (Stream<Path> paths = Files.walk(jaasDir)) {
                paths.filter(p -> p.toString().endsWith(".java"))
                    .forEach(javaFile -> {
                        try {
                            CompilationUnit cu = StaticJavaParser.parse(javaFile);

                            cu.findAll(ClassOrInterfaceDeclaration.class).forEach(classDecl -> {
                                boolean isLoginModule = classDecl.getImplementedTypes().stream()
                                    .anyMatch(t -> t.getNameAsString().contains("LoginModule"));

                                if (isLoginModule) {
                                    String className = classDecl.getNameAsString();
                                    List<PropertyDescriptor> moduleProps = extractOptionsFromLoginModule(classDecl, className);
                                    descriptors.addAll(moduleProps);
                                }
                            });
                        } catch (Exception e) {
                            // Skip files that fail to parse
                        }
                    });
            }

            if (descriptors.size() > 0) {
                LOG.info("Found {} JAAS module options", descriptors.size());
            }
            return descriptors;
        } catch (Exception e) {
            throw new ExtractionException(getName(), "Failed to extract JAAS module options", e);
        }
    }

    /**
     * Extract option keys from a single LoginModule class by finding options.get("key") calls.
     * Resolves constant references (e.g., options.get(CONNECTION_URL) where CONNECTION_URL = "connectionUrl").
     *
     * @param classDecl the parsed class AST node
     * @param className simple name of the LoginModule (for logging)
     * @return descriptors for each discovered option, or empty if none found
     */
    private List<PropertyDescriptor> extractOptionsFromLoginModule(ClassOrInterfaceDeclaration classDecl, String className) {
        List<PropertyDescriptor> descriptors = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        Map<String, String> constants = new HashMap<>();
        classDecl.findAll(FieldDeclaration.class).forEach(field -> {
            if (field.isStatic() && field.isFinal()) {
                field.getVariables().forEach(var -> {
                    if (var.getInitializer().isPresent()) {
                        String value = var.getInitializer().get().toString().replace("\"", "");
                        constants.put(var.getNameAsString(), value);
                    }
                });
            }
        });

        classDecl.findAll(MethodCallExpr.class).forEach(call -> {
            if ((call.getNameAsString().equals("get") || call.getNameAsString().equals("getOrDefault"))
                && call.getScope().isPresent()
                && call.getScope().get().toString().contains("options")) {

                if (call.getArguments().size() > 0) {
                    Expression arg = call.getArgument(0);
                    String key = null;

                    if (arg.isStringLiteralExpr()) {
                        key = arg.asStringLiteralExpr().asString();
                    } else if (arg.isNameExpr()) {
                        String constName = arg.asNameExpr().getNameAsString();
                        key = constants.get(constName);
                    }

                    if (key != null && !seen.contains(key)) {
                        seen.add(key);

                        String type = inferTypeFromContext(call.toString());

                        String path = "jaasConfigs.*." + key;
                        PropertyDescriptor desc = new PropertyDescriptor(path, PropertySource.ENRICHMENT);
                        desc.getMetadata().setType(type);
                        desc.setEnrichmentPattern("jaasConfigs.*");
                        descriptors.add(desc);
                    }
                }
            }
        });

        return descriptors;
    }

    /**
     * @param context the toString() of the method call expression surrounding the option read
     * @return JSON Schema type inferred from parse patterns, defaults to "string"
     */
    @Heuristic("Infers JSON type from surrounding parse method calls like Boolean.parseBoolean")
    private String inferTypeFromContext(String context) {
        if (context.contains("Boolean.parseBoolean") || context.contains("booleanOption")) {
            return "boolean";
        }
        if (context.contains("Integer.parseInt")) {
            return "integer";
        }
        if (context.contains("Long.parseLong")) {
            return "integer";
        }
        if (context.contains("Double.parseDouble")) {
            return "number";
        }
        return "string";
    }

    @Override
    public String getName() {
        return "JaasOptionExtractor";
    }
}
