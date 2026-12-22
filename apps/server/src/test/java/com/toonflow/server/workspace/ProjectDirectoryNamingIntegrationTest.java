package com.toonflow.server.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.mapper.WorkspaceProjectMapper;
import com.toonflow.server.service.workspace.WorkspaceDirectoryMigrationService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProjectDirectoryNamingIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Dir-Pass-123🎬";

    @Test
    void newProjectDirectoryUsesIdAndNameCanContainFilenameCharacters() throws Exception {
        TestHttp owner = register("dir_owner", PASSWORD);
        String name = "季度/计划: A*?";
        TestHttp.Response created = owner.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(created.status()).isEqualTo(200);
        long projectId = created.data().path("id").asLong();
        String key = Long.toString(projectId);
        Path directory = dataDirectory.resolve("workspaces").resolve(key).toAbsolutePath().normalize();
        assertThat(created.dataText("path")).isEqualTo(key);
        // directory 仅作为稳定项目 ID 的兼容字段返回，不再要求创建时落盘物理目录。
        assertThat(created.dataText("directory")).isEqualTo(key);
        assertThat(Files.exists(directory)).isFalse();
        assertThat(created.dataText("name")).isEqualTo(name);

        assertThat(owner.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=marker.txt",
                "original".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(200);
        assertThat(Files.readString(directory.resolve("marker.txt"))).isEqualTo("original");
        String encoded = URLEncoder.encode(directory.toString(), StandardCharsets.UTF_8);
        assertThat(owner.request("GET", "/api/workspaces/files/read?directory=" + encoded
                + "&path=marker.txt", null).status()).isEqualTo(200);
        String renamed = "改名/第二版: B?";
        TestHttp.Response updated = owner.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", renamed));
        assertThat(updated.status()).isEqualTo(200);
        assertThat(updated.dataText("name")).isEqualTo(renamed);
        assertThat(updated.dataText("path")).isEqualTo(key);
        assertThat(updated.dataText("directory")).isEqualTo(key);
        assertThat(Files.readString(directory.resolve("marker.txt"))).isEqualTo("original");

        assertThat(owner.request("POST", "/api/workspaces/projects", Map.of("name", "bad\nname")).status())
                .isEqualTo(400);
    }

    @Test
    void legacyDirectoriesMigrateToIdsIncludingSwappedNames() throws Exception {
        TestHttp owner = register("migrate_owner", PASSWORD);
        TestHttp.Response first = owner.request("POST", "/api/workspaces/projects", Map.of("name", "migrate/one"));
        TestHttp.Response second = owner.request("POST", "/api/workspaces/projects", Map.of("name", "migrate/two"));
        assertThat(first.status()).isEqualTo(200);
        assertThat(second.status()).isEqualTo(200);
        long firstId = first.data().path("id").asLong();
        long secondId = second.data().path("id").asLong();
        Path root = dataDirectory.resolve("workspaces").toAbsolutePath().normalize();
        Path firstOld = root.resolve(Long.toString(firstId));
        Path secondOld = root.resolve(Long.toString(secondId));
        Files.createDirectories(firstOld);
        Files.createDirectories(secondOld);
        Files.writeString(firstOld.resolve("marker.txt"), "first");
        Files.writeString(secondOld.resolve("marker.txt"), "second");

        // 模拟历史目录名恰好互换：每个项目的目标都被另一个项目占用。
        Path temporary = root.resolve("swap-" + firstId);
        Files.move(firstOld, temporary);
        Files.move(secondOld, firstOld);
        Files.move(temporary, secondOld);
        WorkspaceProjectMapper mapper = bean(WorkspaceProjectMapper.class);
        WorkspaceProject firstRecord = new WorkspaceProject();
        firstRecord.setId(firstId);
        firstRecord.setDirectory("swap-temp-" + firstId);
        mapper.updateById(firstRecord);
        WorkspaceProject secondRecord = new WorkspaceProject();
        secondRecord.setId(secondId);
        secondRecord.setDirectory(Long.toString(firstId));
        mapper.updateById(secondRecord);
        firstRecord = new WorkspaceProject();
        firstRecord.setId(firstId);
        firstRecord.setDirectory(Long.toString(secondId));
        mapper.updateById(firstRecord);

        WorkspaceDirectoryMigrationService migration = bean(WorkspaceDirectoryMigrationService.class);
        assertThat(migration.migrateLegacyDirectories()).isGreaterThan(0);
        assertThat(mapper.selectById(firstId).getDirectory()).isEqualTo(Long.toString(firstId));
        assertThat(mapper.selectById(secondId).getDirectory()).isEqualTo(Long.toString(secondId));
        assertThat(Files.readString(root.resolve(Long.toString(firstId)).resolve("marker.txt"))).isEqualTo("first");
        assertThat(Files.readString(root.resolve(Long.toString(secondId)).resolve("marker.txt"))).isEqualTo("second");
        try (var entries = Files.list(root)) {
            assertThat(entries.map(path -> path.getFileName().toString())
                    .filter(name -> name.startsWith(".project-migration-"))).isEmpty();
        }
        assertThat(migration.migrateLegacyDirectories()).isZero();
    }
}
