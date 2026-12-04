package com.zdan.paimengaicodemother.source.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zdan.paimengaicodemother.config.ChatImageProperties;
import com.zdan.paimengaicodemother.source.guard.SourceContentGuard;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LegacySourceMigrationContractTest {
    @Test
    void requiresBothSqlFilesBeforeOpeningInfrastructure() {
        assertThatThrownBy(() -> LegacySourceMigrationCommand.run(new String[] {
                "apply", "test", "inventory.json", "evidence", "14_java_source_migration.sql"
        }, Map.of())).isInstanceOf(IOException.class).hasMessageContaining("<sql14> <sql15>");
    }

    @Test
    void oldSourcePathValidationUsesManagedSourcePolicy() throws Exception {
        var files = new LegacySourceFiles(new SourceContentGuard(new ChatImageProperties("", 900)), new ObjectMapper());
        files.checkPath("src/首页.vue");
        for (String invalid : new String[] {"../index.html", "/index.html", "src\\index.html", "src/.git/config",
                "src/.env", "src/key.pem", "src/con.txt", "src/dist/file.js"}) {
            assertThatThrownBy(() -> files.checkPath(invalid)).isInstanceOf(IOException.class)
                    .hasMessageContaining("受平台保护");
        }
    }

    @Test
    void inventoryDigestIsLowercaseSha256OfOriginalBytes() {
        assertThat(LegacySourceFiles.sha256("abc".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }
}
