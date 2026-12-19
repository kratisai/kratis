package com.kratisai.controlplane.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.kratisai.controlplane.api.wsdto.ActivityKind;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.ActivityType;
import com.kratisai.controlplane.api.wsdto.ClientPayload;
import com.kratisai.controlplane.api.wsdto.ClientPayloadType;
import com.kratisai.controlplane.api.wsdto.ClientRpcPayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentConnectorResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.JsonRpcError;
import com.kratisai.controlplane.api.wsdto.JsonRpcErrorCodes;
import com.kratisai.controlplane.api.wsdto.JsonRpcInboundRequest;
import com.kratisai.controlplane.api.wsdto.JsonRpcRequest;
import com.kratisai.controlplane.api.wsdto.JsonRpcResponse;
import com.kratisai.controlplane.api.wsprotocol.Direction;
import com.kratisai.controlplane.api.wsprotocol.MessageKind;
import com.kratisai.controlplane.model.CredentialType;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class ProtocolConformanceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
            .setDefaultPropertyInclusion(JsonInclude.Include.NON_NULL);

    /** Canonical schemas and OpenRPC documents live under protocol/ as YAML. */
    private static final ObjectMapper YAML_MAPPER = new YAMLMapper();

    /**
     * Schema enum positions whose Java owner is not reachable by record traversal, or whose owner
     * is deliberately narrower than the Java ingestion model.
     */
    private static final Map<String, Class<?>> SCHEMA_ENUM_OWNERS = Map.ofEntries(
            Map.entry(
                    "client/schemas/results/execution_activity.schema.yaml#/properties/activityType",
                    ActivityType.class),
            Map.entry(
                    "client/schemas/results/execution_activity.schema.yaml#/properties/detail/properties/kind",
                    ActivityKind.class),
            Map.entry("client/schemas/results/execution_activity.schema.yaml#/properties/status", ActivityStatus.class),
            Map.entry(
                    "environment/schemas/requests/activity.schema.yaml#/properties/activityType",
                    ConnectorActivityType.class),
            Map.entry(
                    "environment/schemas/requests/register_git_auth.schema.yaml#/properties/credentialType",
                    CredentialType.class));

    /**
     * The activity types the connector may emit. Mirrors {@code sidecar/acp.ActivityTypes}; the
     * control-plane-originated types (END_TURN, PUBLISH, ATTACHMENT, PREVIEW) are intentionally
     * absent.
     */
    enum ConnectorActivityType {
        THINKING,
        RESEARCH,
        EDITED,
        COMMAND,
        MESSAGE,
        ELICITATION,
        PLAN,
        WARNING
    }

    private static Path protocolDir() {
        Path relative = Paths.get("../protocol");
        if (Files.isDirectory(relative)) {
            return relative;
        }
        Path local = Paths.get("protocol");
        if (Files.isDirectory(local)) {
            return local;
        }
        throw new IllegalStateException(
                "Cannot locate the protocol directory; run tests from the control-plane module");
    }

    @Test
    void closedCollectionMatchesClientProtocolExactly() throws Exception {
        assertMethodSetsMatch(
                protocolDir().resolve("client/openrpc.yaml"),
                clientMethods(),
                "Every client method in the closed collection must exist in protocol/client/openrpc.yaml "
                        + "and vice versa");
    }

    @Test
    void closedCollectionMatchesEnvironmentProtocolExactly() throws Exception {
        assertMethodSetsMatch(
                protocolDir().resolve("environment/openrpc.yaml"),
                environmentMethods(),
                "Every environment method in the closed collection must exist in "
                        + "protocol/environment/openrpc.yaml and vice versa");
    }

    @Test
    void everyMethodMatchesDirectionKindAndParamsSchema() throws Exception {
        verifyProtocolConformance(
                protocolDir().resolve("client/openrpc.yaml"),
                clientMethods(),
                protocolDir().resolve("client"));
        verifyProtocolConformance(
                protocolDir().resolve("environment/openrpc.yaml"),
                environmentMethods(),
                protocolDir().resolve("environment"));
    }

    @Test
    void validFixturesRoundTripThroughTypedParamsRecords() throws Exception {
        verifyValidFixtures(
                protocolDir().resolve("client/openrpc.yaml"),
                clientMethods(),
                protocolDir().resolve("client"));
        verifyValidFixtures(
                protocolDir().resolve("environment/openrpc.yaml"),
                environmentMethods(),
                protocolDir().resolve("environment"));
    }

    @Test
    void invalidFixturesAreRejectedByTypedParamsRecords() throws Exception {
        verifyInvalidFixtures(protocolDir().resolve("client"));
        verifyInvalidFixtures(protocolDir().resolve("environment"));
    }

    @Test
    void environmentResultRecordsMatchProtocolResultSchemas() throws Exception {
        Map<String, JsonNode> protocolMethods =
                protocolMethodsByName(protocolDir().resolve("environment/openrpc.yaml"));
        List<Class<?>> allRecords = new ArrayList<>();
        allRecords.addAll(Arrays.asList(EnvironmentResponsePayload.class.getPermittedSubclasses()));
        allRecords.addAll(Arrays.asList(EnvironmentConnectorResult.class.getPermittedSubclasses()));

        Set<Class<?>> covered = new HashSet<>();
        Set<String> referencedRefs = new HashSet<>();
        for (Map.Entry<String, JsonNode> entry : protocolMethods.entrySet()) {
            JsonNode result = entry.getValue().path("result");
            if (result.isMissingNode()) {
                continue;
            }
            Class<?> record = environmentResultRecord(entry.getKey());
            assertThat(record)
                    .as("Result schema of %s has no matching Java record", entry.getKey())
                    .isNotNull();
            JsonNode schema = resolveResultSchema(result, protocolDir().resolve("environment"));
            verifyRecordAgainstSchema(record, entry.getKey() + " result", schema, false);
            referencedRefs.add(normalizeRef(result.path("schema").path("$ref").asText()));
            covered.add(record);
        }
        assertThat(covered)
                .as("Every environment result record must be referenced by exactly one protocol result schema")
                .containsExactlyInAnyOrderElementsOf(allRecords);
        assertThat(referencedRefs)
                .as("Every environment result schema file must be referenced by openrpc.yaml")
                .isEqualTo(listSchemaFiles("environment/schemas/results"));
    }

    @Test
    void clientResultRecordsMatchProtocolResultSchemas() throws Exception {
        Path schemasDir = protocolDir().resolve("client/schemas/results");
        assertThat(Files.isDirectory(schemasDir))
                .as("Client result schemas directory must exist")
                .isTrue();

        List<Class<?>> allRecords = clientPayloadRecords();
        Set<String> coveredTypes = new HashSet<>();
        File[] files = listSchemaFilesIn(schemasDir);
        for (File file : files) {
            String wireType = schemaTypeName(file);
            JsonNode schema = YAML_MAPPER.readTree(file);
            Class<?> record = clientResultRecord(ClientPayloadType.fromWire(wireType));
            assertThat(record)
                    .as("Schema %s has no matching Java record", file.getName())
                    .isNotNull();
            assertThat(schema.path("properties").path("type").path("const").asText())
                    .as("Schema %s must pin the type discriminator with const", file.getName())
                    .isEqualTo(wireType);
            if (hasEventComponent(record)) {
                verifyEventPayloadRecord(record, wireType, schema);
            } else {
                verifyRecordAgainstSchema(record, wireType, schema);
            }
            coveredTypes.add(wireType);
        }
        assertThat(coveredTypes)
                .as("Every ClientPayload record must have exactly one protocol result schema "
                        + "(one schema file per closed type discriminator)")
                .hasSize(allRecords.size());
    }

    @Test
    void clientOpenRpcReferencesEveryResultSchema() throws Exception {
        JsonNode root = YAML_MAPPER.readTree(
                protocolDir().resolve("client/openrpc.yaml").toFile());
        Set<String> referenced = new HashSet<>();
        root.path("methods")
                .forEach(method -> collectSchemaRefs(method.path("result").path("schema"), referenced));
        root.path("x-kratis-notifications")
                .forEach(notification -> collectSchemaRefs(notification.path("schema"), referenced));
        assertThat(referenced)
                .as("Every client result schema must be referenced by openrpc.yaml "
                        + "(method result or x-kratis-notifications)")
                .isEqualTo(listSchemaFiles("client/schemas/results"));
    }

    /**
     * Every schema enum must equal the code closed set that owns that wire position. Without this,
     * the shape checks pass while the member lists silently drift.
     */
    @Test
    void everySchemaEnumMatchesItsClosedCodeSet() throws Exception {
        Map<String, Class<?>> owners = schemaOwnerTypes();
        List<Path> schemas = allProtocolSchemas();
        assertThat(schemas).isNotEmpty();
        for (Path schema : schemas) {
            String rel = protocolRelative(schema);
            assertSchemaEnumsMatch(schema, YAML_MAPPER.readTree(schema.toFile()), owners.get(rel));
        }
    }

    /** Proves the enum gate fails when a schema drops a member the code still emits. */
    @Test
    void conformanceCheckerDetectsEnumMemberDrift() throws Exception {
        Path schemaFile = protocolDir().resolve("client/schemas/results/execution_activity.schema.yaml");
        ObjectNode drifted = (ObjectNode) YAML_MAPPER.readTree(schemaFile.toFile());
        var activityTypes = (com.fasterxml.jackson.databind.node.ArrayNode)
                drifted.path("properties").path("activityType").path("enum");
        for (int i = 0; i < activityTypes.size(); i++) {
            if ("PUBLISH".equals(activityTypes.get(i).asText())) {
                activityTypes.remove(i);
                break;
            }
        }
        assertThatThrownBy(() -> assertSchemaEnumsMatch(schemaFile, drifted, ActivityType.class))
                .as("The enum gate must fail when the schema drops a member")
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("ActivityType");
    }

    /** Proves the nested shape gate fails when a detail property has no Java component. */
    @Test
    void conformanceCheckerDetectsNestedPropertyDrift() throws Exception {
        Path schemaFile = protocolDir().resolve("client/schemas/results/execution_activity.schema.yaml");
        ObjectNode drifted = (ObjectNode) YAML_MAPPER.readTree(schemaFile.toFile());
        ((ObjectNode) drifted.path("properties").path("detail").path("properties"))
                .putObject("whateverNotInJava")
                .put("type", "string");
        assertThatThrownBy(() -> verifyRecordAgainstSchema(
                        ClientPayload.ExecutionActivityResult.class, "execution_activity", drifted))
                .as("The nested shape gate must fail when a detail property has no Java component")
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("detail");
    }

    @Test
    void validResultFixturesRoundTripThroughTypedResultRecords() throws Exception {
        Path envValid = protocolDir().resolve("environment/examples/results/valid");
        for (File file : listJsonFiles(envValid)) {
            Class<?> record = environmentResultRecordByFixtureName(fileNameWithoutExtension(file));
            JsonNode result = MAPPER.readTree(file);
            Object parsed = MAPPER.treeToValue(result, record);
            assertThat(jsonDeepEquals(MAPPER.valueToTree(parsed), result))
                    .as(
                            "Environment result fixture %s must round-trip through %s",
                            file.getName(), record.getSimpleName())
                    .isTrue();
        }

        Path clientValid = protocolDir().resolve("client/examples/results/valid");
        Set<String> coveredTypes = new HashSet<>();
        for (File file : listJsonFiles(clientValid)) {
            JsonNode envelope = MAPPER.readTree(file);
            JsonNode result = envelope.has("result") ? envelope.path("result") : envelope;
            String wireType = result.path("type").asText();
            Class<?> record = clientResultRecord(ClientPayloadType.fromWire(wireType));
            coveredTypes.add(wireType);
            JsonNode schema = resultSchema(wireType);
            if (hasEventComponent(record)) {
                assertThat(validateResultAgainstSchema(result, schema))
                        .as("Client result fixture %s must match schema %s", file.getName(), wireType)
                        .isEmpty();
            } else {
                Object parsed = MAPPER.treeToValue(result, record);
                assertThat(jsonDeepEquals(MAPPER.valueToTree(parsed), result))
                        .as(
                                "Client result fixture %s must round-trip through %s",
                                file.getName(), record.getSimpleName())
                        .isTrue();
            }
        }
        assertThat(coveredTypes)
                .as("Every client result type must have at least one valid example fixture")
                .hasSize(ClientPayloadType.values().length);
    }

    @Test
    void invalidResultFixturesAreRejected() throws Exception {
        for (File file : listJsonFiles(protocolDir().resolve("environment/examples/results/invalid"))) {
            Class<?> record = environmentResultRecordByFixtureName(fileNameWithoutExtension(file));
            assertThatThrownBy(() -> MAPPER.treeToValue(MAPPER.readTree(file), record))
                    .as("Invalid environment result fixture %s must be rejected", file.getName())
                    .isInstanceOf(Exception.class);
        }

        for (File file : listJsonFiles(protocolDir().resolve("client/examples/results/invalid"))) {
            JsonNode envelope = MAPPER.readTree(file);
            JsonNode result = envelope.has("result") ? envelope.path("result") : envelope;
            String wireType = result.path("type").asText();
            ClientPayloadType payloadType;
            try {
                payloadType = ClientPayloadType.fromWire(wireType);
            } catch (IllegalArgumentException e) {
                assertThat(e.getMessage())
                        .as("Invalid client result fixture %s with unknown type must be rejected", file.getName())
                        .contains("Unknown client payload type");
                continue;
            }
            Class<?> record = clientResultRecord(payloadType);
            JsonNode schema = resultSchema(wireType);
            if (hasEventComponent(record)) {
                assertThat(validateResultAgainstSchema(result, schema))
                        .as("Invalid client result fixture %s must be rejected by schema %s", file.getName(), wireType)
                        .isNotEmpty();
            } else {
                assertThatThrownBy(() -> MAPPER.treeToValue(result, record))
                        .as(
                                "Invalid client result fixture %s must be rejected by %s",
                                file.getName(), record.getSimpleName())
                        .isInstanceOf(Exception.class);
            }
        }
    }

    @Test
    void envelopeRecordsMatchCommonEnvelopeSchemas() throws Exception {
        Path common = protocolDir().resolve("common");
        assertEnvelope(JsonRpcRequest.class, common.resolve("json-rpc-request.schema.yaml"), Set.of("params", "id"));
        assertEnvelope(
                JsonRpcInboundRequest.class, common.resolve("json-rpc-request.schema.yaml"), Set.of("params", "id"));
        assertEnvelope(
                JsonRpcResponse.class,
                common.resolve("json-rpc-response.schema.yaml"),
                Set.of("result", "error", "id"));
        assertEnvelope(JsonRpcError.class, common.resolve("json-rpc-error.schema.yaml"), Set.of("data"));
    }

    @Test
    void errorCodesMatchProtocolRegistry() throws Exception {
        JsonNode registry =
                MAPPER.readTree(protocolDir().resolve("common/error-codes.json").toFile());
        Map<String, Integer> registered = new HashMap<>();
        registry.path("standard")
                .properties()
                .forEach(e -> registered.put(e.getKey(), e.getValue().asInt()));
        registry.path("kratis")
                .properties()
                .forEach(e -> registered.put(e.getKey(), e.getValue().asInt()));

        Set<String> rangeMarkers = Set.of("SERVER_ERROR_START", "SERVER_ERROR_END");
        for (Field field : JsonRpcErrorCodes.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || rangeMarkers.contains(field.getName())) {
                continue;
            }
            assertThat(registered)
                    .as("Constant %s must be registered in protocol/common/error-codes.json", field.getName())
                    .containsEntry(field.getName(), field.getInt(null));
        }
        assertThat(registered)
                .as("Every protocol error code must have a JsonRpcErrorCodes constant")
                .hasSize(JsonRpcErrorCodes.class.getDeclaredFields().length - rangeMarkers.size());
    }

    @Test
    void errorFactoriesUseRegisteredCodes() throws Exception {
        Set<Integer> registered = new HashSet<>();
        JsonNode registry =
                MAPPER.readTree(protocolDir().resolve("common/error-codes.json").toFile());
        registry.path("standard")
                .properties()
                .forEach(e -> registered.add(e.getValue().asInt()));
        registry.path("kratis")
                .properties()
                .forEach(e -> registered.add(e.getValue().asInt()));

        List<JsonRpcError> errors = List.of(
                JsonRpcError.InternalError(new RuntimeException("boom")),
                JsonRpcError.MethodNotFound("m"),
                JsonRpcError.InvalidParams("p"),
                JsonRpcError.InvalidToken(),
                JsonRpcError.NotAuthenticated(),
                JsonRpcError.NotAuthorised("d"));
        for (JsonRpcError error : errors) {
            assertThat(registered)
                    .as("JsonRpcError factory produced an unregistered code %s (%s)", error.code(), error.message())
                    .contains(error.code());
        }
    }

    private static void assertMethodSetsMatch(Path openrpcFile, List<Class<?>> methods, String description)
            throws Exception {
        List<String> protocolNames = protocolMethodNames(openrpcFile);
        List<String> codeNames =
                methods.stream().map(ProtocolConformanceTest::methodName).toList();
        assertThat(codeNames).as(description).containsExactlyInAnyOrderElementsOf(protocolNames);
    }

    private static void verifyProtocolConformance(Path openrpcFile, List<Class<?>> methods, Path protocolDir)
            throws Exception {
        Map<String, JsonNode> protocolMethods = protocolMethodsByName(openrpcFile);
        for (Class<?> payload : methods) {
            String method = methodName(payload);
            JsonNode protocolMethod = protocolMethods.get(method);
            assertThat(protocolMethod)
                    .as("Method %s must be defined in %s", method, openrpcFile)
                    .isNotNull();

            assertThat(expectedKind(payload))
                    .as("Message kind of %s in %s", method, openrpcFile)
                    .isEqualTo(MessageKind.fromWire(
                            protocolMethod.path("x-kratis-message-kind").asText()));
            assertThat(expectedDirection(payload))
                    .as("Direction of %s in %s", method, openrpcFile)
                    .isEqualTo(Direction.fromWire(
                            protocolMethod.path("x-kratis-direction").asText()));

            JsonNode params = protocolMethod.path("params");
            if (hasNoParams(payload)) {
                assertThat(params)
                        .as("Method %s declares no params in %s", method, openrpcFile)
                        .isEmpty();
                continue;
            }
            verifyRecordAgainstSchema(payload, method, resolveParamsSchema(params, protocolDir), false);
        }
    }

    private static MessageKind expectedKind(Class<?> payload) {
        if (EnvironmentRpcPayload.InboundNotificationPayload.class.isAssignableFrom(payload)
                || EnvironmentRpcPayload.OutboundNotificationPayload.class.isAssignableFrom(payload)) {
            return MessageKind.NOTIFICATION;
        }
        return MessageKind.REQUEST;
    }

    private static Direction expectedDirection(Class<?> payload) {
        if (ClientRpcPayload.class.isAssignableFrom(payload)) {
            return Direction.WEB_TO_CONTROL_PLANE;
        }
        if (EnvironmentRpcPayload.OutboundRequestPayload.class.isAssignableFrom(payload)
                || EnvironmentRpcPayload.OutboundNotificationPayload.class.isAssignableFrom(payload)) {
            return Direction.CONTROL_PLANE_TO_CONNECTOR;
        }
        return Direction.CONNECTOR_TO_CONTROL_PLANE;
    }

    private static JsonNode resolveParamsSchema(JsonNode params, Path protocolDir) throws IOException {
        assertThat(params)
                .as("Methods with parameters must declare a params schema")
                .isNotEmpty();
        String ref = params.get(0).path("schema").path("$ref").asText();
        Path schemaFile = protocolDir.resolve(ref).normalize();
        assertThat(Files.isRegularFile(schemaFile))
                .as("Params schema %s must exist", schemaFile)
                .isTrue();
        return YAML_MAPPER.readTree(schemaFile.toFile());
    }

    private static JsonNode resolveResultSchema(JsonNode result, Path protocolDir) throws IOException {
        String ref = result.path("schema").path("$ref").asText();
        Path schemaFile = protocolDir.resolve(ref).normalize();
        assertThat(Files.isRegularFile(schemaFile))
                .as("Result schema %s must exist", schemaFile)
                .isTrue();
        return YAML_MAPPER.readTree(schemaFile.toFile());
    }

    private static JsonNode resultSchema(String wireType) throws IOException {
        return YAML_MAPPER.readTree(protocolDir()
                .resolve("client/schemas/results/" + wireType + ".schema.yaml")
                .toFile());
    }

    /**
     * Required-field and closed-shape enforcement works through the records' compact
     * constructors: Jackson nulls missing components, so {@code requireNonNull} is what rejects
     * them. Those checks only run at the root: the nested walk proves name and enum parity, while
     * collection components such as {@code List} legitimately default to empty instead of throwing.
     */
    private static void verifyRecordAgainstSchema(Class<?> payload, String label, JsonNode schema) {
        verifyRecordAgainstSchema(payload, label, schema, true);
    }

    private static void verifyRecordAgainstSchema(
            Class<?> payload, String label, JsonNode schema, boolean recurseNested) {
        verifyRecordAgainstSchema(payload, label, schema, new HashSet<>(), recurseNested, true);
    }

    private static void verifyRecordAgainstSchema(
            Class<?> payload,
            String label,
            JsonNode schema,
            Set<String> visitedNested,
            boolean recurseNested,
            boolean root) {
        assertThat(payload.isRecord())
                .as("Payload of %s must be a Java record", label)
                .isTrue();

        Set<String> schemaProperties = propertyNames(schema);
        Set<String> recordProperties = recordJsonNames(payload);
        assertThat(recordProperties)
                .as("Record components of %s must exactly match its JSON Schema properties", label)
                .isEqualTo(schemaProperties);

        ObjectNode sample = buildSample(schema);
        assertThatCode(() -> MAPPER.treeToValue(sample, payload))
                .as("A payload object containing every property of %s must deserialize", label)
                .doesNotThrowAnyException();

        if (root) {
            for (String property : requiredNames(schema)) {
                RecordComponent component = componentNamed(payload, property);
                if (component == null || component.getType().isPrimitive()) {
                    continue;
                }
                ObjectNode missing = sample.deepCopy();
                missing.remove(property);
                assertThatThrownBy(() -> MAPPER.treeToValue(missing, payload))
                        .as("Required property %s of %s must be enforced", property, label)
                        .isInstanceOf(Exception.class);
            }
        }

        schema.path("properties").properties().forEach(entry -> {
            JsonNode enumValues = entry.getValue().path("enum");
            if (enumValues.isArray() && !enumValues.isEmpty()) {
                ObjectNode invalid = sample.deepCopy();
                invalid.put(entry.getKey(), "not-a-valid-enum-value");
                assertThatThrownBy(() -> MAPPER.treeToValue(invalid, payload))
                        .as("Enum on %s.%s must be enforced", label, entry.getKey())
                        .isInstanceOf(Exception.class);
            }
        });

        if (root && !schema.path("additionalProperties").asBoolean(true)) {
            ObjectNode extra = sample.deepCopy();
            extra.put("unexpectedExtraProperty", "boom");
            assertThatThrownBy(() -> MAPPER.treeToValue(extra, payload))
                    .as("Unknown properties for %s must be rejected", label)
                    .isInstanceOf(Exception.class);
        }

        if (!recurseNested || !visitedNested.add(payload.getName() + "#" + System.identityHashCode(schema))) {
            return;
        }
        schema.path("properties").properties().forEach(entry -> {
            JsonNode subSchema = entry.getValue();
            if (!subSchema.path("properties").isObject()
                    || subSchema.path("properties").isEmpty()) {
                return;
            }
            Class<?> nested = rawClass(elementOrComponent(componentType(payload, entry.getKey()), subSchema));
            if (nested == null || !nested.isRecord()) {
                return;
            }
            verifyRecordAgainstSchema(
                    nested, label + "." + entry.getKey(), subSchema, visitedNested, recurseNested, false);
        });
    }

    /** Resolve the element type of `items` schemas when the component itself is a collection. */
    private static Type elementOrComponent(Type component, JsonNode subSchema) {
        if ("array".equals(subSchema.path("type").asText())) {
            return elementType(component);
        }
        return component;
    }

    private static void verifyEventPayloadRecord(Class<?> record, String wireType, JsonNode schema) {
        Set<String> schemaProperties = propertyNames(schema);
        Set<String> recordProperties = recordJsonNames(record);
        assertThat(recordProperties)
                .as("Record components of %s must exactly match its JSON Schema properties", wireType)
                .isEqualTo(schemaProperties);

        JsonNode anyOf = schema.path("properties").path("event").path("anyOf");
        assertThat(anyOf.isArray() && !anyOf.isEmpty())
                .as("Schema %s must describe the event variants with anyOf", wireType)
                .isTrue();

        RecordComponent eventComponent = componentNamed(record, "event");
        assertThat(eventComponent)
                .as("Payload %s must declare an event component", wireType)
                .isNotNull();
        List<Class<?>> variants = Arrays.asList(eventComponent.getType().getPermittedSubclasses());
        List<JsonNode> branches = new ArrayList<>();
        anyOf.forEach(child -> branches.add(resolveDef(schema, child)));

        for (Class<?> variant : variants) {
            Set<String> variantProps = recordJsonNames(variant);
            assertThat(branches.stream().anyMatch(branch -> variantProps.equals(propertyNames(branch))))
                    .as(
                            "Sealed event variant %s of %s must match a schema anyOf branch",
                            variant.getSimpleName(), wireType)
                    .isTrue();
        }
        for (JsonNode branch : branches) {
            assertThat(variants.stream()
                            .anyMatch(variant -> recordJsonNames(variant).equals(propertyNames(branch))))
                    .as("Schema anyOf branch of %s must match a sealed event variant", wireType)
                    .isTrue();
        }
    }

    private static List<String> validateResultAgainstSchema(JsonNode payload, JsonNode schema) {
        List<String> violations = new ArrayList<>();
        Set<String> schemaProperties = propertyNames(schema);
        payload.fieldNames().forEachRemaining(name -> {
            if (!schemaProperties.contains(name)) {
                violations.add("unknown field: " + name);
            }
        });
        for (String required : requiredNames(schema)) {
            if (!payload.has(required) || payload.path(required).isNull()) {
                violations.add("missing required field: " + required);
            }
        }
        schema.path("properties").properties().forEach(entry -> {
            JsonNode value = payload.get(entry.getKey());
            if (value == null) {
                return;
            }
            JsonNode constValue = entry.getValue().path("const");
            if (!constValue.isMissingNode() && !value.equals(constValue)) {
                violations.add("const mismatch on " + entry.getKey() + ": " + value);
            }
            JsonNode enumValues = entry.getValue().path("enum");
            if (enumValues.isArray() && !enumValues.isEmpty() && !containsNode(enumValues, value)) {
                violations.add("invalid enum value for " + entry.getKey() + ": " + value);
            }
        });
        return violations;
    }

    private static boolean containsNode(JsonNode array, JsonNode value) {
        for (JsonNode element : array) {
            if (element.equals(value)) {
                return true;
            }
        }
        return false;
    }

    private static ObjectNode buildSample(JsonNode schema) {
        ObjectNode sample = MAPPER.createObjectNode();
        schema.path("properties").properties().forEach(p -> sample.set(p.getKey(), sampleValue(p.getValue())));
        return sample;
    }

    private static JsonNode sampleValue(JsonNode propertySchema) {
        JsonNode constValue = propertySchema.path("const");
        if (!constValue.isMissingNode()) {
            return constValue;
        }
        JsonNode enumValues = propertySchema.path("enum");
        if (enumValues.isArray() && !enumValues.isEmpty()) {
            return enumValues.get(0);
        }
        if ("uuid".equals(propertySchema.path("format").asText())) {
            return TextNode.valueOf("00000000-0000-0000-0000-000000000000");
        }
        if ("date-time".equals(propertySchema.path("format").asText())) {
            return TextNode.valueOf("2026-01-01T00:00:00Z");
        }
        return switch (propertySchema.path("type").asText()) {
            case "string" -> TextNode.valueOf("sample-value");
            case "integer" -> IntNode.valueOf(1);
            case "number" -> DoubleNode.valueOf(1.5);
            case "boolean" -> BooleanNode.TRUE;
            case "array" -> MAPPER.createArrayNode();
            case "object" -> {
                if (propertySchema.has("properties")) {
                    yield buildSample(propertySchema);
                }
                yield MAPPER.createObjectNode();
            }
            default -> NullNode.getInstance();
        };
    }

    /**
     * Resolve an in-document {@code $defs} reference against the owning schema, so named event
     * shapes can be shared instead of inlined.
     */
    private static JsonNode resolveDef(JsonNode root, JsonNode node) {
        String ref = node.path("$ref").asText("");
        if (ref.isEmpty()) {
            return node;
        }
        String[] parts = ref.split("/");
        if (parts.length != 3 || !"#".equals(parts[0]) || !"$defs".equals(parts[1]) || parts[2].isEmpty()) {
            throw new IllegalStateException("Unsupported in-document $ref " + ref);
        }
        JsonNode resolved = root.path("$defs").path(parts[2]);
        assertThat(resolved.isMissingNode())
                .as("Schema $ref %s must resolve", ref)
                .isFalse();
        return resolved;
    }

    private static Set<String> propertyNames(JsonNode schema) {
        Set<String> names = new LinkedHashSet<>();
        schema.path("properties").properties().forEach(p -> names.add(p.getKey()));
        return names;
    }

    private static List<String> requiredNames(JsonNode schema) {
        List<String> required = new ArrayList<>();
        schema.path("required").forEach(r -> required.add(r.asText()));
        return required;
    }

    private static Set<String> recordJsonNames(Class<?> recordClass) {
        Set<String> names = new LinkedHashSet<>();
        for (RecordComponent component : recordClass.getRecordComponents()) {
            JsonProperty property = component.getAnnotation(JsonProperty.class);
            names.add(property != null ? property.value() : component.getName());
        }
        return names;
    }

    private static RecordComponent componentNamed(Class<?> recordClass, String name) {
        for (RecordComponent component : recordClass.getRecordComponents()) {
            if (component.getName().equals(name)) {
                return component;
            }
        }
        return null;
    }

    private static boolean hasEventComponent(Class<?> record) {
        RecordComponent event = componentNamed(record, "event");
        return event != null && event.getType().isSealed();
    }

    private static void verifyValidFixtures(Path openrpcFile, List<Class<?>> methods, Path protocolDir)
            throws Exception {
        Map<String, Class<?>> byName = methodsByName(methods);
        Set<String> covered = new HashSet<>();
        File[] files = listJsonFiles(protocolDir.resolve("examples/valid"));
        for (File file : files) {
            JsonRpcInboundRequest request = MAPPER.readValue(file, JsonRpcInboundRequest.class);
            Class<?> payload = byName.get(request.method());
            assertThat(payload)
                    .as("Valid fixture %s uses a method outside the closed collection", file.getName())
                    .isNotNull();
            covered.add(request.method());

            if (hasNoParams(payload)) {
                assertThat(request.params())
                        .as("Fixture %s for a parameter-less method must omit params", file.getName())
                        .isNull();
                continue;
            }
            Object params = MAPPER.treeToValue(request.params(), payload);
            JsonNode roundTripped = MAPPER.valueToTree(params);
            assertThat(jsonDeepEquals(roundTripped, request.params()))
                    .as("Fixture %s params must round-trip through %s", file.getName(), payload.getSimpleName())
                    .isTrue();
        }
        Set<String> protocolNames = new HashSet<>(protocolMethodNames(openrpcFile));
        assertThat(covered)
                .as("Every method in %s must have at least one valid example fixture", openrpcFile)
                .isEqualTo(protocolNames);
    }

    private static void verifyInvalidFixtures(Path protocolDir) throws Exception {
        File[] files = listJsonFiles(protocolDir.resolve("examples/invalid"));
        for (File file : files) {
            JsonRpcInboundRequest request = MAPPER.readValue(file, JsonRpcInboundRequest.class);
            Class<?> payload = findByMethodName(request.method());
            assertThat(payload)
                    .as("Invalid fixture %s uses a method outside the closed collection", file.getName())
                    .isNotNull();
            if (hasNoParams(payload)) {
                continue;
            }
            if ("env.hitl_activity".equals(request.method())) {
                // env.hitl_activity requires options when kind=approval, enforced by EnvironmentHitlActivityRpcHandler
                // so an activity warning can be persisted for the execution before returning -32602.
                continue;
            }
            assertThatThrownBy(() -> MAPPER.treeToValue(request.params(), payload))
                    .as("Invalid fixture %s must be rejected by %s", file.getName(), payload.getSimpleName())
                    .isInstanceOf(Exception.class);
        }
    }

    private static void assertEnvelope(Class<?> record, Path schemaFile, Set<String> omittable) throws IOException {
        JsonNode schema = YAML_MAPPER.readTree(schemaFile.toFile());
        Set<String> schemaProperties = propertyNames(schema);
        Set<String> recordProperties = recordJsonNames(record);
        assertThat(recordProperties)
                .as("Components of %s must exactly match %s properties", record.getSimpleName(), schemaFile)
                .isEqualTo(schemaProperties);

        Set<String> alwaysPresent = new LinkedHashSet<>(recordProperties);
        alwaysPresent.removeAll(omittable);
        assertThat(new HashSet<>(requiredNames(schema)))
                .as("Required of %s must be the always-serialized components", record.getSimpleName())
                .isEqualTo(alwaysPresent);
    }

    private static void collectSchemaRefs(JsonNode schema, Set<String> refs) {
        if (schema == null || schema.isMissingNode()) {
            return;
        }
        String ref = schema.path("$ref").asText("");
        if (!ref.isEmpty()) {
            refs.add(normalizeRef(ref));
        }
        schema.path("oneOf").forEach(child -> collectSchemaRefs(child, refs));
        schema.path("anyOf").forEach(child -> collectSchemaRefs(child, refs));
    }

    private static String normalizeRef(String ref) {
        Path normalized = Paths.get(ref.replaceFirst("^\\./", ""));
        Path fileName = normalized.getFileName();
        return fileName != null ? fileName.toString() : normalized.toString();
    }

    private static Set<String> listSchemaFiles(String relativeDir) {
        Set<String> names = new LinkedHashSet<>();
        for (File file : listSchemaFilesIn(protocolDir().resolve(relativeDir))) {
            names.add(file.getName());
        }
        return names;
    }

    private static File[] listSchemaFilesIn(Path dir) {
        assertThat(Files.isDirectory(dir))
                .as("Schema directory %s must exist", dir)
                .isTrue();
        File[] files = dir.toFile().listFiles((d, name) -> name.endsWith(".schema.yaml"));
        assertThat(files).isNotNull();
        return files;
    }

    private static File[] listJsonFiles(Path dir) {
        assertThat(Files.isDirectory(dir))
                .as("Examples directory %s must exist", dir)
                .isTrue();
        File[] files = dir.toFile().listFiles((d, name) -> name.endsWith(".json"));
        assertThat(files).isNotNull();
        return files;
    }

    private static Map<String, JsonNode> protocolMethodsByName(Path openrpcFile) throws IOException {
        JsonNode root = YAML_MAPPER.readTree(openrpcFile.toFile());
        Map<String, JsonNode> methods = new TreeMap<>();
        root.path("methods").forEach(m -> methods.put(m.path("name").asText(), m));
        return methods;
    }

    private static List<String> protocolMethodNames(Path openrpcFile) throws IOException {
        return new ArrayList<>(protocolMethodsByName(openrpcFile).keySet());
    }

    private static List<Class<?>> clientMethods() {
        return Arrays.asList(ClientRpcPayload.class.getPermittedSubclasses());
    }

    private static List<Class<?>> environmentMethods() {
        List<Class<?>> result = new ArrayList<>();
        for (Class<?> sub : EnvironmentRpcPayload.class.getPermittedSubclasses()) {
            result.addAll(Arrays.asList(sub.getPermittedSubclasses()));
        }
        return result;
    }

    private static Map<String, Class<?>> methodsByName(List<Class<?>> methods) {
        return methods.stream()
                .collect(Collectors.toMap(ProtocolConformanceTest::methodName, m -> m, (a, b) -> a, HashMap::new));
    }

    private static Class<?> findByMethodName(String methodName) {
        for (Class<?> payload : clientMethods()) {
            if (methodName(payload).equals(methodName)) {
                return payload;
            }
        }
        for (Class<?> payload : environmentMethods()) {
            if (methodName(payload).equals(methodName)) {
                return payload;
            }
        }
        return null;
    }

    private static String methodName(Class<?> payload) {
        try {
            return (String) payload.getDeclaredField("METHOD").get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "Payload record " + payload.getName() + " must declare a static METHOD constant", e);
        }
    }

    private static boolean hasNoParams(Class<?> payload) {
        return payload.getRecordComponents().length == 0;
    }

    private static String fileNameWithoutExtension(File file) {
        String name = file.getName();
        return name.substring(0, name.length() - ".json".length());
    }

    private static String schemaTypeName(File file) {
        String name = file.getName();
        return name.substring(0, name.length() - ".schema.yaml".length());
    }

    private static List<Class<?>> clientPayloadRecords() {
        return Arrays.stream(ClientPayload.class.getPermittedSubclasses())
                .filter(Class::isRecord)
                .toList();
    }

    private static Class<?> environmentResultRecord(String method) {
        return switch (method) {
            case "env.register" -> EnvironmentResponsePayload.EnvironmentRegisterResult.class;
            case "env.heartbeat" -> EnvironmentResponsePayload.EnvironmentHeartbeatResult.class;
            case "env.diff_manifest" -> EnvironmentResponsePayload.DiffManifestResult.class;
            case "env.diff_sections" -> EnvironmentResponsePayload.DiffSectionsResult.class;
            case "env.hitl_activity" -> EnvironmentResponsePayload.HitlActivityResult.class;
            case "env.git_token" -> EnvironmentResponsePayload.GitTokenResult.class;
            case "env.exec" -> EnvironmentConnectorResult.Exec.class;
            case "env.launch_acp_agent" -> EnvironmentConnectorResult.LaunchAcpAgent.class;
            case "env.acp_prompt" -> EnvironmentConnectorResult.AcpPrompt.class;
            case "env.steer" -> EnvironmentConnectorResult.Steer.class;
            case "env.apply_skills" -> EnvironmentConnectorResult.ApplySkills.class;
            case "env.cancel_agent" -> EnvironmentConnectorResult.CancelAgent.class;
            case "env.registerGitAuth" -> EnvironmentConnectorResult.RegisterGitAuth.class;
            case "env.registerGitIdentity" -> EnvironmentConnectorResult.RegisterGitIdentity.class;
            case "env.read_file_slice" -> EnvironmentConnectorResult.ReadFileSlice.class;
            case "env.get_logs" -> EnvironmentConnectorResult.GetLogs.class;
            case "env.git_push" -> EnvironmentConnectorResult.GitPush.class;
            case "env.git_set_remote" -> EnvironmentConnectorResult.GitSetRemote.class;
            case "env.git_observe_publish" -> EnvironmentConnectorResult.GitObservePublish.class;
            case "env.git_rebase" -> EnvironmentConnectorResult.GitRebase.class;
            case "env.preview" -> EnvironmentResponsePayload.PreviewResult.class;
            case "env.attachment" -> EnvironmentResponsePayload.AttachmentResult.class;
            case "env.pr_activity" -> EnvironmentResponsePayload.PrActivityResult.class;
            case "env.pr_activity_item" -> EnvironmentResponsePayload.PrActivityItemResult.class;
            case "env.read_file_bytes" -> EnvironmentConnectorResult.ReadFileBytes.class;
            case "env.team_skill_list" -> EnvironmentResponsePayload.TeamSkillListResult.class;
            case "env.team_skill_show" -> EnvironmentResponsePayload.TeamSkillShowResult.class;
            default -> null;
        };
    }

    private static Class<?> environmentResultRecordByFixtureName(String name) {
        return switch (name) {
            case "register" -> EnvironmentResponsePayload.EnvironmentRegisterResult.class;
            case "heartbeat" -> EnvironmentResponsePayload.EnvironmentHeartbeatResult.class;
            case "diff_manifest" -> EnvironmentResponsePayload.DiffManifestResult.class;
            case "diff_sections" -> EnvironmentResponsePayload.DiffSectionsResult.class;
            case "hitl_activity" -> EnvironmentResponsePayload.HitlActivityResult.class;
            case "git_token" -> EnvironmentResponsePayload.GitTokenResult.class;
            case "exec" -> EnvironmentConnectorResult.Exec.class;
            case "launch_acp_agent" -> EnvironmentConnectorResult.LaunchAcpAgent.class;
            case "acp_prompt" -> EnvironmentConnectorResult.AcpPrompt.class;
            case "steer" -> EnvironmentConnectorResult.Steer.class;
            case "apply_skills" -> EnvironmentConnectorResult.ApplySkills.class;
            case "cancel_agent" -> EnvironmentConnectorResult.CancelAgent.class;
            case "register_git_auth" -> EnvironmentConnectorResult.RegisterGitAuth.class;
            case "register_git_identity" -> EnvironmentConnectorResult.RegisterGitIdentity.class;
            case "read_file_slice" -> EnvironmentConnectorResult.ReadFileSlice.class;
            case "get_logs" -> EnvironmentConnectorResult.GetLogs.class;
            case "git_push" -> EnvironmentConnectorResult.GitPush.class;
            case "git_set_remote" -> EnvironmentConnectorResult.GitSetRemote.class;
            case "git_observe_publish" -> EnvironmentConnectorResult.GitObservePublish.class;
            case "git_rebase" -> EnvironmentConnectorResult.GitRebase.class;
            case "preview" -> EnvironmentResponsePayload.PreviewResult.class;
            case "attachment" -> EnvironmentResponsePayload.AttachmentResult.class;
            case "pr_activity" -> EnvironmentResponsePayload.PrActivityResult.class;
            case "pr_activity_item" -> EnvironmentResponsePayload.PrActivityItemResult.class;
            case "read_file_bytes" -> EnvironmentConnectorResult.ReadFileBytes.class;
            case "team_skill_list" -> EnvironmentResponsePayload.TeamSkillListResult.class;
            case "team_skill_show" -> EnvironmentResponsePayload.TeamSkillShowResult.class;
            default -> throw new AssertionError("Unexpected environment result fixture: " + name);
        };
    }

    private static Class<? extends ClientPayload> clientResultRecord(ClientPayloadType type) {
        return switch (type) {
            case AUTH -> ClientPayload.AuthResult.class;
            case PING -> ClientPayload.PingResult.class;
            case SUBSCRIPTION -> ClientPayload.SubscriptionResult.class;
            case CHAT_SUBSCRIPTION -> ClientPayload.ChatSubscriptionResult.class;
            case MESSAGE -> ClientPayload.MessageResult.class;
            case MESSAGE_CHUNK -> ClientPayload.MessageChunkResult.class;
            case TELEMETRY -> ClientPayload.TelemetryResult.class;
            case COMPLETE -> ClientPayload.CompleteResult.class;
            case CHAT_ERROR -> ClientPayload.ChatErrorResult.class;
            case MESSAGE_RETRACT -> ClientPayload.MessageRetractResult.class;
            case CANVAS -> ClientPayload.CanvasResult.class;
            case INGESTION -> ClientPayload.IngestionResult.class;
            case TEAM_ENTITY_CHANGED -> ClientPayload.TeamEntityChangedResult.class;
            case USER_ENTITY_CHANGED -> ClientPayload.UserEntityChangedResult.class;
            case EXECUTION_OUTPUT -> ClientPayload.ExecutionOutputResult.class;
            case EXECUTION_STATUS_CHANGED -> ClientPayload.ExecutionStatusChangedResult.class;
            case CHAT_USAGE_CHANGED -> ClientPayload.ChatUsageChangedResult.class;
            case EXECUTION_ACTIVITY -> ClientPayload.ExecutionActivityResult.class;
            case EXECUTION_SUBSCRIPTION -> ClientPayload.ExecutionSubscriptionResult.class;
            case EXECUTION_ACP_INITIALIZED -> ClientPayload.ExecutionAcpInitializedResult.class;
            case EXECUTION_DIFF_CHANGED -> ClientPayload.ExecutionDiffChangedResult.class;
            case EXECUTION_LOGS -> ClientPayload.ExecutionLogsResult.class;
            case PLANNING_STATUS -> ClientPayload.PlanningStatusResult.class;
        };
    }

    private interface EnumVisitor {
        void visit(String pointer, List<String> members, Type resolvedType);
    }

    private static List<Path> allProtocolSchemas() throws IOException {
        try (Stream<Path> stream = Files.walk(protocolDir())) {
            return stream.filter(ProtocolConformanceTest::isSchemaYaml).sorted().toList();
        }
    }

    private static boolean isSchemaYaml(Path path) {
        Path fileName = path.getFileName();
        return Files.isRegularFile(path)
                && fileName != null
                && fileName.toString().endsWith(".schema.yaml");
    }

    private static String protocolRelative(Path path) {
        return protocolDir().relativize(path).toString().replace('\\', '/');
    }

    /** Map each schema file to the payload record that owns its root shape. */
    private static Map<String, Class<?>> schemaOwnerTypes() throws IOException {
        Map<String, Class<?>> owners = new HashMap<>();
        for (File file : listSchemaFilesIn(protocolDir().resolve("client/schemas/results"))) {
            String wire = schemaTypeName(file);
            owners.put(protocolRelative(file.toPath()), clientResultRecord(ClientPayloadType.fromWire(wire)));
        }
        collectSchemaOwners(
                protocolDir().resolve("client/openrpc.yaml"), methodsByName(clientMethods()), owners, false);
        collectSchemaOwners(
                protocolDir().resolve("environment/openrpc.yaml"), methodsByName(environmentMethods()), owners, true);
        return owners;
    }

    private static void collectSchemaOwners(
            Path openrpc, Map<String, Class<?>> payloadsByMethod, Map<String, Class<?>> owners, boolean environment)
            throws IOException {
        Path base = openrpc.getParent();
        JsonNode root = YAML_MAPPER.readTree(openrpc.toFile());
        for (JsonNode method : root.path("methods")) {
            String name = method.path("name").asText();
            Class<?> payload = payloadsByMethod.get(name);
            JsonNode params = method.path("params");
            if (payload != null && params.isArray() && !params.isEmpty()) {
                String ref = params.get(0).path("schema").path("$ref").asText("");
                if (!ref.isEmpty()) {
                    owners.put(protocolRelative(base.resolve(ref).normalize()), payload);
                }
            }
            if (!environment) {
                continue;
            }
            String resultRef = method.path("result").path("schema").path("$ref").asText("");
            if (!resultRef.isEmpty()) {
                owners.put(protocolRelative(base.resolve(resultRef).normalize()), environmentResultRecord(name));
            }
        }
        JsonNode notifications = root.path("x-kratis-notifications");
        if (notifications.isArray()) {
            for (JsonNode notification : notifications) {
                String ref = notification.path("schema").path("$ref").asText("");
                if (ref.endsWith(".schema.yaml")) {
                    String wire = ref.substring(ref.lastIndexOf('/') + 1, ref.length() - ".schema.yaml".length());
                    owners.put(
                            protocolRelative(base.resolve(ref).normalize()),
                            clientResultRecord(ClientPayloadType.fromWire(wire)));
                }
            }
        }
    }

    private static void assertSchemaEnumsMatch(Path schemaFile, JsonNode root, Class<?> owner) {
        String schema = protocolRelative(schemaFile);
        walkSchema(schemaFile, root, root, "", owner, new HashSet<>(), (pointer, members, resolvedType) -> {
            List<String> actual = members.stream().filter(Objects::nonNull).toList();
            // A one-member enum pins a literal discriminator; the shared payload-type enum owns it.
            if (actual.size() <= 1) {
                return;
            }
            Class<?> enumType = SCHEMA_ENUM_OWNERS.get(schema + "#" + pointer);
            if (enumType == null) {
                Class<?> resolved = rawClass(resolvedType);
                if (resolved != null && resolved.isEnum()) {
                    enumType = resolved;
                }
            }
            assertThat(enumType)
                    .as("Schema %s at %s declares a closed set with no owning code enum", schema, pointer)
                    .isNotNull();
            assertThat(actual)
                    .as("Schema %s at %s must list exactly the %s values", schema, pointer, enumType.getSimpleName())
                    .containsExactlyInAnyOrder(wireValuesOf(enumType));
        });
    }

    private static void walkSchema(
            Path schemaFile,
            JsonNode root,
            JsonNode node,
            String pointer,
            Type type,
            Set<String> seenRefs,
            EnumVisitor visitor) {
        if (node == null || !node.isObject()) {
            return;
        }
        String ref = node.path("$ref").asText("");
        if (!ref.isEmpty()) {
            if (ref.startsWith("#/$defs/")) {
                String defName = ref.substring("#/$defs/".length());
                String visitKey = pointer + "->" + defName;
                if (!seenRefs.add(visitKey)) {
                    return;
                }
                JsonNode resolved = root.path("$defs").path(defName);
                if (resolved.isMissingNode()) {
                    throw new IllegalStateException("Schema $ref " + ref + " must resolve");
                }
                walkSchema(schemaFile, root, resolved, pointer, defType(type, defName), seenRefs, visitor);
                return;
            }
            String visitKey = pointer + "->" + ref;
            if (!seenRefs.add(visitKey)) {
                return;
            }
            Path parent = schemaFile.getParent();
            if (parent == null) {
                throw new IllegalStateException("Schema " + schemaFile + " has no parent directory for $ref " + ref);
            }
            Path referenced = parent.resolve(ref).normalize();
            try {
                JsonNode resolved = YAML_MAPPER.readTree(referenced.toFile());
                walkSchema(referenced, resolved, resolved, pointer, type, seenRefs, visitor);
            } catch (IOException e) {
                throw new IllegalStateException("Schema $ref " + ref + " in " + schemaFile + " must resolve", e);
            }
            return;
        }

        List<String> members = new ArrayList<>();
        node.path("enum").forEach(member -> members.add(member.isNull() ? null : member.asText()));
        if (!members.isEmpty()) {
            visitor.visit(pointer, members, type);
        }

        Iterator<Map.Entry<String, JsonNode>> properties =
                node.path("properties").fields();
        while (properties.hasNext()) {
            Map.Entry<String, JsonNode> entry = properties.next();
            walkSchema(
                    schemaFile,
                    root,
                    entry.getValue(),
                    pointer + "/properties/" + entry.getKey(),
                    componentType(type, entry.getKey()),
                    seenRefs,
                    visitor);
        }

        JsonNode items = node.path("items");
        if (items.isObject()) {
            walkSchema(schemaFile, root, items, pointer + "/items", elementType(type), seenRefs, visitor);
        }
        JsonNode additional = node.path("additionalProperties");
        if (additional.isObject()) {
            walkSchema(
                    schemaFile,
                    root,
                    additional,
                    pointer + "/additionalProperties",
                    mapValueType(type),
                    seenRefs,
                    visitor);
        }
        for (String keyword : List.of("anyOf", "oneOf", "allOf")) {
            JsonNode branches = node.path(keyword);
            if (!branches.isArray()) {
                continue;
            }
            for (int i = 0; i < branches.size(); i++) {
                walkSchema(
                        schemaFile, root, branches.get(i), pointer + "/" + keyword + "/" + i, type, seenRefs, visitor);
            }
        }
        for (String keyword : List.of("if", "then", "else")) {
            JsonNode branch = node.path(keyword);
            if (branch.isObject()) {
                walkSchema(schemaFile, root, branch, pointer + "/" + keyword, type, seenRefs, visitor);
            }
        }
    }

    private static Type componentType(Type type, String jsonName) {
        Class<?> raw = rawClass(type);
        if (raw == null || !raw.isRecord()) {
            return null;
        }
        for (RecordComponent component : raw.getRecordComponents()) {
            if (recordJsonName(component).equals(jsonName)) {
                return component.getGenericType();
            }
        }
        return null;
    }

    private static String recordJsonName(RecordComponent component) {
        JsonProperty property = component.getAnnotation(JsonProperty.class);
        return property != null ? property.value() : component.getName();
    }

    private static Type elementType(Type type) {
        if (type instanceof ParameterizedType parameterized && parameterized.getRawType() == List.class) {
            return parameterized.getActualTypeArguments()[0];
        }
        Class<?> raw = rawClass(type);
        if (raw != null && raw.isArray()) {
            return raw.getComponentType();
        }
        return null;
    }

    private static Type mapValueType(Type type) {
        if (type instanceof ParameterizedType parameterized && parameterized.getRawType() == Map.class) {
            return parameterized.getActualTypeArguments()[1];
        }
        return null;
    }

    private static Class<?> rawClass(Type type) {
        if (type instanceof Class<?> clazz) {
            return clazz;
        }
        if (type instanceof ParameterizedType parameterized && parameterized.getRawType() instanceof Class<?> clazz) {
            return clazz;
        }
        return null;
    }

    /** Match an anyOf/oneOf {@code $defs} branch to a sealed variant. */
    private static Type defType(Type type, String defName) {
        Class<?> raw = rawClass(type);
        if (raw == null || !raw.isInterface()) {
            return null;
        }
        Class<?>[] permitted = raw.getPermittedSubclasses();
        if (permitted == null) {
            return null;
        }
        for (Class<?> variant : permitted) {
            if (variant.getSimpleName().equals(defName)) {
                return variant;
            }
        }
        return permitted.length == 1 ? permitted[0] : null;
    }

    private static String[] wireValuesOf(Class<?> enumType) {
        return Arrays.stream(enumType.getEnumConstants())
                .map(ProtocolConformanceTest::wireValueOf)
                .toArray(String[]::new);
    }

    private static String wireValueOf(Object constant) {
        Class<?> type = constant.getClass();
        for (Method method : type.getDeclaredMethods()) {
            if (method.isAnnotationPresent(JsonValue.class) && method.getParameterCount() == 0) {
                try {
                    method.setAccessible(true);
                    return String.valueOf(method.invoke(constant));
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("Cannot read @JsonValue of " + type.getName(), e);
                }
            }
        }
        if (constant instanceof Enum<?> enumConstant) {
            try {
                Field field = type.getDeclaredField(enumConstant.name());
                JsonProperty property = field.getAnnotation(JsonProperty.class);
                if (property != null && !property.value().isEmpty()) {
                    return property.value();
                }
            } catch (NoSuchFieldException ignored) {
                // Fall through to the constant name.
            }
            return enumConstant.name();
        }
        return String.valueOf(constant);
    }

    private static boolean jsonDeepEquals(JsonNode left, JsonNode right) {
        if (left == null || right == null) {
            return left == right;
        }
        if (left.isNumber() && right.isNumber()) {
            return left.decimalValue().equals(right.decimalValue());
        }
        if (left.isObject() && right.isObject()) {
            if (left.size() != right.size()) {
                return false;
            }
            return left.propertyStream().allMatch(field -> jsonDeepEquals(field.getValue(), right.get(field.getKey())));
        }
        if (left.isArray() && right.isArray()) {
            if (left.size() != right.size()) {
                return false;
            }
            for (int i = 0; i < left.size(); i++) {
                if (!jsonDeepEquals(left.get(i), right.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return left.equals(right);
    }
}
