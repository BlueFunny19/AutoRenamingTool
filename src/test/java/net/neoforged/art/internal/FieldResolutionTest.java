/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 * Modified for NeoForge 26.3 by BlueFunny and OpenAI Codex on 2026-12-29.
 */

package net.neoforged.art.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.objectweb.asm.Opcodes.ACC_ABSTRACT;
import static org.objectweb.asm.Opcodes.ACC_FINAL;
import static org.objectweb.asm.Opcodes.ACC_INTERFACE;
import static org.objectweb.asm.Opcodes.ACC_PRIVATE;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ACC_STATIC;
import static org.objectweb.asm.Opcodes.GETSTATIC;
import static org.objectweb.asm.Opcodes.POP;
import static org.objectweb.asm.Opcodes.POP2;
import static org.objectweb.asm.Opcodes.RETURN;
import static org.objectweb.asm.Opcodes.V1_8;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;

import net.neoforged.art.Main;
import net.neoforged.art.api.ClassProvider;
import net.neoforged.art.api.ClassProvider.IClassInfo;
import net.neoforged.art.api.Renamer;
import net.neoforged.art.api.Transformer;
import net.neoforged.srgutils.IMappingFile;

class FieldResolutionTest {
    private static final String OWNER = "example/Fields";
    private static final String MAPPED_OWNER = "example/MappedFields";
    private static final String OBJECT = "java/lang/Object";

    @Test
    void readsEveryBytecodeFieldRegardlessOfDeclarationOrder() throws IOException {
        for (boolean reverse : new boolean[]{false, true}) {
            try (ClassProvider provider = ClassProvider.builder().addClass(OWNER, fields(reverse)).build()) {
                assertFieldMetadata(provider.getClass(OWNER).get());
            }
        }
    }

