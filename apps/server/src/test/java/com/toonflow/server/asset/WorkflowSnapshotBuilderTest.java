package com.toonflow.server.asset;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.service.asset.WorkflowSnapshotBuilder;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowSnapshotBuilderTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void removesSignedAndAbsoluteValuesBeforeTruncationWhileRecordingRedactions() {
        MediaGenerationTask task = new MediaGenerationTask();
        task.setWorkflowId("workflow-id");
        task.setWorkflowVersionId("version-id");
        ObjectNode definition = mapper.createObjectNode();
        definition.putObject("workflowJson");
        task.setWorkflowDefinitionSnapshot(definition);
        ObjectNode params = mapper.createObjectNode();
        params.put("safePath", "refs/reference.png");
        params.put("safeLong", "a".repeat(2100));
        params.put("longSigned", "x".repeat(2100) + " X-Amz-Signature=fixture");
        params.put("privatePath", " C:\\Users\\fixture\\private.png");
        params.put("networkPath", "\\\\local-machine\\private\\image.png");
        params.putObject("nested").put("api_key", "fixture-key");

        ObjectNode snapshot = WorkflowSnapshotBuilder.build(mapper, task, params);
        assertThat(snapshot.path("params").path("safePath").asText()).isEqualTo("refs/reference.png");
        assertThat(snapshot.path("params").path("safeLong").asText()).hasSize(2000);
        assertThat(snapshot.path("params").has("longSigned")).isFalse();
        assertThat(snapshot.path("params").has("privatePath")).isFalse();
        assertThat(snapshot.path("params").has("networkPath")).isFalse();
        assertThat(snapshot.path("params").path("nested").has("api_key")).isFalse();
        assertThat(snapshot.path("redactions").findValuesAsText("path"))
                .contains("params.longSigned", "params.privatePath", "params.networkPath", "params.nested.api_key");
    }
}
