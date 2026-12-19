package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.CompiledWorkflow;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComfyUiWorkflowCompilerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ComfyUiWorkflowCompiler compiler = new ComfyUiWorkflowCompiler(objectMapper);

    private JsonNode sampleDefinition() throws Exception {
        return objectMapper.readTree("""
                {
                  "name": "SDXL 文生图",
                  "modelId": "sdxlText",
                  "mediaType": "image",
                  "generationMode": "text2image",
                  "workflowJson": {
                    "3": {
                      "class_type": "KSampler",
                      "inputs": {
                        "seed": 1,
                        "steps": 15,
                        "cfg": 6.0,
                        "sampler_name": "euler",
                        "model": ["4", 0]
                      }
                    },
                    "4": {
                      "class_type": "CheckpointLoaderSimple",
                      "inputs": { "ckpt_name": "sdxl.safetensors" }
                    },
                    "5": {
                      "class_type": "EmptyLatentImage",
                      "inputs": { "width": 512, "height": 512, "batch_size": 1 }
                    },
                    "6": {
                      "class_type": "CLIPTextEncode",
                      "inputs": { "text": "", "clip": ["4", 1] }
                    },
                    "7": {
                      "class_type": "CLIPTextEncode",
                      "inputs": { "text": "", "clip": ["4", 1] }
                    },
                    "9": {
                      "class_type": "SaveImage",
                      "inputs": { "filename_prefix": "default", "images": ["8", 0] }
                    }
                  },
                  "inputs": {
                    "prompt": { "enabled": true, "required": true },
                    "negativePrompt": { "enabled": true, "required": false, "default": "low quality" },
                    "imageSizes": ["1K", "2K"],
                    "imageRatios": ["1:1", "16:9"],
                    "customParameters": [
                      { "name": "steps", "label": "步数", "type": "integer", "required": true, "default": 20, "min": 1, "max": 80 },
                      { "name": "cfg", "label": "引导系数", "type": "number", "required": false, "default": 7.5, "min": 1.0, "max": 20.0 },
                      { "name": "samplerName", "label": "采样器", "type": "select", "required": false, "default": "euler", "options": ["euler", "dpmpp_2m"] },
                      { "name": "highRes", "label": "高清修复", "type": "boolean", "required": false, "default": false }
                    ]
                  },
                  "bindings": [
                    { "nodeId": "6", "inputName": "text", "kind": "input", "source": "prompt" },
                    { "nodeId": "7", "inputName": "text", "kind": "input", "source": "negativePrompt" },
                    { "nodeId": "5", "inputName": "width", "kind": "input", "source": "width" },
                    { "nodeId": "5", "inputName": "height", "kind": "input", "source": "height" },
                    { "nodeId": "3", "inputName": "seed", "kind": "input", "source": "seed" },
                    { "nodeId": "3", "inputName": "steps", "kind": "input", "source": "custom.steps" },
                    { "nodeId": "3", "inputName": "cfg", "kind": "input", "source": "custom.cfg" },
                    { "nodeId": "3", "inputName": "sampler_name", "kind": "input", "source": "custom.samplerName" },
                    { "nodeId": "9", "inputName": "filename_prefix", "kind": "fixed", "value": "TakeOneShot" }
                  ],
                  "outputs": [
                    { "nodeId": "9", "mediaType": "image", "field": "images" }
                  ]
                }
                """);
    }

    @Test
    void compilesPromptCustomParamsFixedBindingsAndDerivedDimensions() throws Exception {
        JsonNode def = sampleDefinition();
        ObjectNode req = objectMapper.createObjectNode();
        req.put("prompt", "水墨风山河画卷");
        req.put("size", "1K");
        req.put("ratio", "16:9");
        ObjectNode other = objectMapper.createObjectNode();
        other.put("steps", 32);
        other.put("cfg", 8.5);
        other.put("samplerName", "dpmpp_2m");
        other.put("seed", 424242);
        req.set("other", other);

        CompiledWorkflow compiled = compiler.compile(def, req);

        assertEquals("水墨风山河画卷", compiled.promptGraph().path("6").path("inputs").path("text").asText());
        assertEquals("low quality", compiled.promptGraph().path("7").path("inputs").path("text").asText());
        assertEquals(32, compiled.promptGraph().path("3").path("inputs").path("steps").asInt());
        assertEquals(8.5, compiled.promptGraph().path("3").path("inputs").path("cfg").asDouble(), 0.0001);
        assertEquals("dpmpp_2m", compiled.promptGraph().path("3").path("inputs").path("sampler_name").asText());
        assertEquals(424242L, compiled.promptGraph().path("3").path("inputs").path("seed").asLong());
        assertEquals("TakeOneShot", compiled.promptGraph().path("9").path("inputs").path("filename_prefix").asText());
        assertTrue(compiled.promptGraph().path("5").path("inputs").path("width").asInt() > compiled.promptGraph().path("5").path("inputs").path("height").asInt());
        assertEquals(0, compiled.promptGraph().path("5").path("inputs").path("width").asInt() % 32);
        assertEquals("9", compiled.outputNodeId());
        assertEquals("images", compiled.outputField());
        assertEquals("image", compiled.mediaType());
        // 不污染原始定义对象
        assertNotEquals("水墨风山河画卷", def.path("workflowJson").path("6").path("inputs").path("text").asText());
    }

    @Test
    void rejectsMissingPromptAndInvalidCustomParameterTypesOrBounds() throws Exception {
        JsonNode def = sampleDefinition();

        ObjectNode emptyPrompt = objectMapper.createObjectNode();
        emptyPrompt.put("prompt", "   ");
        BusinessException promptEx = assertThrows(BusinessException.class, () -> compiler.compile(def, emptyPrompt));
        assertEquals(400, promptEx.getStatus());

        ObjectNode outOfRange = objectMapper.createObjectNode();
        outOfRange.put("prompt", "夜景古镇");
        outOfRange.set("other", objectMapper.createObjectNode().put("steps", 150));
        BusinessException rangeEx = assertThrows(BusinessException.class, () -> compiler.compile(def, outOfRange));
        assertEquals(400, rangeEx.getStatus());
        assertTrue(rangeEx.getMessage().contains("步数") || rangeEx.getMessage().contains("steps"));

        ObjectNode badEnum = objectMapper.createObjectNode();
        badEnum.put("prompt", "夜景古镇");
        badEnum.set("other", objectMapper.createObjectNode().put("samplerName", "unknown_sampler"));
        BusinessException enumEx = assertThrows(BusinessException.class, () -> compiler.compile(def, badEnum));
        assertEquals(400, enumEx.getStatus());

        ObjectNode badType = objectMapper.createObjectNode();
        badType.put("prompt", "夜景古镇");
        badType.set("other", objectMapper.createObjectNode().put("steps", "not-an-int"));
        BusinessException typeEx = assertThrows(BusinessException.class, () -> compiler.compile(def, badType));
        assertEquals(400, typeEx.getStatus());
    }
}
