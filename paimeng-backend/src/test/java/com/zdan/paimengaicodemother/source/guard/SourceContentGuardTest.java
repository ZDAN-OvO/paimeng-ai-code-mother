package com.zdan.paimengaicodemother.source.guard;

import com.zdan.paimengaicodemother.config.ChatImageProperties;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SourceContentGuardTest {
    private final SourceContentGuard guard = new SourceContentGuard(new ChatImageProperties("fixture-private", 900));

    @Test
    void rejectsLiteralCredentialsWithoutReturningContent() {
        assertThat(check("const apiKey = 'fixture-value';")).contains(SourceContentGuard.Category.CREDENTIAL);
        assertThat(check("-----BEGIN PRIVATE KEY-----")).contains(SourceContentGuard.Category.CREDENTIAL);
        assertThat(check("postgresql://fixture:sample@localhost/fixture"))
                .contains(SourceContentGuard.Category.CREDENTIAL);
    }

    @Test
    void rejectsPrivateImagesAndKeepsOrdinaryReferences() {
        assertThat(check("<img src=\"https://fixture-private.cos.example.test/image\">"))
                .contains(SourceContentGuard.Category.PRIVATE_IMAGE);
        assertThat(check("const apiKey = process.env.API_KEY; <img src=\"/public-assets/example.png\">"))
                .isEmpty();
    }

    private Optional<SourceContentGuard.Category> check(String source) {
        return guard.check(source.getBytes(StandardCharsets.UTF_8));
    }
}
