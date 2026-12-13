package com.toonflow.server.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("asset_canvas_ref")
public class AssetCanvasRef {
    @TableField("project_id")
    private Long projectId;
    @TableField("canvas_id")
    private String canvasId;
    @TableField("node_id")
    private String nodeId;
    @TableField("asset_id")
    private String assetId;

    public AssetCanvasRef() {
    }

    public AssetCanvasRef(Long projectId, String canvasId, String nodeId, String assetId) {
        this.projectId = projectId;
        this.canvasId = canvasId;
        this.nodeId = nodeId;
        this.assetId = assetId;
    }

    public Long getProjectId() {
        return projectId;
    }

    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

    public String getCanvasId() {
        return canvasId;
    }

    public void setCanvasId(String canvasId) {
        this.canvasId = canvasId;
    }

    public String getNodeId() {
        return nodeId;
    }

    public void setNodeId(String nodeId) {
        this.nodeId = nodeId;
    }

    public String getAssetId() {
        return assetId;
    }

    public void setAssetId(String assetId) {
        this.assetId = assetId;
    }
}
