package com.bencodez.votingplugin.control.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StdioAdapterTest {
    @Test
    void providesDeterministicSchemaGuidanceWithoutReflectingInput() throws Exception {
        String input = """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"list_nodes","arguments":[]}}
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"get_operation"}}
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"read_setup","arguments":{"name":[],"nodeId":false}}}
                {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"read_setup","arguments":{"nodeId":false,"name":[]}}}
                {"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"preview_site_policy_batch","arguments":{"enabled":true,"targets":[{"nodeId":"node-a","unexpectedFixtureKey":"fixture-value"}]}}}
                {"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"preview_site_policy_batch","arguments":{"enabled":true,"targets":[{"nodeId":"node-a"}]}}}
                {"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"preview_reward_field","arguments":{"nodeId":"node-a","readOperationId":"00000000-0000-0000-0000-000000000000","value":false}}}
                {"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"list_nodes","arguments":{"offset":"fixture-value"}}}
                """;
        var output = new ByteArrayOutputStream();
        new StdioAdapter("http://127.0.0.1:1", "vp-agent-00000000-0000-0000-0000-000000000000." + "a".repeat(43))
                .run(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), output);

        String responses = output.toString(StandardCharsets.UTF_8);
        assertFalse(responses.contains("unexpectedFixtureKey"));
        assertFalse(responses.contains("fixture-value"));
        var frames = responses.lines().toList();
        var problems = List.of("arguments must be of type object.",
                "arguments.operationId is required.",
                "arguments.name must be of type string.",
                "arguments.name must be of type string.",
                "arguments.targets[0] contains an unknown field.",
                "arguments.targets[0].readOperationId is required.",
                "arguments.value must be of type number or string.",
                "arguments.offset must be of type integer.");
        assertEquals(problems.size() + 1, frames.size());

        var json = new ObjectMapper();
        for (int index = 0; index < problems.size(); index++) {
            var reply = json.readTree(frames.get(index + 1));
            assertEquals(index + 2, reply.path("id").intValue());
            var result = reply.path("result");
            assertTrue(result.path("isError").asBoolean());
            assertEquals(problems.get(index) + " Correct the arguments using the input schema from tools/list and retry.",
                    result.path("content").path(0).path("text").asText());
        }
    }
    @Test
    void forwardsOptionalNullToControlAndRejectsRequiredNullLocally() throws Exception {
        var requests = new ConcurrentLinkedQueue<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/agent/nodes", exchange -> {
            try {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] response = "{\"items\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String input = """
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}
                    {"jsonrpc":"2.0","method":"notifications/initialized"}
                    {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"list_nodes","arguments":{"offset":null}}}
                    {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"get_operation","arguments":{"operationId":null}}}
                    """;
            var output = new ByteArrayOutputStream();
            new StdioAdapter("http://127.0.0.1:" + server.getAddress().getPort(),
                    "vp-agent-00000000-0000-0000-0000-000000000000." + "a".repeat(43))
                    .run(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), output);
            var json = new ObjectMapper();
            assertEquals(List.of("{\"offset\":null}"), List.copyOf(requests));
            var replies = output.toString(StandardCharsets.UTF_8).lines().toList();
            assertEquals(3, replies.size());
            assertTrue(json.readTree(replies.get(1)).at("/result/structuredContent/items").isArray());
            var error = json.readTree(replies.get(2));
            assertTrue(error.at("/result/isError").asBoolean());
            assertTrue(error.at("/result/content/0/text").asText().startsWith("arguments.operationId is required."));
        } finally {
            server.stop(0);
        }
    }
}
