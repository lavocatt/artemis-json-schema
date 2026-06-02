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

import org.apache.artemis.jsonschema.model.PropertyDescriptor;
import org.apache.artemis.jsonschema.model.PropertySource;
import org.apache.artemis.jsonschema.model.SchemaGeneratorConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.*;

public class ConstantsExtractor implements Extractor {

    private static final Logger LOG = LoggerFactory.getLogger(ConstantsExtractor.class);

    private static final Map<String, String> CLASS_TO_PROPERTY_PREFIX = new HashMap<>();
    static {
        CLASS_TO_PROPERTY_PREFIX.put("AddressSettings", "addressSettings");
        CLASS_TO_PROPERTY_PREFIX.put("ConfigurationImpl", "");
        CLASS_TO_PROPERTY_PREFIX.put("ServerLocatorImpl", "");
    }

    /** {@inheritDoc} */
    @Override
    public List<PropertyDescriptor> extract(Path artemisRoot) throws ExtractionException {
        try {
            List<PropertyDescriptor> descriptors = new ArrayList<>();
            List<String> sourceFiles = SchemaGeneratorConfig.load().getConstantSourceFiles();

            for (String relativePath : sourceFiles) {
                String className = deriveClassName(relativePath);
                if (className == null) {
                    LOG.warn("Cannot derive class name from path: {}", relativePath);
                    continue;
                }

                Class<?> clazz;
                try {
                    clazz = Class.forName(className);
                } catch (ClassNotFoundException e) {
                    LOG.warn("Class not on classpath, skipping: {}", className);
                    continue;
                }

                String simpleName = clazz.getSimpleName();
                String prefix = CLASS_TO_PROPERTY_PREFIX.getOrDefault(simpleName, "");

                for (Field field : clazz.getDeclaredFields()) {
                    int mods = field.getModifiers();
                    if (!Modifier.isPublic(mods) || !Modifier.isStatic(mods) || !Modifier.isFinal(mods)) {
                        continue;
                    }
                    if (!field.getName().startsWith("DEFAULT_")) {
                        continue;
                    }

                    Object rawValue;
                    try {
                        rawValue = field.get(null);
                    } catch (Exception e) {
                        LOG.debug("Cannot read field {}.{}: {}", simpleName, field.getName(), e.getMessage());
                        continue;
                    }

                    Object value = normalizeValue(rawValue);
                    if (value == null) {
                        continue;
                    }

                    String propertyName = constantToPropertyName(field.getName());
                    String fullPath = prefix.isEmpty() ? propertyName : prefix + ".*." + propertyName;

                    PropertyDescriptor descriptor = new PropertyDescriptor(fullPath, PropertySource.CLASS_DEFAULTS);
                    descriptor.getMetadata().setDefaultValue(value);

                    if (value != null) {
                        descriptor.getMetadata().setType(inferType(value));
                    }

                    descriptors.add(descriptor);
                }
            }

            return descriptors;
        } catch (Exception e) {
            throw new ExtractionException(getName(), "Failed to extract constants", e);
        }
    }

    /**
     * Normalize a field value to a JSON-serializable type.
     * Primitives, wrappers, Strings, and Numbers pass through.
     * Enums become their name(). Other objects become toString().
     *
     * @param raw the reflectively-read field value
     * @return normalized JSON-safe value, or {@code null} if unusable
     */
    private Object normalizeValue(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String || raw instanceof Number || raw instanceof Boolean) {
            return raw;
        }
        if (raw instanceof Enum) {
            return ((Enum<?>) raw).name();
        }
        String str = raw.toString();
        if (str == null || str.isEmpty()) {
            return null;
        }
        return str;
    }

    /**
     * Derive a fully qualified class name from a source file relative path.
     *
     * @param relativePath path relative to Artemis root, containing "src/main/java/"
     * @return fully qualified class name, or {@code null} if the path format is unrecognized
     */
    private String deriveClassName(String relativePath) {
        int idx = relativePath.indexOf("src/main/java/");
        if (idx < 0) {
            return null;
        }
        String classPath = relativePath.substring(idx + "src/main/java/".length());
        if (!classPath.endsWith(".java")) {
            return null;
        }
        return classPath.substring(0, classPath.length() - 5).replace('/', '.');
    }

    /**
     * Convert a DEFAULT_* constant name to its camelCase property name.
     * E.g. DEFAULT_MAX_SIZE_BYTES → maxSizeBytes.
     *
     * @param constantName SCREAMING_SNAKE_CASE constant name with DEFAULT_ prefix
     * @return camelCase property name
     */
    private String constantToPropertyName(String constantName) {
        if (!constantName.startsWith("DEFAULT_")) {
            return constantName;
        }

        String withoutPrefix = constantName.substring(8);
        String[] parts = withoutPrefix.toLowerCase().split("_");
        StringBuilder result = new StringBuilder(parts[0]);
        for (int i = 1; i < parts.length; i++) {
            result.append(Character.toUpperCase(parts[i].charAt(0)));
            result.append(parts[i].substring(1));
        }

        return result.toString();
    }

    /**
     * Infer JSON Schema type from a runtime value's Java type.
     *
     * @param value the value whose type determines the schema type
     * @return JSON Schema type string ("boolean", "integer", "number", "string", or "null")
     */
    private String inferType(Object value) {
        if (value == null) {
            return "null";
        } else if (value instanceof Boolean) {
            return "boolean";
        } else if (value instanceof Integer || value instanceof Long) {
            return "integer";
        } else if (value instanceof Double || value instanceof Float) {
            return "number";
        } else {
            return "string";
        }
    }

    @Override
    public String getName() {
        return "ConstantsExtractor";
    }
}
