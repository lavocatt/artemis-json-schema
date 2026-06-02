# Artemis JSON Schema Generator

Generates JSON Schema (Draft 7) for Apache Artemis broker configuration validation.

## Quick Start

```bash
# Generate schema (requires artemis-server to be built first)
cd artemis-jsonschema
mvn process-classes -Pgenerate-schema -Dgenerate-schema -DskipTests

# Output at:
# target/schema/org.apache.artemis/jsonschema/broker-config-schema.json
```

## Architecture

The generator uses a two-phase IR (Intermediate Representation) architecture that separates discovery from emission.

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                           Pipeline (orchestrator)                           │
├─────────────────────────────────────────────────────────────────────────────┤
│                                                                             │
│  Phase 1          Phase 2         Phase 3-4          Phase 5       Phase 7  │
│  ┌──────────┐    ┌──────────┐    ┌──────────┐     ┌──────────┐    ┌───────┐ │
│  │ Factory  │    │ IR Graph │    │Extractors│     │  Schema  │    │Output │ │
│  │Discovery │──▶│Generator │──▶│  + Merge │───▶│ Emitter  │──▶│ Files │ │
│  └──────────┘    └──────────┘    └──────────┘     └──────────┘    └───────┘ │
│                                                                             │
│  GenericFactory   BrokerConfig    7 Extractors     SchemaEmitter   JSON     │
│  Discovery        SchemaGenerator enrich IR        + 4 Strategy    MD       │
│  Extractor        IR              nodes            Emitters        .props   │
│                                                                             │
└─────────────────────────────────────────────────────────────────────────────┘
```

### Why Two Phases?

A single-pass approach cannot generate valid JSON Schema from a class graph because:

1. You don't know if a class is used once (inline) or multiple times (`$ref` to `$defs`) until the full traversal completes.
2. Enrichments (JavaDoc, XSD) need to be applied to IR nodes before emission, not post-hoc to JSON.
3. Factory polymorphism (TransportConfiguration) requires building synthetic variants during IR construction.

### Pipeline Phases

| Phase | Component | Input | Output |
|-------|-----------|-------|--------|
| 1 | `GenericFactoryDiscoveryExtractor` | Classpath | `FactoryParameterRegistry` |
| 2 | `BrokerConfigSchemaGeneratorIR` | `ConfigurationImpl.class` | `SchemaIR` graph |
| 3 | 7 `Extractor` implementations | Source files, XSD | `PropertyDescriptor` list |
| 4 | Pipeline enrichment loop | Descriptors + IR | Enriched IR nodes |
| 5 | `SchemaEmitter` + 4 `PropertyEmitter` strategies | Enriched IR | Raw JSON Schema |
| 6 | `TypeConverterEnricher` | Raw schema + converter info | Enriched schema |
| 7 | Output writers | Final schema | `.json`, `.md`, `.properties` |

### Data Model (SchemaIR)

```
SchemaIR
├── nodes: Map<className, ClassNode>
│   └── ClassNode
│       ├── properties: Map<name, PropertyNode>
│       │   └── PropertyNode
│       │       ├── schema: {type, default, enum, ...}
│       │       ├── propertyType: PRIMITIVE | NESTED_OBJECT | MAP_VALUE | COLLECTION_ELEMENT
│       │       ├── targetClassName (for object references)
│       │       └── factoryVariants (for TransportConfiguration)
│       ├── metadata: {x-java-class, description, ...}
│       ├── subclasses: [class names]
│       └── superclass: class name
├── usageContexts: Map<className, Set<paths>>  (drives $ref decisions)
└── enrichments: Map<path, metadata>           (applied during emission)
```

### Emitter Strategy Pattern

Each property type has a dedicated emitter that knows how to produce JSON Schema:

| PropertyType | Emitter | Schema Pattern |
|-------------|---------|----------------|
| `PRIMITIVE` | `PrimitivePropertyEmitter` | `{"type": "string", "default": ...}` |
| `NESTED_OBJECT` | `NestedObjectPropertyEmitter` | `{"$ref": "#/$defs/X"}` or inline |
| `MAP_VALUE` | `MapValuePropertyEmitter` | `{"type": "object", "additionalProperties": {...}}` |
| `COLLECTION_ELEMENT` | `CollectionElementPropertyEmitter` | `{"type": "object", "additionalProperties": {...}}` with oneOf for polymorphism |

### Extractor Sources

| Extractor | Parses | Contributes |
|-----------|--------|-------------|
| `JavaDocExtractor` | `*Configuration.java` | Descriptions (4-level fallback: setter → getter → field → interface) |
| `FactoryParameterJavaDocExtractor` | `TransportConstants.java` | Descriptions for `*_PROP_NAME` constants |
| `XsdExtractor` | `artemis-configuration.xsd` | Types, defaults, enums, min/max |
| `ConstantsExtractor` | `AddressSettings`, `ConfigurationImpl` | `DEFAULT_*` constant values |
| `XmlParserExtractor` | `FileConfigurationParser.java` | Attribute names from XML parser calls |
| `EnrichmentExtractor` | JAAS modules, Plugins | Map-based param discovery |
| `MetadataExtractor` | `ConfigurationImpl`, Validators | Hot-reload whitelist, validation markers |

## Configuration

`src/main/resources/META-INF/schema-generator-config.json`:

```json
{
  "ignoredProperties": ["class", "type", "uri", "parent"],
  "xsdComplexTypeToPathPattern": {
    "divertType": "divertConfigurations.*",
    "bridgeType": "bridgeConfigurations.*",
    ...
  }
}
```

- ignoredProperties: Property names excluded from IR traversal. Add entries here if a new property causes circular references.
- xsdComplexTypeToPathPattern: Maps XSD complexType names to broker.properties path prefixes. Add entries here when new complexTypes are added to the XSD.

## Extension Guide

### Adding a new broker configuration property

Nothing to do. Reflection auto-discovers it from `ConfigurationImpl`.

### Adding documentation for a property

Option A (recommended): Add JavaDoc to the setter or getter in the Configuration class.

Option B (explicit): Add `@ConfigProperty(description = "...")` to the method:
```java
@ConfigProperty(description = "Maximum disk usage percentage before producers are blocked")
public int getMaxDiskUsage() { ... }
```

### Documenting a new factory parameter

Add JavaDoc above the `*_PROP_NAME` constant in `TransportConstants.java`:
```java
/** Enables automatic SSL certificate reloading on file change. */
public static final String SSL_AUTO_RELOAD_PROP_NAME = "sslAutoReload";
```

### Adding a new enrichment source

1. Create a class implementing `Extractor`
2. Implement `extract(Path artemisRoot)` returning `List<PropertyDescriptor>`
3. Add it to the `enrichers` list in `Pipeline.run()`

### Supporting a new property type

1. Add a value to `SchemaIR.PropertyType` enum
2. Create a `PropertyEmitter` implementation
3. Register in `SchemaEmitter` constructor
4. Add the IR building logic in `BrokerConfigSchemaGeneratorIR.buildPropertyIR()`

### Adding a new XSD complexType

Edit `META-INF/schema-generator-config.json`:
```json
"xsdComplexTypeToPathPattern": {
  "myNewType": "myConfigurations.*"
}
```

## What Breaks When Artemis Changes

**Nothing to worry about:**
Adding a new property to `ConfigurationImpl`, adding JavaDoc, adding a new XSD element — all handled automatically.

**Update the config file** (`META-INF/schema-generator-config.json`):
- New XSD complexType added? Add an entry to `xsdComplexTypeToPathPattern`.
- Property causes infinite recursion? Add it to `ignoredProperties`.

**Requires code changes:**
- `FileConfigurationParser` method renamed → update `XmlParserExtractor.METHOD_TO_PATH_PREFIX`
- LoginModule stops using `options.get("key")` pattern → `JaasOptionExtractor` won't find its params
- New factory-polymorphic type beyond `TransportConfiguration` → update `PolymorphismResolver`
- `filterFactoriesByContext()` relies on "acceptor"/"connector" appearing in property names

## Testing

```bash
# Unit tests
mvn test -pl artemis-jsonschema

# Golden-file regression test (verifies byte-for-byte output)
mvn test -pl artemis-jsonschema -Dtest=GoldenSchemaTest

# Regenerate golden file after intentional changes
mvn process-classes -Pgenerate-schema -Dgenerate-schema -DskipTests
cp target/schema/org.apache.artemis/jsonschema/broker-config-schema.json \
   src/test/resources/golden-schema.json
```

## License

Apache License 2.0 — See LICENSE file in repository root.
