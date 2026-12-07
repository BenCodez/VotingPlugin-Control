package com.bencodez.votingplugin.control.http;

import com.bencodez.votingplugin.control.auth.CredentialStore;
import com.bencodez.votingplugin.control.domain.InMemoryNodeRegistry;
import com.bencodez.votingplugin.control.mcp.StdioAdapter;
import com.bencodez.votingplugin.control.protocol.ControlIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class AgentMcpHttpTest {
    private static final String SESSION = "00000000-0000-0000-0000-000000000001";
    @TempDir Path directory;
    private ControlHttpServer server;
    private CredentialStore credentials;
    private String nodeToken;
    private String adminToken;
    private HttpClient client;
    private ObjectMapper json;
    private URI base;

    @BeforeEach void start() throws Exception {
        start(true);
    }

    private void start(boolean agentEnabled) throws Exception {
        credentials = new CredentialStore(directory);
        nodeToken = credentials.rotateNode("proxy-a");
        adminToken = credentials.rotateAdmin();
        server = new ControlHttpServer(new InetSocketAddress("127.0.0.1", 0),
                new InMemoryNodeRegistry(Clock.systemUTC(), Duration.ofSeconds(90)),
                new ControlIdentity(UUID.fromString("00000000-0000-0000-0000-000000000099"), "test", 1),
                credentials, "00000000-0000-0000-0000-000000000123", agentEnabled);
        server.start();
        base = URI.create("http://127.0.0.1:" + server.port());
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        json = new ObjectMapper();
    }

    @AfterEach void stop() {
        if (server != null) {
            server.close();
        }
    }
    @Test void defaultOffDeniesAgentRoutesAndPreservesOwnerApi() throws Exception {
        stop();
        start(false);
        assertError(send("POST", "/api/v1/agent/nodes", "{}", adminToken), 403, "AGENT_DISABLED");
        assertError(send("POST", "/api/v1/agent-admin/issue", "{}", adminToken), 403, "AGENT_DISABLED");
        assertEquals(200, get("/api/v1/nodes", adminToken).statusCode());
    }

    private Map<String, String> signIn(String passphrase) throws Exception {
        var response = send("POST", "/api/v1/auth/login",
                json.writeValueAsString(Map.of("password", passphrase)), null);
        assertEquals(200, response.statusCode());
        return Map.of("Cookie", response.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0],
                "X-CSRF-Token", json.readTree(response.body()).path("csrfToken").asText());
    }

    @Test void ownerCanToggleAgentAccessAndPersistItsPreference() throws Exception {
        stop();
        start(false);
        String passphrase = UUID.randomUUID().toString();
        credentials.setWebPassword(passphrase.toCharArray());
        String path = "/api/v1/agent-admin/status";
        assertAuthFailure(get(path, adminToken));
        var browser = signIn(passphrase);
        var status = sendWithHeaders("GET", path, null, browser);
        assertEquals(200, status.statusCode());
        assertFalse(json.readTree(status.body()).path("enabled").asBoolean());
        assertError(sendWithHeaders("POST", path, "{\"enabled\":true}", Map.of("Cookie", browser.get("Cookie"))),
                403, "CSRF_REQUIRED");
        assertEquals(200, sendWithHeaders("POST", path, "{\"enabled\":true}", browser).statusCode());
        for (String invalid : java.util.List.of("0", "129601", "1.5", "\"60\"", "null")) {
            String request = "{\"nodeIds\":[\"proxy-a\"],\"actions\":[\"discover\"],\"minutes\":" + invalid + "}";
            assertEquals(400, sendWithHeaders("POST", "/api/v1/agent-admin/issue", request, browser).statusCode());
        }
        String issue = json.writeValueAsString(Map.of("nodeIds", java.util.List.of("proxy-a"),
                "actions", java.util.List.of("discover"), "minutes", 129600));
        var grant = sendWithHeaders("POST", "/api/v1/agent-admin/issue", issue, browser);
        assertEquals(201, grant.statusCode());
        var grantBody = json.readTree(grant.body());
        String issuedToken = grantBody.path("token").asText();
        assertEquals(200, send("POST", "/api/v1/agent/nodes", "{}", issuedToken).statusCode());
        var disabled = sendWithHeaders("POST", path, "{\"enabled\":false}", browser);
        assertEquals(200, disabled.statusCode());
        assertEquals(0, json.readTree(disabled.body()).path("activeGrants").asInt(-1));
        assertError(send("POST", "/api/v1/agent/nodes", "{}", issuedToken), 403, "AGENT_DISABLED");
        assertEquals(200, sendWithHeaders("POST", path, "{\"enabled\":true}", browser).statusCode());
        assertAuthFailure(send("POST", "/api/v1/agent/nodes", "{}", issuedToken));

        stop();
        start(false);
        browser = signIn(passphrase);
        assertTrue(json.readTree(sendWithHeaders("GET", path, null, browser).body()).path("enabled").asBoolean());
        assertEquals(200, sendWithHeaders("POST", path, "{\"enabled\":false}", browser).statusCode());
        stop();
        start(true);
        assertFalse(json.readTree(sendWithHeaders("GET", path, null, signIn(passphrase)).body())
                .path("enabled").asBoolean());
        assertEquals(200, get("/api/v1/nodes", adminToken).statusCode());
    }

    @Test void fifthUnfinishedAgentOperationReturnsActionableCapacityError() throws Exception {
        String passphrase = UUID.randomUUID().toString();
        credentials.setWebPassword(passphrase.toCharArray());
        String issue = """
                {"nodeIds":["proxy-a"],"actions":["read","status"],"minutes":10}
                """;
        var issued = sendWithHeaders("POST", "/api/v1/agent-admin/issue", issue, signIn(passphrase));
        assertEquals(201, issued.statusCode());
        String token = json.readTree(issued.body()).path("token").asText();
        assertEquals(201, send("POST", "/api/v1/nodes/register", registration()
                .replace("VELOCITY", "BUKKIT")
                .replace("presence.snapshot", "config.quick-setup.v1\",\"config.files.v1"), nodeToken).statusCode());
        String request = """
                {"nodeId":"proxy-a","name":"example"}
                """;
        String firstId = null;
        for (int i = 0; i < 4; i++) {
            var response = send("POST", "/api/v1/agent/read", request, token);
            assertEquals(200, response.statusCode(), response.body());
            if (i == 0) firstId = json.readTree(response.body()).path("operationId").asText();
        }
        var denied = send("POST", "/api/v1/agent/read", request, token);
        assertError(denied, 409, "AGENT_IN_FLIGHT_LIMIT");
        assertTrue(json.readTree(denied.body()).path("error").path("message").asText()
                .contains("get_operation"));
        String message = agentToolError(token, "read_setup", request);
        assertTrue(message.contains("AGENT_IN_FLIGHT_LIMIT"));
        assertTrue(message.contains("get_operation"));
        completeAgentTask(firstId, "READ", "a", "VoteSites:\n", java.util.List.of());
        assertEquals(200, send("POST", "/api/v1/agent/read", request, token).statusCode());
    }

    @Test void retainedAgentOperationsReturnDistinctCapacityError() throws Exception {
        String passphrase = UUID.randomUUID().toString();
        credentials.setWebPassword(passphrase.toCharArray());
        var browser = signIn(passphrase);
        String issue = """
                {"nodeIds":["proxy-a"],"actions":["site-policy","status"],"minutes":10}
                """;
        var issued = sendWithHeaders("POST", "/api/v1/agent-admin/issue", issue, browser);
        assertEquals(201, issued.statusCode());
        String token = json.readTree(issued.body()).path("token").asText();
        assertEquals(201, send("POST", "/api/v1/nodes/register", registration()
                .replace("VELOCITY", "BUKKIT")
                .replace("presence.snapshot", "config.quick-setup.v1"), nodeToken).statusCode());
        String path = "/api/v1/agent/site-policy-read";
        String request = json.writeValueAsString(Map.of("nodeId", "proxy-a"));
        var configuration = Map.of("domain", "quick-setup", "preset", "auto-create-vote-sites",
                "options", Map.of("enabled", "false"));
        for (int i = 0; i < 48; i++) {
            var queued = send("POST", path, request, token);
            assertEquals(200, queued.statusCode(), queued.body());
            String operationId = json.readTree(queued.body()).path("operationId").asText();
            var claim = send("POST", "/api/v1/nodes/proxy-a/operations",
                    json.writeValueAsString(Map.of("sessionId", SESSION)), nodeToken);
            assertEquals(200, claim.statusCode());
            var task = json.readTree(claim.body());
            assertEquals(operationId, task.path("operationId").asText());
            String result = json.writeValueAsString(Map.of("sessionId", SESSION,
                    "attemptId", task.path("attemptId").asText(), "success", true, "code", "OK",
                    "message", "fixture",
                    "revision", "a".repeat(64), "configuration", configuration, "changes", java.util.List.of()));
            var completed = send("POST", "/api/v1/nodes/proxy-a/operations/" + operationId + "/result",
                    result, nodeToken);
            assertEquals(200, completed.statusCode(), completed.body());
        }
        assertError(send("POST", path, request, token), 409, "AGENT_RETAINED_OPERATION_LIMIT");
        String message = agentToolError(token, "read_site_policy", request);
        assertTrue(message.contains("AGENT_RETAINED_OPERATION_LIMIT"));
        assertTrue(message.contains("Wait for retained operations to expire"));

        var second = sendWithHeaders("POST", "/api/v1/agent-admin/issue", issue, browser);
        assertEquals(201, second.statusCode());
        String secondToken = json.readTree(second.body()).path("token").asText();
        assertEquals(200, send("POST", path, request, secondToken).statusCode());
    }

    private String agentToolError(String token, String tool, String request) throws Exception {
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        String input = """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"fixture","version":"1"}}}
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"%s","arguments":%s}}
                """.formatted(tool, request.strip());
        new StdioAdapter(base.toString(), token).run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), frames);
        var result = json.readTree(frames.toString(StandardCharsets.UTF_8).lines().toList().get(1)).path("result");
        assertTrue(result.path("isError").asBoolean());
        return result.at("/content/0/text").asText();
    }

    @Test void agentVoteSiteUsesScopedReadAndBrowserOnlyApproval() throws Exception {
        String fixturePassphrase = UUID.randomUUID().toString();
        credentials.setWebPassword(fixturePassphrase.toCharArray());
        var login = send("POST", "/api/v1/auth/login",
                json.writeValueAsString(Map.of("password", fixturePassphrase)), null);
        String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
        var browser = Map.of("Cookie", cookie, "X-CSRF-Token", json.readTree(login.body()).path("csrfToken").asText());
        String issue = json.writeValueAsString(Map.of("nodeIds", java.util.List.of("proxy-a"),
                "actions", java.util.List.of("discover", "read", "preview", "status"), "minutes", 10));
        assertError(sendWithHeaders("POST", "/api/v1/agent-admin/issue", issue, Map.of("Cookie", cookie)),
                403, "CSRF_REQUIRED");
        assertAuthFailure(send("POST", "/api/v1/agent-admin/issue", issue, adminToken));
        var issued = sendWithHeaders("POST", "/api/v1/agent-admin/issue", issue, browser);
        assertEquals(201, issued.statusCode(), issued.body());
        var grant = json.readTree(issued.body());
        String token = grant.path("token").asText();
        String other = json.readTree(sendWithHeaders("POST", "/api/v1/agent-admin/issue", issue, browser).body())
                .path("token").asText();
        assertEquals(201, send("POST", "/api/v1/nodes/register", registration()
                .replace("VELOCITY", "BUKKIT").replace("presence.snapshot", "config.quick-setup.v1\",\"config.files.v1"), nodeToken).statusCode());
        assertAuthFailure(get("/api/v1/nodes", token));
        assertAuthFailure(send("POST", "/api/v1/agent/nodes", "{}", adminToken));
        assertError(send("POST", "/api/v1/agent/nodes", "{\"extra\":true}", token), 400, "MALFORMED_JSON");
        assertEquals("proxy-a", json.readTree(send("POST", "/api/v1/agent/nodes", "{}", token).body())
                .path("items").get(0).path("nodeId").asText());
        assertAuthFailure(send("POST", "/api/v1/agent/read",
                json.writeValueAsString(Map.of("nodeId", "somewhere-else", "name", "example")), token));
        var read = send("POST", "/api/v1/agent/read",
                json.writeValueAsString(Map.of("nodeId", "proxy-a", "name", "example")), token);
        assertEquals(200, read.statusCode(), read.body());
        String readId = json.readTree(read.body()).path("operationId").asText();
        completeAgentTask(readId, "READ", "a", "VoteSites:\n", java.util.List.of());
        String proposal = json.writeValueAsString(Map.of("nodeId", "proxy-a", "readOperationId", readId,
                "options", Map.of("name", "example", "serviceSite", "example", "voteUrl", "https://example.com/vote")));

        String staleId = json.readTree(send("POST", "/api/v1/agent/preview", proposal, token).body())
                .path("operationId").asText();
        completeAgentTask(staleId, "PREVIEW", "b", null, java.util.List.of("changed VoteSites.example.VoteURL"));
        assertFalse(json.readTree(get("/api/v1/operations/" + staleId, adminToken).body()).path("browserReviewReady").asBoolean());

        String partialId = json.readTree(send("POST", "/api/v1/agent/preview", proposal, token).body())
                .path("operationId").asText();
        completeAgentTask(partialId, "PREVIEW", "a", null, java.util.List.of("changed VoteSites.example.VoteURL"));
        var partial = json.readTree(get("/api/v1/operations/" + partialId, adminToken).body());
        assertEquals("DIFF_UNAVAILABLE", partial.path("results").path("proxy-a").path("code").asText());

        String previewId = json.readTree(send("POST", "/api/v1/agent/preview", proposal, token).body())
                .path("operationId").asText();
        completeAgentTask(previewId, "PREVIEW", "a", null, java.util.stream.Stream.of("Enabled", "Name", "Priority",
                "Hidden", "ServiceSite", "VoteURL", "VoteDelay", "DisplayItem.Material", "DisplayItem.Amount")
                .map(path -> "changed VoteSites.example." + path).toList());
        String selector = json.writeValueAsString(Map.of("operationId", previewId));
        var detail = json.readTree(get("/api/v1/operations/" + previewId, adminToken).body());
        assertTrue(detail.path("browserReviewReady").asBoolean());
        assertTrue(detail.path("approvalToken").isNull() || detail.path("approvalToken").isMissingNode());
        assertError(send("POST", "/api/v1/agent/status", selector, other), 404, "OPERATION_NOT_FOUND");
        assertFalse(send("POST", "/api/v1/agent/status", selector, token).body().contains("approvalToken"));
        assertAuthFailure(send("POST", "/api/v1/agent-admin/approve", selector, token));
        assertAuthFailure(send("POST", "/api/v1/agent-admin/approve", selector, adminToken));
        assertError(sendWithHeaders("POST", "/api/v1/agent-admin/approve", selector, Map.of("Cookie", cookie)),
                403, "CSRF_REQUIRED");
        assertEquals(400, send("POST", "/api/v1/configuration/apply", json.writeValueAsString(
                Map.of("previewOperationId", previewId, "approvalToken", "invalid")), adminToken).statusCode());
        var applied = sendWithHeaders("POST", "/api/v1/agent-admin/approve", selector, browser);
        assertEquals(202, applied.statusCode(), applied.body());
        String applyId = json.readTree(applied.body()).path("operationId").asText();
        assertEquals(applyId, json.readTree(send("POST", "/api/v1/agent/status", selector, token).body())
                .path("applyOperationId").asText());
        assertEquals(400, sendWithHeaders("POST", "/api/v1/agent-admin/approve", selector, browser).statusCode());
        completeAgentTask(applyId, "APPLY", "c", null, java.util.List.of("changed VoteSites.example.VoteURL"));
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        String input = """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"fixture","version":"1"}}}
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                {"jsonrpc":"2.0","id":2,"method":"tools/list"}
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"list_nodes","arguments":{}}}
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"get_operation","arguments":%s}}
                """.formatted(selector);
        new StdioAdapter(base.toString(), token).run(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), frames);
        var replies = frames.toString(StandardCharsets.UTF_8).lines().toList();
        assertEquals(4, replies.size());
        assertEquals(26, json.readTree(replies.get(1)).path("result").path("tools").size());
        assertEquals("proxy-a", json.readTree(replies.get(2)).path("result").path("structuredContent")
                .path("items").get(0).path("nodeId").asText());
        assertEquals(applyId, json.readTree(replies.get(3)).path("result").path("structuredContent")
                .path("applyOperationId").asText());
        assertFalse(replies.get(3).contains("approvalToken"));
        String healthRequest = json.writeValueAsString(Map.of("nodeIds", java.util.List.of("proxy-a")));
        assertAuthFailure(send("POST", "/api/v1/agent/health", healthRequest, token));
        String healthGrant = json.writeValueAsString(Map.of("nodeIds", java.util.List.of("proxy-a"),
                "actions", java.util.List.of("health"), "minutes", 10));
        String healthCredential = json.readTree(sendWithHeaders("POST", "/api/v1/agent-admin/issue",
                healthGrant, browser).body()).path("token").asText();
        String healthFrames = """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"fixture","version":"1"}}}
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"get_topology","arguments":{}}}
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"get_network_health","arguments":%s}}
                """.formatted(healthRequest);
        frames.reset();
        new StdioAdapter(base.toString(), healthCredential).run(
                new ByteArrayInputStream(healthFrames.getBytes(StandardCharsets.UTF_8)), frames);
        var healthReplies = frames.toString(StandardCharsets.UTF_8).lines().toList();
        assertEquals(3, healthReplies.size());
        assertEquals("proxy-a", json.readTree(healthReplies.get(1)).path("result").path("structuredContent")
                .path("items").get(0).path("nodeId").asText());
        assertTrue(java.util.stream.StreamSupport.stream(json.readTree(healthReplies.get(2)).path("result")
                .path("structuredContent").path("checks").spliterator(), false)
                .anyMatch(check -> "UNKNOWN".equals(check.path("status").asText())));
        assertEquals(200, sendWithHeaders("POST", "/api/v1/agent-admin/revoke",
                json.writeValueAsString(Map.of("operationId", grant.path("id").asText())), browser).statusCode());
        assertAuthFailure(send("POST", "/api/v1/agent/status", selector, token));
    }

    private void completeAgentTask(String operationId, String type, String revision,
                                   String fileContent, java.util.List<String> changes) throws Exception {
        var task = json.readTree(send("POST", "/api/v1/nodes/proxy-a/operations",
                json.writeValueAsString(Map.of("sessionId", SESSION)), nodeToken).body());
        assertEquals(operationId, task.path("operationId").asText());
        assertEquals(type, task.path("type").asText());
        if ("APPLY".equals(type)) assertEquals("a".repeat(64), task.path("expectedRevision").asText());
        Object configuration = fileContent == null ? task.path("configuration")
                : Map.of("domain", "file", "fileName", "VoteSites.yml", "content", fileContent);
        var response = send("POST", "/api/v1/nodes/proxy-a/operations/" + operationId + "/result",
                json.writeValueAsString(Map.of("sessionId", SESSION, "success", true, "code", "OK", "message", "valid",
                        "revision", revision.repeat(64), "changes", changes, "configuration", configuration,
                        "attemptId", task.path("attemptId").asText())), nodeToken);
        assertEquals(200, response.statusCode(), response.body());
    }

    @Test void typedBrowserFieldEditorRequiresSessionAndCsrf() throws Exception {
        String fixturePassphrase = UUID.randomUUID().toString();
        credentials.setWebPassword(fixturePassphrase.toCharArray());
        var login = send("POST", "/api/v1/auth/login", json.writeValueAsString(Map.of("password", fixturePassphrase)), null);
        String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
        var browser = Map.of("Cookie", cookie, "X-CSRF-Token", json.readTree(login.body()).path("csrfToken").asText());
        String browserState = "/api/v1/configuration/managed-fields/state";
        assertAuthFailure(send("POST", browserState, "{}", adminToken));
        assertError(sendWithHeaders("POST", browserState, "{}", Map.of("Cookie", cookie)), 403, "CSRF_REQUIRED");
        assertEquals(201, send("POST", "/api/v1/nodes/register", registration()
                .replace("VELOCITY", "BUKKIT").replace("presence.snapshot", "config.files.v1"), nodeToken).statusCode());
        String read = json.writeValueAsString(Map.of("nodeIds", java.util.List.of("proxy-a"),
                "configuration", Map.of("domain", "file", "fileName", "SpecialRewards.yml")));
        var start = sendWithHeaders("POST", "/api/v1/configuration/read", read, browser);
        assertEquals(202, start.statusCode(), start.body());
        String id = json.readTree(start.body()).path("operationId").asText();
        var poll = send("POST", "/api/v1/nodes/proxy-a/operations", "{\"sessionId\":\"" + SESSION + "\"}", nodeToken);
        String attempt = json.readTree(poll.body()).path("attemptId").asText();
        String yaml = "VoteParty:\n  GlobalCommands: [sample-action]\n";
        String result = json.writeValueAsString(Map.of("success", true, "code", "OK", "message", "fixture",
                "sessionId", SESSION, "attemptId", attempt, "revision", "a".repeat(64), "changes", java.util.List.of(),
                "configuration", Map.of("domain", "file", "fileName", "SpecialRewards.yml", "content", yaml)));
        assertEquals(200, send("POST", "/api/v1/nodes/proxy-a/operations/" + id + "/result", result, nodeToken).statusCode());
        String payload = json.writeValueAsString(Map.of("readOperationId", id, "nodeId", "proxy-a", "file", "SpecialRewards.yml"));
        var fields = sendWithHeaders("POST", browserState, payload, browser);
        assertEquals(200, fields.statusCode(), fields.body());
        assertEquals("sample-action", json.readTree(fields.body()).get(0).path("value").get(0).asText());
        var edit = json.readTree(payload).deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) edit).putObject("overrides")
                .putArray("VoteParty.GlobalCommands").add("sample-next");
        var queued = sendWithHeaders("POST", "/api/v1/configuration/managed-fields/preview", edit.toString(), browser);
        assertEquals(202, queued.statusCode(), queued.body());
        String preview = json.readTree(queued.body()).path("operation").path("operationId").asText();
        var task = json.readTree(send("POST", "/api/v1/nodes/proxy-a/operations",
                "{\"sessionId\":\"" + SESSION + "\"}", nodeToken).body());
        assertTrue(task.path("configuration").path("content").asText().contains("sample-next"));
        var previewResult = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(result);
        previewResult.put("attemptId", task.path("attemptId").asText());
        previewResult.putArray("changes").add("changed VoteParty.GlobalCommands");
        assertEquals(200, send("POST", "/api/v1/nodes/proxy-a/operations/" + preview + "/result",
                previewResult.toString(), nodeToken).statusCode());
        var retained = json.readTree(get("/api/v1/operations/" + preview, adminToken).body());
        assertTrue(retained.path("browserReviewReady").asBoolean());
        assertTrue(retained.path("approvalToken").isNull() || retained.path("approvalToken").isMissingNode());
        String approval = json.writeValueAsString(Map.of("previewOperationId", preview));
        String browserApply = "/api/v1/configuration/managed-fields/apply";
        assertAuthFailure(send("POST", browserApply, approval, adminToken));
        assertError(sendWithHeaders("POST", browserApply, approval, Map.of("Cookie", cookie)), 403, "CSRF_REQUIRED");
        var genericApply = json.writeValueAsString(Map.of("previewOperationId", preview, "approvalToken", "invalid"));
        assertEquals(400, send("POST", "/api/v1/configuration/apply", genericApply, adminToken).statusCode());
        assertEquals(202, sendWithHeaders("POST", browserApply, approval, browser).statusCode());
        assertEquals(400, sendWithHeaders("POST", browserApply, approval, browser).statusCode());
    }

    private String registration() {
        return "{\"nodeId\":\"proxy-a\",\"sessionId\":\"" + SESSION + "\",\"displayName\":\"Proxy A\","
                + "\"platform\":\"VELOCITY\",\"pluginVersion\":\"7.1.2\",\"protocolVersion\":1,"
                + "\"capabilities\":[\"presence.snapshot\"],\"requiredCapabilities\":[],"
                + "\"detectedPlugins\":[\"LuckPerms\",\"Essentials\"]}";
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        return send("GET", path, null, token);
    }

    private HttpResponse<String> send(String method, String path, String body, String token) throws Exception {
        return sendWithHeaders(method, path, body,
                token == null ? Map.of() : Map.of("Authorization", "Bearer " + token));
    }

    private HttpResponse<String> sendWithHeaders(String method, String path, String body,
                                                  Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(3));
        headers.forEach(builder::header);
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertAuthFailure(HttpResponse<String> response) throws Exception {
        assertError(response, 401, "UNAUTHORIZED");
        assertEquals("Authentication failed", json.readTree(response.body()).at("/error/message").asText());
        assertFalse(response.body().contains("proxy-a"));
        assertFalse(response.body().contains("credential"));
    }

    private void assertError(HttpResponse<String> response, int status, String code) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals(code, json.readTree(response.body()).at("/error/code").asText(), response.body());
    }

}
