/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.art.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.objectweb.asm.Opcodes.ACC_ABSTRACT;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.V1_8;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;

import net.neoforged.art.api.ClassProvider;
import net.neoforged.srgutils.IMappingFile;

class EnhancedRemapperTest {
    private static final String MAPPINGS = "tsrg2 intermediary mojang\n"
            + "example/Base example/Parent\n"
            + "\tmethod_1 (Lexample/Base;)V accept\n"
            + "\tmethod_2 (Lexample/Base;)V accept\n";

    @Test
    void resolvesNamesWithoutLoadingAClass() throws IOException {
        try (ClassProvider provider = ClassProvider.builder().build()) {
            EnhancedRemapper remapper = remapper(provider);
            assertEquals("accept", remapper.mapMethodName("example/Base", "method_1", "(Lexample/Base;)V"));
        }
    }

    @Test
    void findsInheritedMethodsAndVisitsAbstractHeadersWithoutCollectingParameters() throws IOException {
        byte[] base = createClass("example/Base", "java/lang/Object");
        byte[] child = createClass("example/Child", "example/Base");
        try (ClassProvider provider = ClassProvider.builder()
                .addClass("example/Base", base)
                .addClass("example/Child", child)
                .build()) {
            EnhancedRemapper remapper = remapper(provider);
            assertEquals(2, remapper.findSourceMethods("example/Child", "accept", "(Lexample/Parent;)V").count());
            assertEquals(0, remapper.findSourceMethods("example/Child", "accept", "()V").count());

            ClassNode header = new ClassNode();
            new ClassReader(child).accept(remapper.createClassRemapper(header), ClassReader.SKIP_CODE);
            ClassProvider.IClassInfo info = ClassProvider.IClassInfo.fromClassNode(header);

            assertEquals("example/Parent", info.getSuper());
            assertTrue(info.getMethod("accept", "(Lexample/Parent;)V").isPresent());
        }
    }

    @Test
    void looksUpMembersWithoutLockingTheSharedClassName() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ClassProvider provider = ClassProvider.builder().build()) {
            EnhancedRemapper remapper = remapper(provider);
            String owner = "example/Base";

            // An independent remapper can own this monitor while waiting for our lookup.
            synchronized (owner) {
                Future<String> result = worker
                        .submit(() -> remapper.mapMethodName(owner, "method_1", "(Lexample/Base;)V"));
                assertEquals("accept", result.get(5, TimeUnit.SECONDS));
            }
        } finally {
            worker.shutdownNow();
        }
    }

    private static EnhancedRemapper remapper(ClassProvider provider) throws IOException {
        IMappingFile map = IMappingFile.load(new ByteArrayInputStream(MAPPINGS.getBytes(StandardCharsets.UTF_8)));
        return new EnhancedRemapper(provider, map, message -> {
        });
    }

    private static byte[] createClass(String name, String parent) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(V1_8, ACC_PUBLIC | ACC_ABSTRACT, name, null, parent, null);
        writer.visitMethod(ACC_PUBLIC | ACC_ABSTRACT, "method_1", "(Lexample/Base;)V", null, null).visitEnd();
        if (name.equals("example/Base")) {
            writer.visitMethod(ACC_PUBLIC | ACC_ABSTRACT, "method_2", "(Lexample/Base;)V", null, null).visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }
}
