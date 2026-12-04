package com.example.server.service.source;

import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BoundedSourceExecutorTest {
    @TempDir Path root;

    @Test
    void bindMountIsUsedWhenNoTaskVolumeIsConfigured() throws Exception {
        Path taskDir = Files.createDirectories(root.resolve("url-imports/task-1"));
        BoundedSourceExecutor executor = new BoundedSourceExecutor(new SourceProperties());

        String mount = executor.taskMount(taskDir.toRealPath(), "DOWNLOAD");

        assertEquals("type=bind,source=" + taskDir.toRealPath() + ",target=/task", mount);
    }

    @Test
    void namedVolumeSubpathIsResolvedStrictlyInsideMountRoot() throws Exception {
        Path mountRoot = Files.createDirectories(root.resolve("source-tasks"));
        Path taskDir = Files.createDirectories(mountRoot.resolve("url-imports/op-42"));
        Path outside = Files.createDirectories(root.resolve("outside"));
        SourceProperties properties = new SourceProperties();
        properties.setTaskVolume("frameread-source-tasks");
        properties.setTaskVolumeMount(mountRoot.toString());
        properties.validate();
        BoundedSourceExecutor executor = new BoundedSourceExecutor(properties);

        assertEquals("type=volume,source=frameread-source-tasks,target=/task,volume-subpath=url-imports/op-42",
                executor.taskMount(taskDir.toRealPath(), "DOWNLOAD"));
        assertThrows(SourceException.class, () -> executor.taskMount(mountRoot.toRealPath(), "DOWNLOAD"));
        assertThrows(SourceException.class, () -> executor.taskMount(outside.toRealPath(), "DOWNLOAD"));
    }

    @Test
    void partialOrInvalidTaskVolumeMappingFailsValidation() {
        SourceProperties missingMount = new SourceProperties();
        missingMount.setTaskVolume("frameread-source-tasks");
        assertThrows(IllegalArgumentException.class, missingMount::validate);

        SourceProperties invalidName = new SourceProperties();
        invalidName.setTaskVolume("bad,volume");
        invalidName.setTaskVolumeMount("/tmp/tasks");
        assertThrows(IllegalArgumentException.class, invalidName::validate);
    }
}
