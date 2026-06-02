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
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.javadoc.Javadoc;
import org.apache.artemis.jsonschema.model.PropertyDescriptor;
import org.apache.artemis.jsonschema.model.PropertyMetadata;
import org.apache.artemis.jsonschema.model.PropertySource;
import org.apache.artemis.jsonschema.model.SchemaGeneratorConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Extracts JavaDoc from factory parameter constants (e.g., TransportConstants).
 *
 * Scans files like TransportConstants.java for constants ending in _PROP_NAME
 * and extracts their JavaDoc comments to enrich factory parameter descriptions.
 */
public class FactoryParameterJavaDocExtractor implements Extractor {

    @Override
    public String getName() {
        return "Factory Parameter JavaDoc Extractor";
    }

    /** {@inheritDoc} */
    @Override
    public List<PropertyDescriptor> extract(Path artemisRoot) throws ExtractionException {
        try {
            List<PropertyDescriptor> descriptors = new ArrayList<>();

            List<String> configFiles = SchemaGeneratorConfig.load().getFactoryParameterFiles();
            List<Path> constantFiles = new java.util.ArrayList<>();
            for (String relativePath : configFiles) {
                constantFiles.add(artemisRoot.resolve(relativePath));
            }

            for (Path file : constantFiles) {
                if (Files.exists(file)) {
                    extractFromFile(file, descriptors);
                }
            }

            return descriptors;
        } catch (ExtractionException e) {
            throw e;
        } catch (Exception e) {
            throw new ExtractionException(getName(), "Failed to extract factory parameter JavaDocs", e);
        }
    }

    /**
     * Parse a single constants source file for *_PROP_NAME fields with JavaDoc.
     *
     * @param file        path to the constants source file
     * @param descriptors accumulator for extracted descriptors
     * @return number of distinct parameter descriptions extracted
     * @throws Exception if source parsing fails
     */
    private int extractFromFile(Path file, List<PropertyDescriptor> descriptors) throws Exception {
        int count = 0;

        CompilationUnit cu = StaticJavaParser.parse(file);

        // Find all field declarations
        for (FieldDeclaration field : cu.findAll(FieldDeclaration.class)) {
            // Check if it's a constant ending with _PROP_NAME
            for (VariableDeclarator var : field.getVariables()) {
                String constantName = var.getNameAsString();

                if (constantName.endsWith("_PROP_NAME") && var.getInitializer().isPresent()) {
                    // Get the actual parameter name from the initializer
                    if (var.getInitializer().get() instanceof StringLiteralExpr) {
                        StringLiteralExpr literal = (StringLiteralExpr) var.getInitializer().get();
                        String parameterName = literal.asString();

                        // Extract JavaDoc if present
                        if (field.getJavadoc().isPresent()) {
                            Javadoc javadoc = field.getJavadoc().get();
                            String description = javadoc.getDescription().toText().trim();

                            if (!description.isEmpty()) {
                                // Create descriptor for this factory parameter
                                // Path pattern: acceptorConfigurations.*.params.<paramName>
                                // and connectorConfigurations.*.params.<paramName>

                                for (String configType : List.of("acceptorConfigurations", "connectorConfigurations")) {
                                    PropertyDescriptor descriptor = new PropertyDescriptor(
                                        configType + ".*.params." + parameterName,
                                        PropertySource.JAVADOC
                                    );
                                    PropertyMetadata metadata = descriptor.getMetadata();
                                    metadata.setDescription(description);
                                    descriptors.add(descriptor);
                                }

                                count++;
                            }
                        }
                    }
                }
            }
        }

        return count;
    }
}
