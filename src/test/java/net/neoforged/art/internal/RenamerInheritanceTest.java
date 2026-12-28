/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.art.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.objectweb.asm.Opcodes.ACC_PRIVATE;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.RETURN;
import static org.objectweb.asm.Opcodes.V1_8;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

import net.neoforged.art.api.Renamer;
import net.neoforged.art.api.Transformer;
import net.neoforged.srgutils.IMappingFile;

class RenamerInheritanceTest {
    public interface Contract {
        int value();
    }

    public interface Left extends Contract {
    }

    public interface Right extends Contract {
    }

    public static class Base {
        public int value() {
            return 21;
        }
    }

    public static class Child extends Base implements Left, Right {
        public int call() {
            return value() + ((Contract) this).value();
        }
    }

    private static Transformer.Entry entry(Class<?> type) throws IOException {
        String name = Type.getInternalName(type) + ".class";
        try (InputStream input = type.getResourceAsStream("/" + name)) {
            ClassWriter writer = new ClassWriter(0);
            new ClassReader(input).accept(writer, 0);
            return Transformer.ClassEntry.create(name, 0L, writer.toByteArray());
        }
    }

    private static Transformer.Factory mappings() throws IOException {
        String contract = Type.getInternalName(Contract.class);
        String text = "tsrg2 source target\n" + contract + " " + contract + "\n\tvalue ()I renamed\n";
        return Transformer.renamerFactory(
                IMappingFile.load(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8))), false);
    }

    @Test
    void linksSuperclassAndDiamondBeforeWritingAnyClass() throws Exception {
        List<Transformer.Entry> classes = new ArrayList<>(Arrays.asList(entry(Base.class), entry(Contract.class),
                entry(Left.class), entry(Right.class), entry(Child.class)));
        for (int threads : new int[]{1, 4}) {
            try (Renamer renamer = Renamer.builder().threads(threads).add(mappings()).build()) {
                assertCalls(renamer.run(classes));
                Collections.reverse(classes);
                assertCalls(renamer.run(classes));
                // A second input without the interface must not inherit the first run's forced name.
                List<Transformer.Entry> base = renamer.run(Collections.singletonList(entry(Base.class)));
                Class<?> plain = new OutputLoader(base).loadClass(Base.class.getName());
                assertEquals(21, plain.getMethod("value").invoke(plain.getConstructor().newInstance()));
            }
        }
    }

    @Test
    void packagePrivateMethodInAnotherPackageIsNotAnOverride() throws Exception {
        ClassWriter base = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        base.visit(V1_8, ACC_PUBLIC, "a/Base", null, "java/lang/Object", null);
        addVoidMethod(base, 0, "m");
        addVoidMethod(base, ACC_PRIVATE, "n");
        ClassWriter child = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        child.visit(V1_8, ACC_PUBLIC, "b/Child", null, "a/Base", null);
        addVoidMethod(child, ACC_PUBLIC, "m");

        String text = "tsrg2 source target\nb/Child b/Child\n\tm ()V n\n";
        try (Renamer renamer = Renamer.builder().threads(2).add(Transformer.renamerFactory(
                IMappingFile.load(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8))), false)).build()) {
            List<Transformer.Entry> output = renamer.run(Arrays.asList(
                    Transformer.ClassEntry.create("a/Base.class", 0, base.toByteArray()),
                    Transformer.ClassEntry.create("b/Child.class", 0, child.toByteArray())));
            OutputLoader loader = new OutputLoader(output);
            Class<?> parent = loader.loadClass("a.Base");
            assertEquals(0, parent.getDeclaredMethod("m").getModifiers());
            assertEquals(ACC_PRIVATE, parent.getDeclaredMethod("n").getModifiers());
            assertEquals(ACC_PUBLIC, loader.loadClass("b.Child").getDeclaredMethod("n").getModifiers());
        }
    }

    private static void addVoidMethod(ClassWriter writer, int access, String name) {
        MethodVisitor method = writer.visitMethod(access, name, "()V", null, null);
        method.visitCode();
        method.visitInsn(RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    @Test
    void retriesLibrarySetupAfterReplacingABrokenArchive(@TempDir Path dir) throws Exception {
        Path first = dir.resolve("first.jar");
        Path second = dir.resolve("second.jar");
        writeLibrary(first, Base.class);
        Files.write(second, new byte[]{1, 2, 3});
        try (Renamer renamer = Renamer.builder().lib(first).lib(second).add(mappings()).threads(1).build()) {
            List<Transformer.Entry> input = Arrays.asList(entry(Child.class), entry(Left.class), entry(Right.class));
            assertThrows(RuntimeException.class, () -> renamer.run(input));
            Files.delete(first);
            writeLibrary(first, Base.class);
            writeLibrary(second, Contract.class);
            List<Transformer.Entry> output = renamer.run(input);
            ClassReader child = new ClassReader(output.stream().filter(e -> e.getName().endsWith("$Child.class"))
                    .findFirst().get().getData());
            ClassNode node = new ClassNode();
            child.accept(node, 0);
            List<String> calls = node.methods.stream()
                    .filter(method -> method.name.equals("call"))
                    .flatMap(method -> Arrays.stream(method.instructions.toArray()))
                    .filter(MethodInsnNode.class::isInstance)
                    .map(instruction -> ((MethodInsnNode) instruction).name)
                    .collect(Collectors.toList());
            assertEquals(Arrays.asList("renamed", "renamed"), calls);
        }
    }

    private static void writeLibrary(Path path, Class<?> type) throws IOException {
        Transformer.Entry entry = entry(type);
        try (JarOutputStream zip = new JarOutputStream(Files.newOutputStream(path))) {
            zip.putNextEntry(new JarEntry(entry.getName()));
            zip.write(entry.getData());
        }
    }

    private static void assertCalls(List<Transformer.Entry> output) throws Exception {
        Class<?> child = new OutputLoader(output).loadClass(Child.class.getName());
        assertEquals(42, child.getMethod("call").invoke(child.getConstructor().newInstance()));
    }

    private static class OutputLoader extends ClassLoader {
        private final Map<String, byte[]> classes = new HashMap<>();

        OutputLoader(List<Transformer.Entry> entries) {
            super(null);
            for (Transformer.Entry entry : entries) {
                classes.put(((Transformer.ClassEntry) entry).getClassName().replace('/', '.'), entry.getData());
            }
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] data = classes.get(name);
            if (data == null)
                throw new ClassNotFoundException(name);
            return defineClass(name, data, 0, data.length);
        }
    }
}
