package com.zhku.knowledge.testing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestEvidenceDirsTest {
    @TempDir
    Path tempDir;

    @Test
    void explicitDirectoryCreatesMissingParentsAndIgnoresScratch() throws Exception {
        Path explicit = tempDir.resolve("nested/explicit-evidence");
        Path scratch = tempDir.resolve("unused-scratch");
        withProperties(explicit.toString(), scratch.toString(), () -> {
            Path resolved = TestEvidenceDirs.resolveOfflineDiagnosticDir();
            assertThat(resolved).isEqualTo(explicit.toAbsolutePath().normalize()).isDirectory();
            assertThat(scratch).doesNotExist();
        });
    }

    @Test
    void explicitBlankDirectoryThrowsClearError() throws Exception {
        Path scratch = tempDir.resolve("scratch");
        withProperties("   ", scratch.toString(), () -> {
            assertThatThrownBy(TestEvidenceDirs::resolveOfflineDiagnosticDir)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(TestEvidenceDirs.EXPLICIT_PROPERTY);
            assertThat(scratch).doesNotExist();
        });
        withProperties("", scratch.toString(), () ->
                assertThatThrownBy(TestEvidenceDirs::resolveOfflineDiagnosticDir)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining(TestEvidenceDirs.EXPLICIT_PROPERTY));
    }

    @Test
    void explicitRegularFilePathFailsAtPointOfUse() throws Exception {
        Path file = Files.writeString(tempDir.resolve("not-a-directory"), "occupied");
        withProperties(file.toString(), null, () ->
                assertThatThrownBy(TestEvidenceDirs::resolveOfflineDiagnosticDir)
                        .isInstanceOf(IOException.class));
    }

    @Test
    void unsetExplicitDirectoryFallsBackToScratchDirectory() throws Exception {
        Path scratch = tempDir.resolve("nested/scratch-evidence");
        withProperties(null, scratch.toString(), () -> {
            Path resolved = TestEvidenceDirs.resolveOfflineDiagnosticDir();
            assertThat(resolved).isEqualTo(scratch.toAbsolutePath().normalize()).isDirectory();
        });
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws Exception;
    }

    private static void withProperties(String explicit, String scratch, ThrowingAction action) throws Exception {
        String previousExplicit = System.getProperty(TestEvidenceDirs.EXPLICIT_PROPERTY);
        String previousScratch = System.getProperty(TestEvidenceDirs.SCRATCH_PROPERTY);
        try {
            setOrClear(TestEvidenceDirs.EXPLICIT_PROPERTY, explicit);
            setOrClear(TestEvidenceDirs.SCRATCH_PROPERTY, scratch);
            action.run();
        } finally {
            setOrClear(TestEvidenceDirs.EXPLICIT_PROPERTY, previousExplicit);
            setOrClear(TestEvidenceDirs.SCRATCH_PROPERTY, previousScratch);
        }
    }

    private static void setOrClear(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
