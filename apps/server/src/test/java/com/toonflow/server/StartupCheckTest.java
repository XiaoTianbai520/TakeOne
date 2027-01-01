package com.toonflow.server;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.service.settings.SettingsService;
import com.toonflow.server.storage.StorageProperties;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.Configuration;
import org.junit.jupiter.api.Test;

class StartupCheckTest {
    @Test
    void persistedLibrarySearchScopesMustBeReportedBeforeDeployment() {
        var settings = new ObjectMapper().createObjectNode();
        settings.putObject("personalization").putObject("assetSearch").put("scope", "project");
        var error = assertThrows(com.toonflow.server.common.BusinessException.class,
                () -> SettingsService.validatePersisted(settings));
        assertTrue(error.getMessage().contains("personalization.assetSearch"));
        assertTrue(settings.at("/personalization/assetSearch").isObject());
    }

    @Test
    void jarsAndDevelopmentLaunchersDefaultToValidation() {
        var release = new String[]{"--takeone-release=" + "a".repeat(40)};
        assertFalse(ToonflowServerApplication.releaseStartup(new String[0], false));
        assertFalse(ToonflowServerApplication.releaseStartup(new String[]{"--takeone-release=bad"}, false));
        assertFalse(ToonflowServerApplication.releaseStartup(release, true));
        assertTrue(ToonflowServerApplication.releaseStartup(release, false));
        assertThrows(IllegalArgumentException.class, () -> ToonflowServerApplication.main(
                new String[]{"--check-compat", "--debug"}));
        assertThrows(IllegalArgumentException.class, () -> ToonflowServerApplication.main(
                new String[]{"--check-release-data", "--check-compat"}));
    }

    @Test
    void automaticMigrationRequiresMatchingIsolatedDatabaseAndStorage() throws Exception {
        var flyway = mock(Flyway.class);
        var config = mock(Configuration.class);
        var db = mock(DataSource.class);
        var connection = mock(Connection.class);
        var metadata = mock(DatabaseMetaData.class);
        when(flyway.getConfiguration()).thenReturn(config);
        when(flyway.validateWithResult()).thenThrow(new IllegalStateException("只校验"));
        when(config.getDataSource()).thenReturn(db);
        when(config.getDefaultSchema()).thenReturn("dev_example");
        when(config.getSchemas()).thenReturn(new String[]{"dev_example"});
        when(db.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(connection.getSchema()).thenReturn("dev_example");
        when(metadata.getURL()).thenReturn("jdbc:postgresql://192.168.1.102:5432/TakeOne?currentSchema=dev_example");
        var storage = new StorageProperties();
        var guard = new StartupCheck().localGuard(storage, db);
        storage.setKeyPrefix("dev/dev_example/");
        assertThrows(IllegalStateException.class, () -> guard.migrate(flyway));
        storage.setManageBucket(false);
        storage.setKeyPrefix("dev/dev_other/");
        assertThrows(IllegalStateException.class, () -> guard.migrate(flyway));
        storage.setKeyPrefix("dev/dev_example/");
        when(connection.getSchema()).thenReturn("public");
        assertThrows(IllegalStateException.class, () -> guard.migrate(flyway));
        verify(flyway, never()).migrate();
        when(connection.getSchema()).thenReturn("dev_example");
        guard.migrate(flyway);
        verify(flyway).migrate();
    }

    @Test
    void invalidTemplatesAndModelsAreRejectedWithoutCallingProviders() {
        var json = new ObjectMapper();
        var models = json.createArrayNode();
        String template = """
                {"id":"demo","baseUrl":"https://example.invalid","endpoints":{"image":{"path":"/image"}}}
                """;
        DeclarativeMediaProviderEngine.validateStored(json, template, models);
        for (var invalid : java.util.List.of("[", "{}", template.replace("https://example.invalid", "bad"),
                template.replace("endpoints", "unknown"), template.replace("path", "inputFormat"))) {
            assertThrows(RuntimeException.class, () -> DeclarativeMediaProviderEngine.validateStored(json, invalid, models));
        }
        models.addObject();
        assertThrows(RuntimeException.class, () -> DeclarativeMediaProviderEngine.validateStored(json, template, models));
    }
}
