package com.soulz3r.nvim;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

public final class RuntimeManagerTest {
    private static int assertions;

    public static void main(String[] args) throws Exception {
        testNameValidation();
        testInitializationAndEnvironment();
        testTermuxAppDataEnvironment();
        testLegacyMigration();
        testMigrationCollision();
        testCorruptActiveId();
        testMissingActiveSystemFailsClosed();
        testActivePointerDirectoryFailsClosed();
        testCorruptMetadata();
        testInvalidMetadataTimestamp();
        testConcurrentInitialization();
        System.out.println("RuntimeManager: " + assertions + " assertions passed");
    }

    private static void testNameValidation() throws Exception {
        equal("Personal", RuntimeManager.validateDisplayName(" Personal "));
        expectIOException(() -> RuntimeManager.validateDisplayName(null));
        expectIOException(() -> RuntimeManager.validateDisplayName(" "));
        expectIOException(() -> RuntimeManager.validateDisplayName("a/b"));
        expectIOException(() -> RuntimeManager.validateDisplayName("a\\b"));
        expectIOException(() -> RuntimeManager.validateDisplayName("bad\nname"));
        expectIOException(() -> RuntimeManager.validateDisplayName(repeat('x', 49)));
    }

    private static void testInitializationAndEnvironment() throws Exception {
        Path root = Files.createTempDirectory("runtime-init-");
        try {
            RuntimeManager.SystemEnvironment system =
                    new RuntimeManager(root.toFile()).prepareActiveSystem("Personal");
            equal("system-001", system.id);
            equal("Personal", system.displayName);
            check(new File(system.prefixDirectory, "bin").isDirectory());
            check(system.homeDirectory.isDirectory());
            check(system.temporaryDirectory.isDirectory());
            equal("Personal", new RuntimeManager(root.toFile())
                    .prepareActiveSystem("Ignored").displayName);

            Map<String,String> environment = parse(system.buildProcessEnvironment(
                    root.resolve("nvim/runtime").toString(),
                    root.resolve("clipboard").toString()));
            equal(system.prefixDirectory.getAbsolutePath(), environment.get("PREFIX"));
            equal(system.homeDirectory.getAbsolutePath(), environment.get("HOME"));
            equal(system.homeDirectory.getAbsolutePath(), environment.get("PWD"));
            equal(new File(system.prefixDirectory, "bin").getAbsolutePath(),
                    environment.get("PATH"));
            equal(root.getParent().toFile().getAbsolutePath(),
                    environment.get("TERMUX_APP__DATA_DIR"));
            check(!environment.containsKey("TERMUX_APP__LEGACY_DATA_DIR"));
            equal("/system/bin/sh", environment.get("SHELL"));
            equal("", environment.get("LD_PRELOAD"));
            equal("", environment.get("LD_LIBRARY_PATH"));

            File bash = new File(system.prefixDirectory, "bin/bash");
            File exec = new File(system.prefixDirectory, "lib/libtermux-exec-ld-preload.so");
            check(bash.createNewFile());
            check(exec.createNewFile());
            environment = parse(system.buildProcessEnvironment(
                    root.resolve("runtime").toString(), root.resolve("clipboard").toString()));
            equal(bash.getAbsolutePath(), environment.get("SHELL"));
            equal(exec.getAbsolutePath(), environment.get("LD_PRELOAD"));
            expectIOException(() -> system.buildProcessEnvironment("relative", "/clipboard"));
        } finally {
            deleteTree(root);
        }
    }

    private static void testTermuxAppDataEnvironment() throws Exception {
        Path root = Files.createTempDirectory("runtime-app-data-");
        try {
            Path files = Files.createDirectories(root.resolve("files"));
            Path legacy = Files.createDirectories(root.resolve("legacy"));
            RuntimeManager.SystemEnvironment system = new RuntimeManager(
                    files.toFile(), root.toString(), legacy.toString())
                    .prepareActiveSystem("Personal");
            Map<String,String> environment = parse(system.buildProcessEnvironment(
                    root.resolve("runtime").toString(),
                    root.resolve("clipboard").toString()));
            equal(root.toString(), environment.get("TERMUX_APP__DATA_DIR"));
            equal(legacy.toString(), environment.get("TERMUX_APP__LEGACY_DATA_DIR"));
        } finally {
            deleteTree(root);
        }
    }

    private static void testLegacyMigration() throws Exception {
        Path root = Files.createTempDirectory("runtime-migrate-");
        try {
            Path file = Files.createDirectories(root.resolve("home/.config/nvim"))
                    .resolve("init.lua");
            Files.write(file, "return true".getBytes(StandardCharsets.UTF_8));
            RuntimeManager.SystemEnvironment system =
                    new RuntimeManager(root.toFile()).prepareActiveSystem("Migrated");
            check(Files.isRegularFile(system.homeDirectory.toPath()
                    .resolve(".config/nvim/init.lua")));
            check(!Files.exists(root.resolve("home")));
        } finally {
            deleteTree(root);
        }
    }

