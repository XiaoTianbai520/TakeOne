package com.toonflow.server.agent.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.JsonbTypeHandler;
import java.time.OffsetDateTime;

/** Agent 会话消息持久化实体，按 (session_id, seq) 有序存储并支持软删保留回复锚点。 */
@TableName(value = "agent_message", autoResultMap = true)
public class AgentMessage {
    @TableId(value = "id", type = IdType.INPUT)
    private String id;
    private String sessionId;
    private Long userId;
    private Long projectId;
    private Long seq;
    private String role;
    private String replyTo;
    private String content;
    @TableField(value = "parts", typeHandler = JsonbTypeHandler.class)
    private JsonNode parts;
    @TableField(value = "attachments", typeHandler = JsonbTypeHandler.class)
    private JsonNode attachments;
    @TableField(value = "mentions", typeHandler = JsonbTypeHandler.class)
    private JsonNode mentions;
    @TableField(value = "report", typeHandler = JsonbTypeHandler.class)
    private JsonNode report;
    @TableField(value = "usage", typeHandler = JsonbTypeHandler.class)
    private JsonNode usage;
    private String errorMessage;
    private Boolean deleted;
    private boolean privateText;
    private OffsetDateTime createdAt;

    public boolean isPrivateText() {
        return privateText;
    }

    public void setPrivateText(boolean privateText) {
        this.privateText = privateText;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public Long getProjectId() {
        return projectId;
    }

    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

    public Long getSeq() {
        return seq;
    }

    public void setSeq(Long seq) {
        this.seq = seq;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getReplyTo() {
        return replyTo;
    }

    public void setReplyTo(String replyTo) {
        this.replyTo = replyTo;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public JsonNode getParts() {
        return parts;
    }

    public void setParts(JsonNode parts) {
        this.parts = parts;
    }

    public JsonNode getAttachments() {
        return attachments;
    }

    public void setAttachments(JsonNode attachments) {
        this.attachments = attachments;
    }

    public JsonNode getMentions() {
        return mentions;
    }

    public void setMentions(JsonNode mentions) {
        this.mentions = mentions;
    }

    public JsonNode getReport() {
        return report;
    }

    public void setReport(JsonNode report) {
        this.report = report;
    }

    public JsonNode getUsage() {
        return usage;
    }

    public void setUsage(JsonNode usage) {
        this.usage = usage;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public Boolean getDeleted() {
        return deleted;
    }

    public void setDeleted(Boolean deleted) {
        this.deleted = deleted;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(OffsetDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
