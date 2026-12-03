package com.toonflow.server.service.workspace;

/** 项目三级角色：owner 管生死与归属，manager 管项目名与拉人，editor 专注创作。 */
public enum ProjectRole {
    OWNER("owner"), MANAGER("manager"), EDITOR("editor");

    private final String value;

    ProjectRole(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static ProjectRole of(String value) {
        for (ProjectRole role : values()) {
            if (role.value.equals(value)) {
                return role;
            }
        }
        return null;
    }
}