    @Test
    void readsEveryReflectionField() throws IOException {
        byte[] data = fields(true);
        ClassLoader loader = new ClassLoader(null) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (!name.equals("example.Fields")) {
                    throw new ClassNotFoundException(name);
                }
                return defineClass(name, data, 0, data.length);
            }
        };
        try (ClassProvider provider = ClassProvider.fromClassLoader(loader)) {
            assertFieldMetadata(provider.getClass(OWNER).get());
        }
    }

    @Test
    void remapsEachTypedSignatureWithoutRenamingTheOther() throws IOException {
        byte[] data = fields(false);
        try (ClassProvider provider = ClassProvider.builder().addClass(OWNER, data).build()) {
            String ownerMapping = "example/Fields example/Fields\n";
            ClassNode count = remap(remapper(provider, ownerMapping + "\tvalue I count\n"), data);
            assertMappedFields(count, Arrays.asList("count:I", "value:J"));

            ClassNode ticks = remap(remapper(provider, ownerMapping + "\tvalue J ticks\n"), data);
            assertMappedFields(ticks, Arrays.asList("value:I", "ticks:J"));
        }
    }

    @Test
    void builderMapsBothTypedFieldsFromOneFileInEitherOrder(@TempDir Path dir) throws IOException {
        Path mapping = dir.resolve("fields.tsrg");
        for (boolean reverseOrder : new boolean[]{false, true}) {
            writeMappings(mapping, reverseOrder);
            Transformer.Entry input = Transformer.ClassEntry.create(OWNER + ".class", 0, fields(reverseOrder, true));
            try (Renamer renamer = Renamer.builder().threads(1).map(mapping.toFile()).build()) {
                List<Transformer.Entry> output = renamer.run(Collections.singletonList(input));
                assertEquals(MAPPED_OWNER + ".class", output.get(0).getName());
                ClassNode node = new ClassNode();
                new ClassReader(output.get(0).getData()).accept(node, 0);
                assertFileMappings(node, reverseOrder, "extra");
            }
        }
    }

    @Test
    void builderAppliesMappingFilesSequentially(@TempDir Path dir) throws IOException {
        Path first = writeMapping(dir.resolve("first.tsrg"),
                "tsrg2 source target\n" + OWNER + " " + MAPPED_OWNER + "\n\tvalue I count\n\tvalue J ticks\n");
        String finalOwner = "example/FinalFields";
        Path second = writeMapping(dir.resolve("second.tsrg"), "tsrg2 source target\n"
                + MAPPED_OWNER + " " + finalOwner + "\n\tcount I finalCount\n\tticks J finalTicks\n");
        Transformer.Entry input = Transformer.ClassEntry.create(OWNER + ".class", 0, fields(false));
        try (Renamer renamer = Renamer.builder().threads(1).map(first.toFile()).map(second.toFile()).build()) {
            Transformer.Entry output = renamer.run(Collections.singletonList(input)).get(0);
            assertEquals(finalOwner + ".class", output.getName());
            ClassNode node = new ClassNode();
            new ClassReader(output.getData()).accept(node, 0);
            assertEquals(finalOwner, node.name);
            assertMappedFields(node, Arrays.asList("finalCount:I", "finalTicks:J"));
        }
    }

    @Test
    void builderAppliesSequentialTypedMappingsWithoutRenamingOwners(@TempDir Path dir) throws IOException {
        String owner = "example/A";
        String childName = "example/B";
        Path first = writeMapping(dir.resolve("first.tsrg"),
                "tsrg2 source target\n" + owner + " " + owner + "\n\tvalue I count\n");
        Path second = writeMapping(dir.resolve("second.tsrg"),
                "tsrg2 source target\n" + owner + " " + owner + "\n\tcount I finalCount\n");
        ClassWriter base = classWriter(owner, OBJECT, ACC_PUBLIC);
        base.visitField(ACC_PUBLIC | ACC_STATIC, "value", "I", null, null).visitEnd();
        addFieldReads(base, owner, "value", "I");
        ClassWriter child = classWriter(childName, owner, ACC_PUBLIC);
        child.visitField(ACC_PUBLIC | ACC_STATIC, "count", "J", null, null).visitEnd();
        addFieldReads(child, childName, "value", "I", "count", "J");
        List<Transformer.Entry> input = Arrays.asList(
                Transformer.ClassEntry.create(owner + ".class", 0, base.toByteArray()),
                Transformer.ClassEntry.create(childName + ".class", 0, child.toByteArray()));

        try (Renamer renamer = Renamer.builder().threads(1).map(first.toFile()).map(second.toFile()).build()) {
            List<Transformer.Entry> output = renamer.run(input);
            assertEquals(Arrays.asList(owner + ".class", childName + ".class"),
                    output.stream().map(Transformer.Entry::getName).collect(Collectors.toList()));

            ClassNode mappedBase = new ClassNode();
            new ClassReader(output.get(0).getData()).accept(mappedBase, 0);
            assertEquals(owner, mappedBase.name);
            assertMappedFields(mappedBase, Collections.singletonList("finalCount:I"));
            FieldInsnNode read = (FieldInsnNode) mappedBase.methods.get(0).instructions.getFirst();
            assertEquals(GETSTATIC, read.getOpcode());
            assertEquals(owner, read.owner);

            ClassNode mappedChild = new ClassNode();
            new ClassReader(output.get(1).getData()).accept(mappedChild, 0);
            assertEquals(Collections.singletonList("count:J"), declarations(mappedChild));
            assertEquals(Arrays.asList("finalCount:I", "count:J"), fieldReferences(mappedChild));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void cliPreservesTinyFieldSignaturesInBothDirections(int version, @TempDir Path dir) throws IOException {
        String mappings;
        if (version == 1) {
            mappings = "v1\tsource\ttarget\nCLASS\t" + OWNER + "\t" + MAPPED_OWNER + "\n"
                    + "FIELD\t" + OWNER + "\tI\tvalue\tcount\n"
                    + "FIELD\t" + OWNER + "\tJ\tvalue\tticks\n";
        } else {
            mappings = "tiny\t2\t0\tsource\ttarget\tother\nc\t" + OWNER + "\t" + MAPPED_OWNER + "\texample/Other\n"
                    + "\tf\tI\tvalue\tcount\totherCount\n"
                    + "\t\tc\tDocuments the int field.\n"
                    + "\tf\tJ\tvalue\tticks\totherTicks\n";
        }
        Path mapping = writeMapping(dir.resolve("fields.tiny"), mappings);
        Path input = writeInputJar(dir.resolve("input.jar"), fields(false));
        Path mapped = dir.resolve("mapped.jar");
        runCli(input, mapped, false, mapping);
        assertMappedFields(readClass(mapped, MAPPED_OWNER), Arrays.asList("count:I", "ticks:J"));

        Path reversed = dir.resolve("reversed.jar");
        runCli(mapped, reversed, true, mapping);
        assertMappedFields(readClass(reversed, OWNER), Arrays.asList("value:I", "value:J"));
    }

    @Test
    void cliMergesAndReversesTypedFields(@TempDir Path dir) throws IOException {
        Path primary = dir.resolve("fields.tsrg");
        writeMappings(primary, false);
        Path extra = dir.resolve("extra.srg");
        Files.write(extra, ("CL: " + OWNER + " " + MAPPED_OWNER + "\n"
                + "FD: " + OWNER + "/value I " + MAPPED_OWNER + "/ignored I\n"
                + "FD: " + OWNER + "/extra " + MAPPED_OWNER + "/bonus\n").getBytes(StandardCharsets.UTF_8));

        Path input = writeInputJar(dir.resolve("input.jar"), fields(false, true));
        Path mapped = dir.resolve("mapped.jar");
        runCli(input, mapped, false, primary, extra);
        assertFileMappings(readClass(mapped, MAPPED_OWNER), false, "bonus");

        Path reversed = dir.resolve("reversed.jar");
        runCli(mapped, reversed, true, primary, extra);
        ClassNode node = readClass(reversed, OWNER);
        assertEquals(OWNER, node.name);
        assertEquals(Arrays.asList("value:I", "value:J", "ref:[Lexample/Type;", "plain:D", "extra:B"),
                declarations(node));
        assertEquals(Arrays.asList("value:I", "value:J"), fieldReferences(node));
        assertEquals("read", node.methods.get(0).name);
    }

    @Test
    void cliPreservesTypedXsrgFieldsAcrossSingleAndSplitInputs(@TempDir Path dir) throws IOException {
        String count = "FD: " + OWNER + "/value I " + MAPPED_OWNER + "/count I\n";
        String ticks = "FD: " + OWNER + "/value J " + MAPPED_OWNER + "/ticks J\n";
        Path both = Files.write(dir.resolve("both.xsrg"), (ticks + count).getBytes(StandardCharsets.UTF_8));
        Path first = Files.write(dir.resolve("first.xsrg"), count.getBytes(StandardCharsets.UTF_8));
        Path second = Files.write(dir.resolve("second.xsrg"), ticks.getBytes(StandardCharsets.UTF_8));
        Path input = writeInputJar(dir.resolve("input.jar"), fields(false));
        for (List<Path> mappings : Arrays.asList(Collections.singletonList(both), Arrays.asList(first, second))) {
            Path[] files = mappings.toArray(new Path[0]);
            Path mapped = dir.resolve(mappings.get(0).getFileName() + ".jar");
            runCli(input, mapped, false, files);
            assertMappedFields(readClass(mapped, MAPPED_OWNER), Arrays.asList("count:I", "ticks:J"));

            Path reversed = dir.resolve("reversed-" + mapped.getFileName());
            runCli(mapped, reversed, true, files);
            assertMappedFields(readClass(reversed, OWNER), Arrays.asList("value:I", "value:J"));
        }
    }

    @Test
    void cliReversesInlineCommentedXsrgAndSrgRowsWithoutRenamingExcludedSignatures(@TempDir Path dir)
            throws Exception {
        Path mapping = writeMapping(dir.resolve("mixed.xsrg"), "# Mixed typed and untyped field mappings\n"
                + "CL: " + OWNER + " " + MAPPED_OWNER + " # classes\n"
                + "FD: " + OWNER + "/value " + MAPPED_OWNER + "/shared # fallback\n"
                + "FD: " + OWNER + "/value I " + MAPPED_OWNER + "/count I  # exact\n");

        ClassWriter writer = classWriter(OWNER, OBJECT, ACC_PUBLIC);
        writer.visitField(ACC_PUBLIC | ACC_STATIC, "value", "I", null, null).visitEnd();
        writer.visitField(ACC_PUBLIC | ACC_STATIC, "value", "J", null, null).visitEnd();
        writer.visitField(ACC_PUBLIC | ACC_STATIC, "shared", "I", null, null).visitEnd();
        addFieldReads(writer, OWNER, "value", "I", "value", "J", "shared", "I");
        Path input = writeInputJar(dir.resolve("input.jar"), writer.toByteArray());

        Path mapped = dir.resolve("mapped.jar");
        runCli(input, mapped, false, mapping);
        assertMappedFields(readClass(mapped, MAPPED_OWNER), Arrays.asList("count:I", "shared:J", "shared:I"));

        Path reversed = dir.resolve("reversed.jar");
        runCli(mapped, reversed, true, mapping);
        assertMappedFields(readClass(reversed, OWNER), Arrays.asList("value:I", "value:J", "shared:I"));
        try (URLClassLoader loader = new URLClassLoader(new URL[]{reversed.toUri().toURL()}, null)) {
            loader.loadClass(OWNER.replace('/', '.')).getMethod("read").invoke(null);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\tfirst I value\n\tsecond I value\n",
            "\tfirst value\n\tsecond I value\n",
            "\tfirst value\n\tsecond value\n"
    })
    void cliRejectsAmbiguousInverseFieldMappings(String rows, @TempDir Path dir) throws IOException {
        Path input = writeInputJar(dir.resolve("input.jar"), fields(false));
        Path mapping = writeMapping(dir.resolve("fields.tsrg"),
                "tsrg2 source target\n" + OWNER + " " + OWNER + "\n" + rows);
        Path output = dir.resolve("output.jar");

        IOException failure = assertThrows(IOException.class, () -> runCli(input, output, true, mapping));
        assertTrue(failure.getMessage().contains("Ambiguous inverse field mapping for " + OWNER + "/value"));
        assertFalse(Files.exists(output));
    }

    @Test
    void cliKeepsEarlierDescriptorlessMappingsWhenTypedRowsArePresent(@TempDir Path dir) throws IOException {
        Path earlier = dir.resolve("earlier.srg");
        Files.write(earlier, ("FD: " + OWNER + "/a " + MAPPED_OWNER + "/first\n"
                + "FD: " + OWNER + "/b " + MAPPED_OWNER + "/second\n").getBytes(StandardCharsets.UTF_8));
        Path later = dir.resolve("later.xsrg");
        Files.write(later, ("FD: " + OWNER + "/a I " + MAPPED_OWNER + "/second I\n").getBytes(StandardCharsets.UTF_8));
        Path unrelated = dir.resolve("unrelated.tsrg");
        Files.write(unrelated, ("tsrg2 source target\nexample/Other example/Other\n"
                + "\tvalue I count\n\tvalue J ticks\n").getBytes(StandardCharsets.UTF_8));

        ClassWriter writer = classWriter(OWNER, OBJECT, ACC_PUBLIC);
        writer.visitField(ACC_PUBLIC, "a", "I", null, null).visitEnd();
        writer.visitField(ACC_PUBLIC, "b", "I", null, null).visitEnd();
        Path input = writeInputJar(dir.resolve("input.jar"), writer.toByteArray());
        Path mapped = dir.resolve("mapped.jar");
        runCli(input, mapped, false, earlier, later, unrelated);
        assertEquals(Arrays.asList("first:I", "second:I"), declarations(readClass(mapped, MAPPED_OWNER)));

        Path reversed = dir.resolve("reversed.jar");
        runCli(mapped, reversed, true, earlier, later, unrelated);
        assertEquals(Arrays.asList("a:I", "b:I"), declarations(readClass(reversed, OWNER)));
    }

    private static void runCli(Path input, Path output, boolean reverse, Path... mappings) throws IOException {
        List<String> args = new ArrayList<>(
                Arrays.asList("--input", input.toString(), "--output", output.toString(), "--threads", "1"));
        for (Path mapping : mappings) {
            Collections.addAll(args, "--map", mapping.toString());
        }
        if (reverse) {
            args.add("--reverse");
        }
        Main.main(args.toArray(new String[0]));
    }

    private static Path writeInputJar(Path path, byte[] data) throws IOException {
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
            jar.putNextEntry(new JarEntry(OWNER + ".class"));
            jar.write(data);
        }
        return path;
    }

    private static Path writeMapping(Path path, String content) throws IOException {
        return Files.write(path, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeMappings(Path path, boolean reverseOrder) throws IOException {
        String count = "\tvalue I count thirdCount  # int field\n";
        String ticks = "\tvalue J ticks thirdTicks\n";
        Files.write(path, ("tsrg2 source target third\n" + OWNER + " " + MAPPED_OWNER + " example/ThirdFields\n"
                + (reverseOrder ? ticks + count : count + ticks)
                + "\tref [Lexample/Type; count thirdRef\n"
                + "\tplain ordinary thirdPlain\n"
                + "\tread ()V inspect thirdRead\n"
                + "example/Type example/MappedType example/ThirdType\n").getBytes(StandardCharsets.UTF_8));
    }

    private static ClassNode readClass(Path path, String owner) throws IOException {
        try (JarFile jar = new JarFile(path.toFile());
                InputStream input = jar.getInputStream(jar.getJarEntry(owner + ".class"))) {
            ClassNode node = new ClassNode();
            new ClassReader(input).accept(node, 0);
            return node;
        }
    }

    private static void assertFileMappings(ClassNode node, boolean reverseOrder, String extra) {
        assertEquals(MAPPED_OWNER, node.name);
        assertEquals(Arrays.asList(reverseOrder ? "ticks:J" : "count:I", reverseOrder ? "count:I" : "ticks:J",
                "count:[Lexample/MappedType;", "ordinary:D", extra + ":B"), declarations(node));
        assertEquals(Arrays.asList("count:I", "ticks:J"), fieldReferences(node));
        assertEquals("inspect", node.methods.get(0).name);
    }

    @Test
    void resolvesFieldReferencesInJvmOrder() throws IOException {
        ClassWriter contract = classWriter("example/Contract", OBJECT, ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT);
        contract.visitField(ACC_PUBLIC | ACC_STATIC | ACC_FINAL, "value", "I", null, 1).visitEnd();
        ClassWriter child = classWriter("example/Child", OWNER, ACC_PUBLIC, "example/Contract");
        child.visitField(ACC_PUBLIC | ACC_STATIC, "value", "J", null, null).visitEnd();
        addFieldReads(child, "example/Child", "value", "I", "value", "J");

        byte[] base = fields(true);
        byte[] childBytes = child.toByteArray();
        try (ClassProvider provider = ClassProvider.builder()
                .addClass(OWNER, base)
                .addClass("example/Contract", contract.toByteArray())
                .addClass("example/Child", childBytes)
                .addClass("example/Leaf", classWriter("example/Leaf", OWNER, ACC_PUBLIC).toByteArray())
                .build()) {
            EnhancedRemapper remapper = remapper(provider, "example/Fields example/Fields\n\tvalue J wide\n"
                    + "example/Contract example/Contract\n\tvalue I fromInterface\n");
            assertEquals("wide", remapper.mapFieldName("example/Leaf", "value", "J"));
            ClassNode mappedChild = remap(remapper, childBytes);
            assertEquals(Arrays.asList("fromInterface:I", "value:J"), fieldReferences(mappedChild));
        }
    }

    @Test
    void resolvesInterfaceFallbackBeforeExactSuperclassMapping() throws IOException {
        String contractName = "example/Contract";
        String childName = "example/Child";
        ClassWriter contract = classWriter(contractName, OBJECT, ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT);
        contract.visitField(ACC_PUBLIC | ACC_STATIC | ACC_FINAL, "value", "I", null, 1).visitEnd();
        ClassWriter parent = classWriter(OWNER, OBJECT, ACC_PUBLIC);
        parent.visitField(ACC_PUBLIC | ACC_STATIC, "value", "I", null, null).visitEnd();
        parent.visitField(ACC_PUBLIC | ACC_STATIC, "value", "J", null, null).visitEnd();
        ClassWriter child = classWriter(childName, OWNER, ACC_PUBLIC, contractName);
        addFieldReads(child, childName, "value", "I", "value", "J");
        byte[] childBytes = child.toByteArray();

        IMappingFile mappings = parse(OWNER + " " + OWNER + "\n\tvalue I fromSuperclass\n"
                + contractName + " " + contractName + "\n\tvalue fromInterface\n");
        ClassProvider.Builder builder = ClassProvider.builder()
                .addClass(OWNER, parent.toByteArray())
                .addClass(childName, childBytes);
        try (ClassProvider provider = builder.build()) {
            // Without the interface header, its explicit fallback is the best available match for both fields.
            EnhancedRemapper remapper = new EnhancedRemapper(provider, mappings, System.err::println);
            assertEquals(Arrays.asList("fromInterface:I", "fromInterface:J"),
                    fieldReferences(remap(remapper, childBytes)));
        }
        try (ClassProvider provider = builder.addClass(contractName, contract.toByteArray()).build()) {
            EnhancedRemapper remapper = new EnhancedRemapper(provider, mappings, System.err::println);
            assertEquals(Arrays.asList("fromInterface:I", "value:J"), fieldReferences(remap(remapper, childBytes)));
        }
    }

    @Test
    void preservesDescriptorlessMappingsWithoutCollidingWithTypedKeys() throws IOException {
        try (ClassProvider provider = ClassProvider.builder().addClass(OWNER, fields(false)).build()) {
            EnhancedRemapper remapper = remapper(provider, "example/Fields example/Fields\n\tvalue shared\n"
                    + "example/Missing example/Missing\n\tslot I typed\n\tslotI untyped\n");
            assertEquals("shared", remapper.mapFieldName(OWNER, "value", "I"));
            assertEquals("shared", remapper.mapFieldName(OWNER, "value", "J"));
            assertEquals("typed", remapper.mapFieldName("example/Missing", "slot", "I"));
            assertEquals("slot", remapper.mapFieldName("example/Missing", "slot", "J"));
            assertEquals("untyped", remapper.mapFieldName("example/Missing", "slotI", null));
            assertEquals("untyped", remapper.mapFieldName("example/Missing", "slotI", "J"));
        }
    }

    private static void assertFieldMetadata(IClassInfo info) {
        assertEquals(Arrays.asList("I", "J"), info.getFields().stream().map(ClassProvider.IFieldInfo::getDescriptor)
                .sorted().collect(Collectors.toList()));
        assertEquals("I", info.getField("value").get().getDescriptor());
        assertEquals(ACC_PUBLIC | ACC_STATIC, info.getField("value", "I").get().getAccess());
        assertEquals(ACC_PRIVATE | ACC_STATIC, info.getField("value", "J").get().getAccess());
        assertFalse(info.getField("value", "D").isPresent());
        assertFalse(info.getField("missing").isPresent());
    }

    private static EnhancedRemapper remapper(ClassProvider provider, String body) throws IOException {
        return new EnhancedRemapper(provider, parse(body), System.err::println);
    }

    private static IMappingFile parse(String body) throws IOException {
        byte[] mappings = ("tsrg2 source target\n" + body).getBytes(StandardCharsets.UTF_8);
        return IMappingFile.load(new ByteArrayInputStream(mappings));
    }

    private static ClassNode remap(EnhancedRemapper remapper, byte[] data) {
        ClassNode output = new ClassNode();
        new ClassReader(data).accept(remapper.createClassRemapper(output), 0);
        return output;
    }

    private static void assertMappedFields(ClassNode node, List<String> expected) {
        assertEquals(expected, declarations(node));
        assertEquals(expected, fieldReferences(node));
    }

    private static List<String> declarations(ClassNode node) {
        return node.fields.stream().map(field -> field.name + ":" + field.desc).collect(Collectors.toList());
    }

    private static List<String> fieldReferences(ClassNode node) {
        return Arrays.stream(node.methods.get(0).instructions.toArray())
                .filter(FieldInsnNode.class::isInstance)
                .map(FieldInsnNode.class::cast)
                .map(field -> field.name + ":" + field.desc).collect(Collectors.toList());
    }

    private static byte[] fields(boolean reverse) {
        return fields(reverse, false);
    }

    private static byte[] fields(boolean reverse, boolean extraFields) {
        ClassWriter writer = classWriter(OWNER, OBJECT, ACC_PUBLIC);
        for (String desc : reverse ? new String[]{"J", "I"} : new String[]{"I", "J"}) {
            int access = desc.equals("I") ? ACC_PUBLIC : ACC_PRIVATE;
            writer.visitField(access | ACC_STATIC, "value", desc, null, null).visitEnd();
        }
        if (extraFields) {
            writer.visitField(ACC_PUBLIC | ACC_STATIC, "ref", "[Lexample/Type;", null, null).visitEnd();
            writer.visitField(ACC_PUBLIC | ACC_STATIC, "plain", "D", null, null).visitEnd();
            writer.visitField(ACC_PUBLIC | ACC_STATIC, "extra", "B", null, null).visitEnd();
        }
        addFieldReads(writer, OWNER, "value", "I", "value", "J");
        return writer.toByteArray();
    }

    private static void addFieldReads(ClassWriter writer, String owner, String... namesAndDescriptors) {
        MethodVisitor read = writer.visitMethod(ACC_PUBLIC | ACC_STATIC, "read", "()V", null, null);
        read.visitCode();
        for (int i = 0; i < namesAndDescriptors.length; i += 2) {
            String descriptor = namesAndDescriptors[i + 1];
            read.visitFieldInsn(GETSTATIC, owner, namesAndDescriptors[i], descriptor);
            read.visitInsn(descriptor.equals("J") ? POP2 : POP);
        }
        read.visitInsn(RETURN);
        read.visitMaxs(2, 0);
        read.visitEnd();
    }

    private static ClassWriter classWriter(String name, String parent, int access, String... interfaces) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(V1_8, access, name, null, parent, interfaces);
        return writer;
    }
}
