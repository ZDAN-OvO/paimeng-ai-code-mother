package com.zdan.paimengaicodemother.source;

import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledOnOs(OS.LINUX)
class ReleaseVolumeTest {
    @TempDir
    Path workspace;

    @Test
    void keepsTheOldReleaseReadableThroughAnAtomicSwitchAndReplaysTheSameRelease() throws IOException {
        var properties = new WorkspaceProperties(workspace.toString(), "output", "staging", "deploy", "screenshots");
        var volume = new ReleaseVolume(properties);
        Path artifact = Files.createDirectory(workspace.resolve("artifact"));
        Path entry = Files.writeString(artifact.resolve("index.html"), "旧页面");
        UUID oldRelease = UUID.randomUUID();
        UUID newRelease = UUID.randomUUID();

        var manifest = volume.stage("aBc123", oldRelease, artifact);
        assertThat(volume.stage("aBc123", oldRelease, artifact)).isEqualTo(manifest);
        volume.activate("aBc123", null, oldRelease);
        Files.writeString(entry, "新页面");
        assertThatThrownBy(() -> volume.stage("aBc123", oldRelease, artifact)).isInstanceOf(IOException.class);
        volume.stage("aBc123", newRelease, artifact);
        assertThat(volume.current("aBc123")).contains(oldRelease);
        assertThatThrownBy(() -> volume.activate("aBc123", null, newRelease)).isInstanceOf(IOException.class);
        volume.activate("aBc123", oldRelease, newRelease);
        volume.activate("aBc123", oldRelease, newRelease);
        assertThat(volume.current("aBc123")).contains(newRelease);
        assertThat(Files.readString(volume.directory("aBc123", oldRelease).resolve("index.html"))).isEqualTo("旧页面");
        assertThat(Files.readString(volume.directory("aBc123", newRelease).resolve("index.html"))).isEqualTo("新页面");

        volume.disable("aBc123");
        assertThatThrownBy(() -> volume.activate("aBc123", newRelease, oldRelease)).isInstanceOf(IOException.class);
    }
}
