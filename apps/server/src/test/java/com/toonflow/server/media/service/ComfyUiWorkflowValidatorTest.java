package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.ComfyUiWorkflowValidator.ValidationResult;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComfyUiWorkflowValidatorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private static final String OBJECT_INFO_JSON = """
            {
              "CheckpointLoaderSimple": {
                "input": {
                  "required": {
                    "ckpt_name": [["sd_xl_base_1.0.safetensors", "flux_dev.safetensors"]]
                  }
                },
                "output_node": false
              },
              "CLIPTextEncode": {
                "input": {
                  "required": {
                    "text": ["STRING", {}],
                    "clip": ["CLIP"]
                  }
                },
                "output_node": false
              },
              "KSampler": {
                "input": {
                  "required": {
                    "seed": ["INT", {}],
                    "steps": ["INT", {}],
                    "sampler_name": [["euler", "dpmpp_2m"]]
                  }
                },
                "output_node": false
              },
              "SaveImage": {
                "input": {
                  "required": {
                    "filename_prefix": ["STRING", {}],
                    "images": ["IMAGE"]
                  }
                },
                "output_node": true
              }
            }
            """;

    @Test
    void validatesValidWorkflowAgainstLiveObjectInfoWithAuthHeaders() throws Exception {
        AtomicReference<String> receivedAuth = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/object_info", exchange -> {
                receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] resp = OBJECT_INFO_JSON.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.start();

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_test", "测试实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of("Authorization", "Bearer secret-val-123"), Set.of("secret-val-123"));
            ComfyUiWorkflowValidator validator = new ComfyUiWorkflowValidator(
                    new MediaNetworkGuard(true), objectMapper);

            JsonNode def = objectMapper.readTree("""
                    {
                      "name": "基础文生图",
                      "modelId": "basicTextImg",
                      "mediaType": "image",
                      "generationMode": "text2image",
                      "workflowJson": {
                        "4": { "class_type": "CheckpointLoaderSimple", "inputs": { "ckpt_name": "sd_xl_base_1.0.safetensors" } },
                        "6": { "class_type": "CLIPTextEncode", "inputs": { "text": "", "clip": ["4", 1] } },
                        "3": { "class_type": "KSampler", "inputs": { "seed": 1, "steps": 20, "sampler_name": "euler" } },
                        "9": { "class_type": "SaveImage", "inputs": { "filename_prefix": "TakeOne", "images": ["3", 0] } }
                      },
                      "inputs": {
                        "prompt": { "enabled": true, "required": true },
                        "customParameters": [
                          { "name": "steps", "label": "步数", "type": "integer", "default": 20, "min": 1, "max": 50 }
                        ]
                      },
                      "bindings": [
                        { "nodeId": "6", "inputName": "text", "kind": "input", "source": "prompt" },
                        { "nodeId": "3", "inputName": "steps", "kind": "input", "source": "custom.steps" },
                        { "nodeId": "9", "inputName": "filename_prefix", "kind": "fixed", "value": "TakeOne" }
                      ],
                      "outputs": [
                        { "nodeId": "9", "mediaType": "image", "field": "images" }
                      ]
                    }
                    """);

            ValidationResult result = validator.validate(def, instance);
            assertTrue(result.valid(), "预期校验通过，实际错误：" + result.errors());
            assertTrue(result.instanceReachable());
            assertEquals("Bearer secret-val-123", receivedAuth.get());
            assertTrue(result.errors().isEmpty());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reportsMissingNodeTypeMissingModelFileInvalidBindingAndOutputMismatch() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/object_info", exchange -> {
                byte[] resp = OBJECT_INFO_JSON.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.start();

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_test", "测试实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of(), Set.of());
            ComfyUiWorkflowValidator validator = new ComfyUiWorkflowValidator(
                    new MediaNetworkGuard(true), objectMapper);

            JsonNode def = objectMapper.readTree("""
                    {
                      "name": "错误工作流",
                      "modelId": "brokenImg",
                      "mediaType": "image",
                      "generationMode": "text2image",
                      "workflowJson": {
                        "4": { "class_type": "CheckpointLoaderSimple", "inputs": { "ckpt_name": "missing_ckpt.safetensors" } },
                        "99": { "class_type": "NonExistentCustomNode", "inputs": { "foo": "bar" } },
                        "9": { "class_type": "SaveImage", "inputs": { "filename_prefix": "TakeOne", "images": ["4", 0] } }
                      },
                      "inputs": { "customParameters": [] },
                      "bindings": [
                        { "nodeId": "404", "inputName": "text", "kind": "input", "source": "prompt" },
                        { "nodeId": "4", "inputName": "ckpt_name", "kind": "input", "source": "custom.notDeclared" }
                      ],
                      "outputs": [
                        { "nodeId": "9", "mediaType": "video", "field": "videos" }
                      ]
                    }
                    """);

            ValidationResult result = validator.validate(def, instance);
            assertFalse(result.valid());
            assertTrue(result.errors().stream().anyMatch(e -> "MISSING_MODEL_FILE".equals(e.code())));
            assertTrue(result.errors().stream().anyMatch(e -> "MISSING_NODE_TYPE".equals(e.code())));
            assertTrue(result.errors().stream().anyMatch(e -> "BINDING_NODE_NOT_FOUND".equals(e.code())));
            assertTrue(result.errors().stream().anyMatch(e -> "BINDING_SOURCE_NOT_FOUND".equals(e.code())));
            assertTrue(result.errors().stream().anyMatch(e -> "OUTPUT_MEDIA_TYPE_MISMATCH".equals(e.code())));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsScriptPayloadAndUiFormatGraph() throws Exception {
        ComfyUiWorkflowValidator validator = new ComfyUiWorkflowValidator(
                new MediaNetworkGuard(true), objectMapper);

        JsonNode uiGraphDef = objectMapper.readTree("""
                {
                  "name": "UI格式误导入",
                  "modelId": "uiGraph",
                  "mediaType": "image",
                  "generationMode": "text2image",
                  "script": "export default function() {}",
                  "workflowJson": {
                    "nodes": [{ "id": 1, "type": "SaveImage" }],
                    "links": []
                  },
                  "bindings": [
                    { "nodeId": "1", "inputName": "text", "kind": "script", "value": "return 1;" }
                  ],
                  "outputs": [
                    { "nodeId": "1", "mediaType": "image" }
                  ]
                }
                """);

        ValidationResult result = validator.validateStaticOnly(uiGraphDef);
        assertFalse(result.valid());
        assertTrue(result.errors().stream().anyMatch(e -> "SCRIPT_NOT_ALLOWED".equals(e.code())));
        assertTrue(result.errors().stream().anyMatch(e -> "INVALID_WORKFLOW_GRAPH".equals(e.code())));
    }
}
