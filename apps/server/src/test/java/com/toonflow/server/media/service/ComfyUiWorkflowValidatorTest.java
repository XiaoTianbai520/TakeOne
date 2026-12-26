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

    @Test
    void rejectsInvalidReferenceConstraintsAndCustomParamBounds() throws Exception {
        ComfyUiWorkflowValidator validator = new ComfyUiWorkflowValidator(
                new MediaNetworkGuard(true), objectMapper);

        JsonNode badDef = objectMapper.readTree("""
                {
                  "name": "非法参考约束工作流",
                  "modelId": "badRefConstraint",
                  "mediaType": "video",
                  "generationMode": "reference2video",
                  "workflowJson": {
                    "5": { "class_type": "MiniMaxH3ReferenceToVideo", "inputs": { "prompt": "" } },
                    "14": { "class_type": "SaveVideo", "inputs": { "video": ["5", 0] } }
                  },
                  "inputs": {
                    "customParameters": [
                      { "name": "steps", "type": "integer", "min": 1, "max": 50, "step": 0 }
                    ],
                    "referenceInputs": {
                      "images": { "enabled": true, "minCount": 5, "maxCount": 2 },
                      "videos": { "enabled": true, "minCount": 0, "maxCount": 32 },
                      "requireAtLeastOneOf": ["unknownSlot"]
                    }
                  },
                  "bindings": [],
                  "outputs": [{ "nodeId": "14", "mediaType": "video", "field": "videos" }]
                }
                """);

        ValidationResult result = validator.validateStaticOnly(badDef);
        assertFalse(result.valid());
        assertTrue(result.errors().stream().anyMatch(e -> "INVALID_CUSTOM_PARAM_STEP".equals(e.code())), "errors: " + result.errors());
        assertTrue(result.errors().stream().anyMatch(e -> "INVALID_REFERENCE_CONSTRAINT".equals(e.code())), "errors: " + result.errors());
    }

    @Test
    void rejectsMistypedDefaultsAndUnavailableReferenceBindingsBeforePublish() throws Exception {
        ComfyUiWorkflowValidator validator = new ComfyUiWorkflowValidator(new MediaNetworkGuard(true), objectMapper);
        JsonNode invalid = objectMapper.readTree("""
                {
                  "name": "失效参考", "modelId": "badDefaults", "mediaType": "image", "generationMode": "image2image",
                  "workflowJson": {
                    "1": { "class_type": "LoadImage", "inputs": { "image": "" } },
                    "2": { "class_type": "SaveImage", "inputs": { "images": ["1", 0] } }
                  },
                  "inputs": {
                    "customParameters": [
                      { "name": "steps", "type": "integer", "default": "20" },
                      { "name": "quality", "type": "select", "default": "high", "options": ["low"] }
                    ],
                    "referenceInputs": { "images": { "enabled": true, "maxCount": 1 } }
                  },
                  "bindings": [{ "kind": "input", "nodeId": "1", "inputName": "image", "source": "ref.images[1]" }],
                  "outputs": [{ "nodeId": "2", "mediaType": "image", "field": "images" }]
                }
                """);
        ValidationResult result = validator.validateStaticOnly(invalid);
        assertFalse(result.valid());
        assertEquals(2, result.errors().stream().filter(e -> "INVALID_CUSTOM_PARAM_DEFAULT".equals(e.code())).count());
        assertTrue(result.errors().stream().anyMatch(e -> "bindings[0].source".equals(e.path())));
    }

    @Test
    void rejectsUnknownDerivedOperatorsDivByZeroAndOutOfBoundsParams() throws Exception {
        ComfyUiWorkflowValidator validator = new ComfyUiWorkflowValidator(
                new MediaNetworkGuard(true), objectMapper);

        JsonNode badDerived = objectMapper.readTree("""
                {
                  "name": "非法派生规则",
                  "modelId": "badDerivedRules",
                  "mediaType": "video",
                  "generationMode": "text2video",
                  "workflowJson": {
                    "5": { "class_type": "MiniMaxH3ImageToVideo", "inputs": { "length": 0, "width": 0 } },
                    "14": { "class_type": "SaveVideo", "inputs": { "video": ["5", 0] } }
                  },
                  "inputs": { "customParameters": [] },
                  "bindings": [
                    { "nodeId": "5", "inputName": "length", "kind": "derived", "operator": "evalJs", "params": {} },
                    { "nodeId": "5", "inputName": "width", "kind": "derived", "operator": "math", "params": { "op": "div", "source": "duration", "operand": 0 } },
                    { "nodeId": "5", "inputName": "length", "kind": "derived", "operator": "durationToFrames", "params": { "source": "duration", "mode": "grid", "fps": 9999, "step": 0 } },
                    { "nodeId": "5", "inputName": "width", "kind": "derived", "operator": "template", "params": { "template": "{{custom.missingVar}}" } }
                  ],
                  "outputs": [{ "nodeId": "14", "mediaType": "video", "field": "videos" }]
                }
                """);

        ValidationResult result = validator.validateStaticOnly(badDerived);
        assertFalse(result.valid());
        assertTrue(result.errors().stream().anyMatch(e -> "INVALID_DERIVED_OPERATOR".equals(e.code())), "errors: " + result.errors());
        assertTrue(result.errors().stream().anyMatch(e -> "INVALID_DERIVED_PARAMS".equals(e.code())), "errors: " + result.errors());
        assertTrue(result.errors().stream().anyMatch(e -> "BINDING_SOURCE_NOT_FOUND".equals(e.code())), "errors: " + result.errors());
    }

    @Test
    void rejectsInvalidConditionalPredicatesOutOfRangeRepeatCapAndNodeCollisions() throws Exception {
        ComfyUiWorkflowValidator validator = new ComfyUiWorkflowValidator(
                new MediaNetworkGuard(true), objectMapper);

        JsonNode badDef = objectMapper.readTree("""
                {
                  "name": "非法条件与重复子图",
                  "modelId": "badCondRepeat",
                  "mediaType": "video",
                  "generationMode": "reference2video",
                  "workflowJson": {
                    "5": { "class_type": "MiniMaxH3ReferenceToVideo", "inputs": { "prompt": "" } },
                    "100": { "class_type": "LoadImage", "inputs": { "image": "" } },
                    "14": { "class_type": "SaveVideo", "inputs": { "video": ["5", 0] } }
                  },
                  "inputs": { "customParameters": [] },
                  "bindings": [
                    {
                      "kind": "conditional",
                      "when": { "source": "prompt", "op": "regexEval", "value": ".*" },
                      "then": { "removeNodes": ["14"] }
                    },
                    {
                      "kind": "repeat",
                      "source": "ref.images",
                      "maxRepeat": 99,
                      "baseNodeId": 100,
                      "nodeTemplate": { "class_type": "LoadImage", "inputs": { "image": "{{item.filename}}" } },
                      "targetNodeId": "5",
                      "targetInputPattern": "invalid_pattern_without_index",
                      "outputSlot": 0
                    }
                  ],
                  "outputs": [{ "nodeId": "14", "mediaType": "video", "field": "videos" }]
                }
                """);

        ValidationResult result = validator.validateStaticOnly(badDef);
        assertFalse(result.valid());
        assertTrue(result.errors().stream().anyMatch(e -> "INVALID_PREDICATE".equals(e.code())), "errors: " + result.errors());
        assertTrue(result.errors().stream().anyMatch(e -> "INVALID_CONDITIONAL_ACTION".equals(e.code())), "errors: " + result.errors());
        assertTrue(result.errors().stream().anyMatch(e -> "INVALID_REPEAT_BOUND".equals(e.code())), "errors: " + result.errors());
        assertTrue(result.errors().stream().anyMatch(e -> "REPEAT_NODE_COLLISION".equals(e.code())), "errors: " + result.errors());
        assertTrue(result.errors().stream().anyMatch(e -> "INVALID_REPEAT_PATTERN".equals(e.code())), "errors: " + result.errors());
    }

    @Test
    void validatesModelPreferencesAlternativesAndOptionalConditionalNodesAsWarnings() throws Exception {
        String h3ObjectInfo = """
                {
                  "CLIPLoader": {
                    "input": {
                      "required": {
                        "clip_name": [["qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors"]]
                      }
                    },
                    "output_node": false
                  },
                  "MiniMaxH3ImageToVideo": {
                    "input": { "required": { "prompt": ["STRING", {}], "length": ["INT", {}] } },
                    "output_node": false
                  },
                  "SaveVideo": {
                    "input": { "required": { "video": ["VIDEO"] } },
                    "output_node": true
                  }
                }
                """;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/object_info", exchange -> {
                byte[] resp = h3ObjectInfo.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.start();

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_h3", "H3 实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of(), Set.of());
            ComfyUiWorkflowValidator validator = new ComfyUiWorkflowValidator(
                    new MediaNetworkGuard(true), objectMapper);

            JsonNode def = objectMapper.readTree("""
                    {
                      "name": "H3 CLIP 自动优选与可选加速分支",
                      "modelId": "h3PrefTest",
                      "mediaType": "video",
                      "generationMode": "text2video",
                      "modelPreferences": [
                        {
                          "nodeId": "2",
                          "inputName": "clip_name",
                          "preferred": ["qwen3vl_32b_minimax_h3_nvfp4_awq.safetensors", "qwen3vl_32b_minimax_h3_int8_convrot.safetensors"]
                        }
                      ],
                      "workflowJson": {
                        "2": { "class_type": "CLIPLoader", "inputs": { "clip_name": "qwen3vl_32b_minimax_h3_int8_convrot.safetensors" } },
                        "5": { "class_type": "MiniMaxH3ImageToVideo", "inputs": { "prompt": "", "length": 124 } },
                        "14": { "class_type": "SaveVideo", "inputs": { "video": ["5", 0] } }
                      },
                      "inputs": {
                        "customParameters": [
                          { "name": "profile", "type": "select", "default": "official", "options": ["official", "sparse"] }
                        ]
                      },
                      "bindings": [
                        {
                          "nodeId": "5", "inputName": "length", "as": "frameLength", "kind": "derived",
                          "operator": "durationToFrames",
                          "params": { "source": "duration", "mode": "grid", "fps": 24, "step": 17, "offset": 5 }
                        },
                        {
                          "nodeId": "5", "inputName": "prompt", "kind": "derived",
                          "operator": "h3FormatPrompt",
                          "params": { "mode": "t2v", "promptSource": "prompt", "framesSource": "derived.frameLength" }
                        },
                        {
                          "kind": "conditional",
                          "optional": true,
                          "when": { "source": "custom.profile", "op": "equals", "value": "sparse" },
                          "then": {
                            "addNodes": {
                              "24": { "class_type": "BlockSparseAttention", "inputs": {} }
                            }
                          }
                        }
                      ],
                      "outputs": [{ "nodeId": "14", "mediaType": "video", "field": "videos" }]
                    }
                    """);

            ValidationResult result = validator.validate(def, instance);
            assertTrue(result.valid(), "应通过（NVFP4 替代命中，可选分支缺失仅告警）：" + result.errors());
            assertTrue(result.warnings().stream().anyMatch(w -> "MISSING_OPTIONAL_NODE_TYPE".equals(w.code())),
                    "warnings: " + result.warnings());
        } finally {
            server.stop(0);
        }
    }
}
