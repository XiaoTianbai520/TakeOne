package com.toonflow.server.composition;

import static com.toonflow.server.composition.ExportCanvas.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.toonflow.server.service.composition.CompositionInputGuard;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageProperties;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class CutoverManifestIntegrationTest extends AbstractServerIntegrationTest {
    private TestHttp owner;
    private long user;
    private long project;
    private RetirementRehearsal rehearsal;
    private JdbcTemplate db;
    private ObjectStorage storage;

    @BeforeAll
    void prepare() throws Exception {
        db = bean(JdbcTemplate.class);
        storage = bean(ObjectStorage.class);
        rehearsal = new RetirementRehearsal(schema, bean(StorageProperties.class), db, storage,
                bean(PlatformTransactionManager.class));
        owner = register("rehearsal", "Cutover-local-121!");
        user = userId(owner);
        project = ok(owner.request("POST", "/api/workspaces/projects", Map.of("name", "废件复核"))).get("id").asLong();
    }

    private String seed(String path, String text) throws Exception {
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        return bean(WorkspaceFileService.class).write(project, path, user, new ByteArrayInputStream(bytes),
                bytes.length, false, null, "utf-8").id();
    }

    @Test
    void onlyTheTwoExplicitlyReviewedRevisionsAreReleased() throws Exception {
        String id = seed("discard/content.md", "旧计划");
        assertThat(seed("discard/content.md", "旧进度")).isEqualTo(id);
        String keep = seed("unknown/content.md", "未核实的记录");
        var approved = rehearsal.inspect(project, id);
        var unknown = rehearsal.inspect(project, keep);
        assertThat(approved.versions()).hasSize(2);
        rehearsal.release(List.of(approved));
        assertThat(db.queryForObject("SELECT count(*) FROM workspace_file WHERE id=?", Long.class, id)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM workspace_file_revision WHERE file_id=?", Long.class, id)).isZero();
        assertThat(rehearsal.inspect(project, keep)).isEqualTo(unknown);
        bean(CompositionInputGuard.class).cleanupEligibleObjects();
        for (var version : approved.versions()) assertThat(storage.exists(version.key())).isFalse();
        assertThat(storage.readAll(unknown.key(), 1024)).isEqualTo("未核实的记录".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void rechecksTheBoundIdentityEvenIfTheNodeWasRemovedAfterReview() throws Exception {
        var canvas = ExportCanvas.create(owner, project);
        var entry = rehearsal.inspect(project, seed("candidate/content.md", "撤销中"));
        try (var writer = bean(DataSource.class).getConnection()) {
            writer.setAutoCommit(false);
            try (var bind = writer.prepareStatement("""
                    INSERT INTO canvas_text_binding(file_id,node_id,role,document_id)
                    VALUES(?, 'previous', 'textPath', ?)
                    """)) {
                bind.setString(1, canvas.fileId());
                bind.setString(2, entry.file());
                assertThat(bind.executeUpdate()).isOne();
            }
            var releasing = CompletableFuture.runAsync(() -> rehearsal.release(List.of(entry)));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!db.queryForObject("""
                    SELECT EXISTS (SELECT FROM pg_locks WHERE relation='canvas_text_binding'::regclass
                        AND database=(SELECT oid FROM pg_database WHERE datname=current_database())
                        AND mode='ShareLock' AND NOT granted)
                    """, Boolean.class)) {
                assertThat(releasing).isNotDone();
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(15);
            }
            writer.commit();
            assertThatThrownBy(() -> releasing.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
        }
        assertThat(rehearsal.inspect(project, entry.file())).isEqualTo(entry);
        assertThat(storage.exists(entry.key())).isTrue();
    }

    @Test
    void historicalRowDriftOrAnotherProjectCancelsTheWholeBatch() throws Exception {
        var id = seed("stale/content.md", "旧计划");
        seed("stale/content.md", "新进度");
        var stale = rehearsal.inspect(project, id);
        var other = rehearsal.inspect(project, seed("rollback/content.md", "成组复核"));
        assertThatThrownBy(() -> rehearsal.inspect(project + 1, id)).isInstanceOf(IllegalStateException.class);
        db.update("UPDATE workspace_file_revision SET id=DEFAULT WHERE id=?", stale.versions().getFirst().rowId());
        assertThatThrownBy(() -> rehearsal.release(List.of(other, stale))).isInstanceOf(IllegalStateException.class);
        assertThat(rehearsal.inspect(project, other.file())).isEqualTo(other);
        assertThat(rehearsal.inspect(project, id).versions()).hasSize(2);
        var guard = bean(CompositionInputGuard.class);
        new TransactionTemplate(bean(PlatformTransactionManager.class)).executeWithoutResult(tx -> {
            rehearsal.release(List.of(other));
            guard.cleanupEligibleObjects();
            assertThat(storage.exists(other.key())).isTrue();
            tx.setRollbackOnly();
        });
        guard.cleanupEligibleObjects();
        assertThat(rehearsal.inspect(project, other.file())).isEqualTo(other);
        assertThat(storage.exists(other.key())).isTrue();
    }

    @Test
    void sharedBytesAreReleasedOnlyAfterTheLastReference() throws Exception {
        var first = rehearsal.inspect(project, seed("shared/content.md", "共用对象"));
        var second = rehearsal.seedSharedDocument(first, "another/content.md");
        var guard = bean(CompositionInputGuard.class);
        rehearsal.release(List.of(first));
        guard.cleanupEligibleObjects();
        assertThat(storage.exists(first.key())).isTrue();
        assertThat(rehearsal.inspect(project, second.file())).isEqualTo(second);
        rehearsal.release(List.of(second));
        guard.cleanupEligibleObjects();
        assertThat(storage.exists(first.key())).isFalse();
    }

    @Test
    void samePathReplacementAndMismatchedRevisionOwnerAreNeverApprovedByName() throws Exception {
        String path = "recreated/content.md";
        var gone = rehearsal.inspect(project, seed(path, "已删除"));
        db.update("UPDATE workspace_file SET deleted_at=now() WHERE project_id=? AND id=?", project, gone.file());
        var created = rehearsal.inspect(project, seed(path, "新身份"));
        assertThat(created.file()).isNotEqualTo(gone.file());
        assertThatThrownBy(() -> rehearsal.release(List.of(gone))).isInstanceOf(IllegalStateException.class);
        assertThat(rehearsal.inspect(project, created.file())).isEqualTo(created);

        long other = ok(owner.request("POST", "/api/workspaces/projects", Map.of("name", "另一项目"))).get("id").asLong();
        db.update("UPDATE workspace_file_revision SET project_id=? WHERE id=?",
                other, created.versions().getFirst().rowId());
        var mismatched = rehearsal.inspect(project, created.file());
        assertThatThrownBy(() -> rehearsal.release(List.of(mismatched))).isInstanceOf(IllegalStateException.class);
        assertThat(rehearsal.inspect(project, created.file())).isEqualTo(mismatched);
        assertThat(storage.exists(gone.key())).isTrue();
        assertThat(storage.exists(created.key())).isTrue();
    }

    @Test
    void failedRemoteDeleteLeavesADurableRetryAndNoPartialDatabaseRelease() throws Exception {
        var entry = rehearsal.inspect(project, seed("retry/content.md", "延迟释放"));
        rehearsal.release(List.of(entry));
        var failed = new AtomicBoolean();
        var unavailable = (ObjectStorage) java.lang.reflect.Proxy.newProxyInstance(
                ObjectStorage.class.getClassLoader(), new Class<?>[]{ObjectStorage.class}, (proxy, method, args) -> {
                    if ("delete".equals(method.getName()) && entry.key().equals(args[0])) {
                        failed.set(true);
                        throw new IllegalStateException("演练首次清理失败");
                    }
                    return method.invoke(storage, args);
                });
        new CompositionInputGuard(bean(NamedParameterJdbcTemplate.class), unavailable, bean(PlatformTransactionManager.class))
                .cleanupEligibleObjects();
        assertThat(failed).isTrue();
        assertThat(db.queryForObject("SELECT count(*) FROM workspace_file WHERE id=?", Long.class, entry.file())).isZero();
        assertThat(storage.exists(entry.key())).isTrue();
        String queued = "SELECT count(*) FROM asset_stale_object WHERE object_key=?";
        assertThat(db.queryForObject(queued, Integer.class, entry.key())).isOne();
        bean(CompositionInputGuard.class).cleanupEligibleObjects();
        assertThat(db.queryForObject(queued, Integer.class, entry.key())).isZero();
        assertThat(storage.exists(entry.key())).isFalse();
    }
}