    private static void testMigrationCollision() throws Exception {
        Path root = Files.createTempDirectory("runtime-collision-");
        try {
            Path oldFile = Files.createDirectories(root.resolve("home")).resolve("old");
            Path newFile = Files.createDirectories(
                    root.resolve("systems/system-001/home")).resolve("new");
            Files.write(oldFile, new byte[] {1});
            Files.write(newFile, new byte[] {2});
            expectIOException(() ->
                    new RuntimeManager(root.toFile()).prepareActiveSystem("Personal"));
            check(Files.exists(oldFile));
            check(Files.exists(newFile));
        } finally {
            deleteTree(root);
        }
    }

    private static void testCorruptActiveId() throws Exception {
        Path root = Files.createTempDirectory("runtime-active-");
        try {
            Path systems = Files.createDirectories(root.resolve("systems"));
            Files.write(systems.resolve("active-system"),
                    "../../outside".getBytes(StandardCharsets.UTF_8));
            expectIOException(() ->
                    new RuntimeManager(root.toFile()).prepareActiveSystem("Personal"));
        } finally {
            deleteTree(root);
        }
    }

    private static void testMissingActiveSystemFailsClosed() throws Exception {
        Path root = Files.createTempDirectory("runtime-missing-active-");
        try {
            Path systems = Files.createDirectories(root.resolve("systems"));
            Files.write(systems.resolve("active-system"),
                    "system-001\n".getBytes(StandardCharsets.UTF_8));
            expectIOException(() ->
                    new RuntimeManager(root.toFile()).prepareActiveSystem("Personal"));
            check(!Files.exists(systems.resolve("system-001")));
        } finally {
            deleteTree(root);
        }
    }

    private static void testActivePointerDirectoryFailsClosed() throws Exception {
        Path root = Files.createTempDirectory("runtime-active-dir-");
        try {
            Files.createDirectories(root.resolve("systems/active-system"));
            expectIOException(() ->
                    new RuntimeManager(root.toFile()).prepareActiveSystem("Personal"));
        } finally {
            deleteTree(root);
        }
    }

    private static void testInvalidMetadataTimestamp() throws Exception {
        Path root = Files.createTempDirectory("runtime-timestamp-");
        try {
            Path metadata = Files.createDirectories(
                    root.resolve("systems/system-001/metadata")).resolve("system.json");
            Files.write(root.resolve("systems/active-system"),
                    "system-001\n".getBytes(StandardCharsets.UTF_8));
            String json = "{\"schemaVersion\":1,\"id\":\"system-001\","
                    + "\"displayName\":\"Personal\",\"createdAt\":0,"
                    + "\"updatedAt\":1}";
            Files.write(metadata, json.getBytes(StandardCharsets.UTF_8));
            expectIOException(() ->
                    new RuntimeManager(root.toFile()).prepareActiveSystem("Personal"));
        } finally {
            deleteTree(root);
        }
    }

    private static void testCorruptMetadata() throws Exception {
        Path root = Files.createTempDirectory("runtime-metadata-");
        try {
            Path metadata = Files.createDirectories(
                    root.resolve("systems/system-001/metadata")).resolve("system.json");
            Files.write(root.resolve("systems/active-system"),
                    "system-001\n".getBytes(StandardCharsets.UTF_8));
            Files.write(metadata, "{broken".getBytes(StandardCharsets.UTF_8));
            expectIOException(() ->
                    new RuntimeManager(root.toFile()).prepareActiveSystem("Personal"));
        } finally {
            deleteTree(root);
        }
    }

    private static void testConcurrentInitialization() throws Exception {
        Path root = Files.createTempDirectory("runtime-concurrent-");
        try {
            CountDownLatch start = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Runnable task = () -> {
                try {
                    start.await();
                    new RuntimeManager(root.toFile()).prepareActiveSystem("Concurrent");
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            };
            Thread first = new Thread(task);
            Thread second = new Thread(task);
            first.start();
            second.start();
            start.countDown();
            first.join();
            second.join();
            if (failure.get() != null) {
                throw new AssertionError("Concurrent initialization failed", failure.get());
            }
            RuntimeManager.SystemEnvironment system =
                    new RuntimeManager(root.toFile()).prepareActiveSystem("Ignored");
            equal("system-001", system.id);
            equal("Concurrent", system.displayName);
        } finally {
            deleteTree(root);
        }
    }

    private static Map<String,String> parse(String[] entries) {
        Map<String,String> result = new HashMap<>();
        for (String entry : entries) {
            int separator = entry.indexOf('=');
            check(separator > 0);
            check(result.put(entry.substring(0, separator),
                    entry.substring(separator + 1)) == null);
        }
        return result;
    }

    private static void expectIOException(ThrowingRunnable action) throws Exception {
        try {
            action.run();
            throw new AssertionError("Expected IOException");
        } catch (IOException expected) {
            assertions++;
        }
    }

    private static void equal(Object expected, Object actual) {
        assertions++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("Expected <" + expected + "> but got <" + actual + ">");
        }
    }

    private static void check(boolean condition) {
        assertions++;
        if (!condition) throw new AssertionError("Assertion failed");
    }

    private static String repeat(char character, int count) {
        StringBuilder value = new StringBuilder(count);
        for (int index = 0; index < count; index++) value.append(character);
        return value.toString();
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted((left, right) -> right.compareTo(left)).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException error) {
                    throw new RuntimeException(error);
                }
            });
        } catch (RuntimeException error) {
            if (error.getCause() instanceof IOException) throw (IOException) error.getCause();
            throw error;
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
