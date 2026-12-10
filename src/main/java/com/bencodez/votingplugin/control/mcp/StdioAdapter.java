package com.bencodez.votingplugin.control.mcp;

import com.bencodez.votingplugin.control.domain.GeneralSettingsDocument;
import com.bencodez.votingplugin.control.domain.GuidedSettings;
import com.bencodez.votingplugin.control.domain.ManagedFields;
import com.bencodez.votingplugin.control.domain.VoteSitesDocument;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class StdioAdapter {
    private static final int MAX_REQUEST = 16 * 1024;
    private static final int MAX_RESULT = 32 * 1024;
    private static final List<String> VERSIONS = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    static {
        JSON.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxNestingDepth(16).maxStringLength(MAX_RESULT).maxNumberLength(64).build());
    }
    private static final Map<String, Tool> TOOLS = tools();

    private final URI origin;
    private final String token;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private String version;
    private boolean ready;

    public StdioAdapter(String origin, String token) {
        if (origin == null || token == null || !token.matches("vp-agent-[0-9a-f-]{36}\\.[A-Za-z0-9_-]{43}")) {
            throw new IllegalArgumentException("Configure the Control origin and scoped credential");
        }
        this.origin = URI.create(origin);
        String host = this.origin.getHost();
        if (host == null || this.origin.getRawUserInfo() != null || this.origin.getRawQuery() != null
                || this.origin.getRawFragment() != null || !Set.of("", "/").contains(this.origin.getRawPath())
                || !("https".equals(this.origin.getScheme()) || ("http".equals(this.origin.getScheme())
                && Set.of("127.0.0.1", "[::1]").contains(host)))) {
            throw new IllegalArgumentException("Use an HTTPS Control origin or a literal loopback HTTP origin");
        }
        this.token = token;
    }

    public void run(InputStream source, OutputStream output) throws IOException, InterruptedException {
        BufferedInputStream input = new BufferedInputStream(source);
        byte[] line;
        while ((line = readFrame(input)) != null) {
            Object reply = dispatch(line);
            if (reply == null) continue;
            output.write(JSON.writeValueAsBytes(reply));
            output.write('\n');
            output.flush();
        }
    }

    private Object dispatch(byte[] line) throws InterruptedException {
        JsonNode request;
        try {
            request = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(line)).toString());
        } catch (IOException failure) {
            return error(JSON.nullNode(), -32700, "Invalid JSON");
        }
        JsonNode id = request == null ? JSON.nullNode() : request.path("id");
        if (request == null || !request.isObject() || !"2.0".equals(request.path("jsonrpc").asText())
                || !request.path("method").isTextual()
                || !(id.isMissingNode() || id.isTextual() || id.isIntegralNumber())) {
            return error(JSON.nullNode(), -32600, "Invalid request");
        }
        String method = request.path("method").asText();
        if (id.isMissingNode()) {
            if (version != null && "notifications/initialized".equals(method)) ready = true;
            return null;
        }
        JsonNode params = request.path("params");
        return switch (method) {
            case "initialize" -> initialize(id, params);
            case "ping" -> reply(id, "result", Map.of());
            case "tools/list" -> ready ? reply(id, "result", Map.of("tools",
                    TOOLS.values().stream().map(Tool::descriptionJson).toList()))
                    : error(id, -32002, "Initialize MCP first");
            case "tools/call" -> ready ? call(id, params) : error(id, -32002, "Initialize MCP first");
            default -> error(id, -32601, "Method not found");
        };
    }

    private Object initialize(JsonNode id, JsonNode params) {
        if (version != null || !params.path("protocolVersion").isTextual()) {
            return error(id, -32602, "Invalid initialization");
        }
        String requested = params.path("protocolVersion").asText();
        version = VERSIONS.contains(requested) ? requested : VERSIONS.get(0);
        return reply(id, "result", Map.of(
                "protocolVersion", version,
                "capabilities", Map.of("tools", Map.of()),
                "serverInfo", Map.of("name", "votingplugin-control", "version", "1.0.0")));
    }

    private Object call(JsonNode id, JsonNode params) throws InterruptedException {
        Tool tool = TOOLS.get(params.path("name").asText());
        if (tool == null) return error(id, -32602, "Unknown tool");
        JsonNode arguments = params.has("arguments") ? params.get("arguments") : JSON.createObjectNode();
        String problem = argumentProblem(tool.schema(), arguments, "arguments");
        if (problem != null) {
            return toolError(id, problem + " Correct the arguments using the input schema from tools/list and retry.");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(origin.resolve("/api/v1/agent/" + tool.route()))
                    .timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(arguments))).build();
            HttpResponse<byte[]> response = request(request);
            if (response.statusCode() != 200) {
                String code = JSON.readTree(response.body()).path("error").path("code").asText("");
                String guidance = switch (code) {
                    case "AGENT_IN_FLIGHT_LIMIT" -> " If this grant allows status, use get_operation to track existing work before retrying.";
                    case "AGENT_RETAINED_OPERATION_LIMIT" -> " Wait for retained operations to expire before retrying.";
                    default -> "";
                };
                return toolError(id, "Control rejected the request (" + response.statusCode()
                        + (code.matches("[A-Z_]{1,48}") ? ", " + code : "") + ")." + guidance);
            }
            JsonNode result = JSON.readTree(response.body());
            if (!validResult(tool.route(), result)) return toolError(id, "Invalid Control response.");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("content", List.of(Map.of("type", "text", "text", JSON.writeValueAsString(result))));
            if (version.compareTo("2025-06-18") >= 0) body.put("structuredContent", result);
            return reply(id, "result", body);
        } catch (IOException | RuntimeException failure) {
            return toolError(id, "Control request failed. Check the configured origin and operation status.");
        }
    }

    private static String argumentProblem(JsonNode schema, JsonNode value, String path) {
        String type = schema.path("type").asText();
        if (!matchesType(type, value)) return path + " must be of type " + type + ".";

        // Scalar alternatives advertise their types through oneOf. Other constraints stay with Control.
        List<String> alternatives = new ArrayList<>();
        for (JsonNode alternative : schema.path("oneOf")) {
            alternatives.add(alternative.path("type").asText());
        }
        if (!alternatives.isEmpty() && !alternatives.contains("")
                && alternatives.stream().noneMatch(candidate -> matchesType(candidate, value))) {
            return path + " must be of type " + String.join(" or ", alternatives) + ".";
        }

        if ("object".equals(type)) {
            JsonNode properties = schema.path("properties");
            if (!schema.path("additionalProperties").asBoolean(true)) {
                var names = value.fieldNames();
                while (names.hasNext()) {
                    if (!properties.has(names.next())) return path + " contains an unknown field.";
                }
            }
            for (JsonNode field : schema.path("required")) {
                if (!value.hasNonNull(field.asText())) return path + "." + field.asText() + " is required.";
            }
            var names = new TreeSet<String>();
            properties.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                // Control owns null semantics for optional fields, including null-as-omission.
                if (!value.hasNonNull(name)) continue;
                String problem = argumentProblem(properties.get(name), value.get(name), path + "." + name);
                if (problem != null) return problem;
            }
        } else if ("array".equals(type)) {
            for (int i = 0; i < value.size(); i++) {
                String problem = argumentProblem(schema.path("items"), value.get(i), path + "[" + i + "]");
                if (problem != null) return problem;
            }
        }
        return null;
    }

    private static boolean matchesType(String type, JsonNode value) {
        return switch (type) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isTextual();
            case "boolean" -> value.isBoolean();
            case "integer" -> value.isIntegralNumber();
            case "number" -> value.isNumber();
            default -> true;
        };
    }

    private static boolean validResult(String route, JsonNode result) {
        if ("fields-catalog".equals(route)) {
            if (!fields(result, Set.of("fields"))) return false;
            return ManagedFields.files().stream().anyMatch(file -> result.path("fields")
                    .equals(JSON.valueToTree(ManagedFields.catalog(file, true))));
        }
        if ("topology".equals(route)) return validTopology(result);
        if ("health".equals(route)) return validHealth(result);
        if ("health-refresh".equals(route)) {
            return fields(result, Set.of("nodeId", "state")) && nodeId(result.path("nodeId"))
                    && Set.of("RUNNING", "SUCCEEDED", "FAILED").contains(result.path("state").asText());
        }
        if ("nodes".equals(route)) {
            JsonNode items = result.path("items");
            if (!fields(result, Set.of("items", "nextOffset")) || !items.isArray() || items.size() > 50) return false;
            if (result.has("nextOffset") && (!result.path("nextOffset").isIntegralNumber()
                    || !result.path("nextOffset").canConvertToInt() || result.path("nextOffset").intValue() < 1
                    || result.path("nextOffset").intValue() > 4097)) return false;
            for (JsonNode node : items) {
                if (!fields(node, Set.of("nodeId", "platform", "online", "acceptedCapabilities"))
                        || !node.path("nodeId").asText().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
                        || !node.path("nodeId").isTextual() || !node.path("platform").isTextual()
                        || !node.path("online").isBoolean() || !node.path("acceptedCapabilities").isArray()) {
                    return false;
                }
                for (JsonNode capability : node.path("acceptedCapabilities")) {
                    if (!capability.isTextual()) return false;
                }
            }
            return true;
        }
        if (!fields(result, Set.of("operationId", "applyOperationId", "type", "state", "nodes",
                "browserReviewReady", "reviewPath", "results", "values"))
                || !canonicalId(result.path("operationId"))
                || !Set.of("READ", "PREVIEW", "APPLY").contains(result.path("type").asText())
                || !Set.of("RUNNING", "SUCCEEDED", "COMPLETED_WITH_ERRORS").contains(result.path("state").asText())
                || !result.path("browserReviewReady").isBoolean()
                || !result.path("nodes").isObject() || result.path("nodes").isEmpty()
                || result.path("nodes").size() > com.bencodez.votingplugin.control.domain.ConfigurationOperations.MAX_AGENT_TARGETS
                || !result.path("results").isObject() || result.path("results").size() > result.path("nodes").size()) return false;
        if (result.has("applyOperationId") && !canonicalId(result.path("applyOperationId"))) return false;
        if (result.has("reviewPath") && !result.path("reviewPath").asText().equals(
                "/#agent-review/" + result.path("operationId").asText())) return false;
        var nodes = result.path("nodes").fields();
        while (nodes.hasNext()) {
            var node = nodes.next();
            if (!node.getKey().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
                    || !Set.of("QUEUED", "IN_PROGRESS", "COMPLETE").contains(node.getValue().asText())) return false;
        }
        if (result.has("values") && !validValues(result)) return false;
        var results = result.path("results").fields();
        while (results.hasNext()) {
            var row = results.next();
            JsonNode details = row.getValue();
            if (!result.path("nodes").has(row.getKey())
                    || !fields(details, Set.of("code", "success", "rolledBack", "reloaded", "restartRequired",
                            "persistence", "restartAfterAcknowledgement", "runtimeReadiness"))
                    || !details.path("code").asText().matches("[A-Z][A-Z0-9_]{0,63}")
                    || !details.path("success").isBoolean() || !details.path("rolledBack").isBoolean()
                    || !details.path("reloaded").isBoolean()
                    || details.has("restartRequired") && !details.path("restartRequired").isBoolean()
                    || details.has("persistence") && !Set.of("REPORTED_PERSISTED", "ROLLED_BACK", "UNCONFIRMED")
                            .contains(details.path("persistence").asText())
                    || details.has("restartAfterAcknowledgement") && !details.path("restartAfterAcknowledgement").isBoolean()
                    || details.has("runtimeReadiness") && !"UNKNOWN".equals(details.path("runtimeReadiness").asText())) return false;
        }
        return true;
    }

    private static boolean validTopology(JsonNode result) {
        JsonNode items = result.path("items");
        if (!fields(result, Set.of("items", "nextOffset")) || !items.isArray() || items.size() > 50) return false;
        if (result.hasNonNull("nextOffset") && (!result.path("nextOffset").isIntegralNumber()
                || !result.path("nextOffset").canConvertToInt() || result.path("nextOffset").intValue() < 1
                || result.path("nextOffset").intValue() > 4097)) return false;
        for (JsonNode row : items) {
            if (!fields(row, Set.of("nodeId", "platform", "online", "topologyObservedAt", "topologyFresh",
                    "backendIds", "linksTruncated")) || !nodeId(row.path("nodeId"))
                    || !Set.of("VELOCITY", "BUNGEECORD", "BUKKIT").contains(row.path("platform").asText())
                    || !row.path("online").isBoolean() || !row.path("topologyFresh").isBoolean()
                    || !row.path("linksTruncated").isBoolean()
                    || row.hasNonNull("topologyObservedAt") && !timestamp(row.path("topologyObservedAt"))
                    || !nodeList(row.path("backendIds"), 6)) return false;
        }
        return true;
    }

    private static boolean validHealth(JsonNode result) {
        JsonNode checks = result.path("checks");
        if (!fields(result, Set.of("generatedAt", "truncated", "checks")) || !timestamp(result.path("generatedAt"))
                || !result.path("truncated").isBoolean() || !checks.isArray() || checks.size() > 75) return false;
        for (JsonNode check : checks) {
            if (!fields(check, Set.of("id", "status", "affectedNodes", "restartRequired"))
                    || !check.path("id").asText().matches("[a-zA-Z][a-zA-Z0-9.-]{0,95}")
                    || !Set.of("PASS", "WARNING", "FAIL", "UNKNOWN", "INFO").contains(check.path("status").asText())
                    || !check.path("restartRequired").isBoolean() || !nodeList(check.path("affectedNodes"), 3)) return false;
        }
        return true;
    }

    private static boolean nodeList(JsonNode nodes, int maximum) {
        if (!nodes.isArray() || nodes.size() > maximum) return false;
        for (JsonNode node : nodes) if (!nodeId(node)) return false;
        return true;
    }

    private static boolean nodeId(JsonNode node) {
        return node.isTextual() && node.asText().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    }

    private static boolean timestamp(JsonNode node) {
        if (!node.isTextual() || node.asText().length() > 40) return false;
        try {
            java.time.Instant.parse(node.asText());
            return true;
        } catch (java.time.format.DateTimeParseException failure) {
            return false;
        }
    }

    private static boolean validValues(JsonNode result) {
        JsonNode values = result.path("values");
        Set<String> keys = new java.util.HashSet<>(GeneralSettingsDocument.editableKeys());
        keys.addAll(VoteSitesDocument.editableKeys());
        keys.addAll(GuidedSettings.resultKeys());
        keys.addAll(ManagedFields.agentPaths());
        keys.addAll(Set.of("siteKey", "rewardsConfigured", "rewardField", "rewardValue", "method", "useBungeecord"));
        keys.addAll(Set.of("name", "exists", "serviceSite", "voteUrl", "enabled", "displayName", "priority",
                "hidden", "voteDelay", "material", "displayItem.amount", "sendVotesToAllServers", "blockedServers"));
        if (!"READ".equals(result.path("type").asText()) || !fields(values, keys)) return false;
        for (JsonNode value : values) if (!value.isTextual()) return false;
        return true;
    }

    private static boolean fields(JsonNode object, Set<String> permitted) {
        if (!object.isObject()) return false;
        var fields = object.fieldNames();
        while (fields.hasNext()) {
            if (!permitted.contains(fields.next())) return false;
        }
        return true;
    }

    private static boolean canonicalId(JsonNode id) {
        return id.isTextual() && id.asText().matches(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    private HttpResponse<byte[]> request(HttpRequest request) throws IOException, InterruptedException {
        var pending = client.sendAsync(request, ignored -> new BoundedBody());
        try {
            return pending.get(8, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IOException("Control request failed", failure);
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    private static byte[] readFrame(InputStream input) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        int next;
        while ((next = input.read()) != -1 && next != '\n') {
            if (frame.size() == MAX_REQUEST) throw new IOException("MCP frame exceeds the input limit");
            frame.write(next);
        }
        if (next == -1) return null;
        return frame.toByteArray();
    }

    private static Object toolError(JsonNode id, String text) {
        return reply(id, "result", Map.of("isError", true, "content", List.of(Map.of("type", "text", "text", text))));
    }

    private static Object error(JsonNode id, int code, String message) {
        return reply(id, "error", Map.of("code", code, "message", message));
    }

    private static Object reply(JsonNode id, String field, Object body) {
        return Map.of("jsonrpc", "2.0", "id", id, field, body);
    }

    private static Map<String, Tool> tools() {
        Map<String, Tool> tools = new LinkedHashMap<>();
        Map<String, Object> node = Map.of("type", "string", "pattern", "^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
        Map<String, Object> name = Map.of("type", "string", "pattern", "^[A-Za-z0-9_-]{1,64}$");
        Map<String, Object> id = Map.of("type", "string", "pattern",
                "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");
        Map<String, Object> flag = Map.of("type", "boolean");
        Map<String, Object> text = Map.of("type", "string", "minLength", 1, "maxLength", 200);
        tools.put("list_nodes", new Tool("list_nodes", "nodes", "List authorized enrolled Control nodes.",
                object(Map.of("offset", Map.of("type", "integer", "minimum", 0, "maximum", 4097)), List.of())));
        tools.put("get_topology", new Tool("get_topology", "topology", "Read scoped node topology and observation freshness.",
                object(Map.of("offset", Map.of("type", "integer", "minimum", 0, "maximum", 4097)), List.of())));
        tools.put("get_network_health", new Tool("get_network_health", "health", "Read scoped Network Doctor checks from current evidence.",
                object(Map.of("nodeIds", Map.of("type", "array", "items", node, "minItems", 1,
                        "maxItems", 25, "uniqueItems", true)), List.of("nodeIds"))));
        tools.put("refresh_node_health", new Tool("refresh_node_health", "health-refresh",
                "Queue the read-only Network Doctor observation for an authorized node.",
                object(Map.of("nodeId", node), List.of("nodeId"))));
        var managedFile = Map.of("type", "string", "enum", ManagedFields.files());
        var fieldProperties = new LinkedHashMap<String, Object>();
        for (String file : ManagedFields.files()) {
            for (var field : ManagedFields.catalog(file, true)) {
                var schema = switch (field.kind()) {
                    case BOOLEAN -> flag;
                    case INTEGER -> Map.of("type", "integer", "minimum", field.minimum(), "maximum", field.maximum());
                    case CHOICE -> Map.of("type", "string", "enum", field.choices());
                    case IDENTIFIER_LIST -> Map.of("type", "array", "maxItems", 24,
                            "items", Map.of("type", "string", "pattern", "^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$"));
                    case TEXT_LIST -> throw new IllegalStateException("Free-text lists are browser-only");
                };
                fieldProperties.put(field.path(), schema);
            }
        }
        var managedOverrides = new LinkedHashMap<>(object(fieldProperties, List.of()));
        managedOverrides.put("minProperties", 1);
        managedOverrides.put("maxProperties", ManagedFields.MAX_EDITS);
        tools.put("list_configuration_fields", new Tool("list_configuration_fields", "fields-catalog",
                "List agent-editable field names and value types for one managed configuration file.",
                object(Map.of("file", managedFile), List.of("file"))));
        tools.put("read_configuration_fields", new Tool("read_configuration_fields", "fields-read",
                "Read present typed configuration fields on one authorized node. The source file stays in Control.",
                object(Map.of("nodeId", node, "file", managedFile), List.of("nodeId", "file"))));
        tools.put("preview_configuration_fields", new Tool("preview_configuration_fields", "fields-preview",
                "Preview one to eight typed edits to the file bound to a current read. Browser approval is required.",
                object(Map.of("nodeId", node, "readOperationId", id, "overrides", managedOverrides),
                        List.of("nodeId", "readOperationId", "overrides"))));
        var guidedPreset = Map.of("type", "string", "enum", List.of("common-settings", "vote-logging", "vote-party"));
        var guidedTarget = object(Map.of("nodeId", node, "presetReadId", id, "presenceReadId", id),
                List.of("nodeId", "presetReadId", "presenceReadId"));
        var guidedOverrides = object(Map.of("processRewards", flag, "extraAllSitesCheck", flag,
                "disableNoServiceSiteMessage", flag, "enabled", flag, "giveAllPlayers", flag, "onlineOnly", flag,
                "purgeDays", Map.of("type", "integer",
                        "anyOf", List.of(Map.of("const", -1), Map.of("type", "integer", "minimum", 1, "maximum", 3650))),
                "votesRequired", Map.of("type", "integer", "minimum", 1, "maximum", 100000),
                "broadcast", Map.of("type", "string", "minLength", 1, "maxLength", 500)), List.of());
        tools.put("read_guided_settings", new Tool("read_guided_settings", "guided-read",
                "Collect one typed preset read or a non-exported masked key-presence read. Both must match to preview.",
                object(Map.of("nodeId", node, "preset", guidedPreset, "evidence",
                        Map.of("type", "string", "enum", List.of("PRESET", "PRESENCE"))),
                        List.of("nodeId", "preset", "evidence"))));
        tools.put("preview_guided_settings", new Tool("preview_guided_settings", "guided-preview",
                "Preview common settings, VoteLog or Vote Party with both READ ids per target and browser approval.",
                object(Map.of("preset", guidedPreset, "targets", Map.of("type", "array",
                        "items", guidedTarget, "minItems", 1, "maxItems", 4), "overrides", guidedOverrides),
                        List.of("preset", "targets", "overrides"))));
        var method = Map.of("type", "string", "enum", List.of("PLUGINMESSAGING", "REDIS", "MQTT", "SOCKETS", "MYSQL", "HTTP"));
        var rolloutTarget = object(Map.of("nodeId", node, "readOperationId", id), List.of("nodeId", "readOperationId"));
        tools.put("read_proxy_method", new Tool("read_proxy_method", "proxy-method-read",
                "Read the current method on an authorized node for a proposed transport capability.",
                object(Map.of("nodeId", node, "method", method), List.of("nodeId", "method"))));
        tools.put("preview_proxy_method", new Tool("preview_proxy_method", "proxy-method-preview",
                "Preview one method for an authorized proxy and all its reported backends. Browser approval is required.",
                object(Map.of("proxyNodeId", node, "method", method, "targets", Map.of("type", "array",
                        "minItems", 2, "maxItems", 10, "items", rolloutTarget)), List.of("proxyNodeId", "method", "targets"))));
        var rewardFields = Map.of(
                "type", "string", "pattern", "^(Money|Chance|Messages[.](Player|Broadcast)|Items[.][A-Za-z0-9_-]{1,64}[.](Material|Amount))$");
        var rewardSelector = new LinkedHashMap<>(object(Map.of("nodeId", node, "siteKey", name,
                "rewardName", Map.of("type", "string", "pattern", "^[A-Za-z0-9][A-Za-z0-9_-]{0,99}$"),
                "field", rewardFields), List.of("nodeId", "field")));
        rewardSelector.put("oneOf", List.of(Map.of("required", List.of("siteKey")), Map.of("required", List.of("rewardName"))));
        tools.put("read_reward_field", new Tool("read_reward_field", "reward-read",
                "Read one supported scalar field from an inline vote-site reward or one named reward.",
                rewardSelector));
        tools.put("preview_reward_field", new Tool("preview_reward_field", "reward-preview",
                "Preview replacing the exact scalar selected by a current reward read. Browser approval is required.",
                object(Map.of("nodeId", node, "readOperationId", id, "value",
                        Map.of("oneOf", List.of(Map.of("type", "number", "minimum", 0),
                                Map.of("type", "string", "maxLength", 500)))),
                        List.of("nodeId", "readOperationId", "value"))));
        Map<String, Object> editorFields = Map.of(
                "Enabled", flag, "Hidden", flag, "Name", Map.of("type", "string", "maxLength", 200),
                "ServiceSite", Map.of("type", "string", "minLength", 1, "maxLength", 2048),
                "VoteURL", Map.of("type", "string", "minLength", 1, "maxLength", 500),
                "VoteDelay", Map.of("type", "string", "minLength", 1, "maxLength", 64),
                "Priority", Map.of("type", "integer", "minimum", Integer.MIN_VALUE, "maximum", Integer.MAX_VALUE),
                "DisplayItem.Material", Map.of("type", "string", "pattern", "^[A-Za-z0-9_:-]{1,100}$"),
                "DisplayItem.Amount", Map.of("type", "integer", "minimum", 1, "maximum", 64));
        tools.put("read_vote_site_editor", new Tool("read_vote_site_editor", "vote-sites-editor-read",
                "Read the typed editor fields for one exact site on an authorized backend.",
                object(Map.of("nodeId", node, "siteKey", name), List.of("nodeId", "siteKey"))));
        tools.put("preview_vote_site_editor", new Tool("preview_vote_site_editor", "vote-sites-editor-preview",
                "Preview adding, editing, or removing a named site for review in Control. Removal requires a site with only reviewable fields.",
                object(Map.of("nodeId", node, "siteKey", name, "readOperationId", id,
                        "action", Map.of("type", "string", "enum", List.of("ADD", "EDIT", "REMOVE")),
                        "fields", object(editorFields, List.of())),
                        List.of("nodeId", "siteKey", "readOperationId", "action"))));
        Map<String, Object> settings = new LinkedHashMap<>();
        for (String key : GeneralSettingsDocument.editableKeys()) {
            settings.put(key, Map.of("oneOf", List.of(flag, Map.of("type", "string", "maxLength", 32))));
        }
        tools.put("read_general_settings", new Tool("read_general_settings", "settings-read",
                "Read curated settings for one authorized backend or proxy.",
                object(Map.of("nodeId", node), List.of("nodeId"))));
        tools.put("preview_general_settings", new Tool("preview_general_settings", "settings-preview",
                "Preview typed General Settings changes for browser approval.",
                object(Map.of("nodeId", node, "readOperationId", id, "overrides", object(settings, List.of())),
                        List.of("nodeId", "readOperationId", "overrides"))));
        tools.put("read_site_policy", new Tool("read_site_policy", "site-policy-read",
                "Read automatic vote-site creation policy on one authorized backend.",
                object(Map.of("nodeId", node), List.of("nodeId"))));
        tools.put("preview_site_policy_batch", new Tool("preview_site_policy_batch", "site-policy-batch",
                "Preview one policy change on an explicit set of at most ten authorized backends.",
                object(Map.of("targets", Map.of("type", "array", "minItems", 1, "maxItems", 10, "items",
                        object(Map.of("nodeId", node, "readOperationId", id), List.of("nodeId", "readOperationId"))),
                        "enabled", flag), List.of("targets", "enabled"))));
        tools.put("preview_site_policy", new Tool("preview_site_policy", "site-policy-preview",
                "Preview automatic vote-site creation policy for browser approval.",
                object(Map.of("nodeId", node, "readOperationId", id, "enabled", flag),
                        List.of("nodeId", "readOperationId", "enabled"))));
        tools.put("check_transport", new Tool("check_transport", "transport",
                "Run a non-vote status probe between an authorized proxy and backend.",
                object(Map.of("proxyNodeId", node, "backendNodeId", node), List.of("proxyNodeId", "backendNodeId"))));
        tools.put("read_proxy_routing", new Tool("read_proxy_routing", "routing-read",
                "Read routing settings on one authorized proxy.",
                object(Map.of("nodeId", node), List.of("nodeId"))));
        tools.put("preview_proxy_routing", new Tool("preview_proxy_routing", "routing-preview",
                "Preview routing settings for browser approval on one authorized proxy.",
                object(Map.of("nodeId", node, "readOperationId", id, "sendVotesToAllServers", flag,
                        "blockedServers", Map.of("type", "array", "items", node, "maxItems", 256, "uniqueItems", true)),
                        List.of("nodeId", "readOperationId", "sendVotesToAllServers", "blockedServers"))));
        tools.put("read_setup", new Tool("read_setup", "read", "Read one named backend vote site.",
                object(Map.of("nodeId", node, "name", name), List.of("nodeId", "name"))));
        tools.put("preview_setup", new Tool("preview_setup", "preview",
                "Preview a named backend vote site. The operator reviews and applies in Control.",
                object(Map.of("nodeId", node, "readOperationId", id, "options", object(Map.of(
                        "name", name, "serviceSite", text, "voteUrl", Map.of("type", "string", "maxLength", 500),
                        "enabled", flag, "displayName", text, "priority", Map.of("type", "integer",
                                "minimum", 0, "maximum", 100), "hidden", flag, "voteDelay", text, "material", text),
                        List.of("name", "serviceSite", "voteUrl"))), List.of("nodeId", "readOperationId", "options"))));
        tools.put("get_operation", new Tool("get_operation", "status", "Track a scoped setup operation.",
                object(Map.of("operationId", id), List.of("operationId"))));
        return java.util.Collections.unmodifiableMap(tools);
    }

    private static Map<String, Object> object(Map<String, ?> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required, "additionalProperties", false);
    }

    private record Tool(String name, String route, String description, JsonNode schema) {
        Tool(String name, String route, String description, Map<String, Object> schema) {
            this(name, route, description, JSON.<JsonNode>valueToTree(schema));
        }

        Map<String, Object> descriptionJson() {
            return Map.of("name", name, "description", description, "inputSchema", schema);
        }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long size;

        public CompletionStage<byte[]> getBody() { return delegate.getBody(); }

        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }

        public void onNext(List<ByteBuffer> buffers) {
            size += buffers.stream().mapToLong(ByteBuffer::remaining).sum();
            if (size > MAX_RESULT) {
                subscription.cancel();
                delegate.onError(new IOException("Control response exceeds the result limit"));
                return;
            }
            delegate.onNext(buffers);
        }

        public void onError(Throwable failure) { delegate.onError(failure); }

        public void onComplete() { delegate.onComplete(); }
    }
}
