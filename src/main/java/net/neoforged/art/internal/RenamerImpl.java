/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 * Modified for NeoForge 26.3 by BlueFunny and OpenAI Codex on 2026-12-29.
 */

package net.neoforged.art.internal;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.objectweb.asm.Opcodes;

import net.neoforged.art.api.ClassProvider;
import net.neoforged.art.api.Renamer;
import net.neoforged.art.api.Transformer;
import net.neoforged.art.api.Transformer.ClassEntry;
import net.neoforged.art.api.Transformer.Entry;

class RenamerImpl implements Renamer {
    static final int MAX_ASM_VERSION = Opcodes.ASM9;
    private static final String MANIFEST_NAME = "META-INF/MANIFEST.MF";
    private final List<Path> libraries;
    private final List<Transformer> transformers;
    private final SortedClassProvider sortedClassProvider;
    private final List<ClassProvider> classProviders;
    private final int threads;
    private final Consumer<String> logger;
    private final Consumer<String> debug;
    private final List<String> ignoreJarPathPrefix;
    private ClassProvider libraryClasses;

    RenamerImpl(List<Path> libraries, List<Transformer> transformers, SortedClassProvider sortedClassProvider,
            List<ClassProvider> classProviders,
            int threads, Consumer<String> logger, Consumer<String> debug, List<String> ignoreJarPathPrefix) {
        this.libraries = libraries;
        this.transformers = transformers;
        this.sortedClassProvider = sortedClassProvider;
        this.classProviders = Collections.unmodifiableList(classProviders);
        this.threads = threads;
        this.logger = logger;
        this.debug = debug;
        this.ignoreJarPathPrefix = ignoreJarPathPrefix;
    }

    @Override
    public void run(File input, File output) {
        input = Objects.requireNonNull(input).getAbsoluteFile();
        output = Objects.requireNonNull(output).getAbsoluteFile();

        if (!input.exists())
            throw new IllegalArgumentException("Input file not found: " + input.getAbsolutePath());

        logger.accept("Reading Input: " + input.getAbsolutePath());
        // Read everything from the input jar!
        List<Entry> oldEntries = new ArrayList<>();
        List<Entry> excludedEntries = new ArrayList<>();
        try (ZipFile in = new ZipFile(input)) {
            int amount = 0;
            for (Enumeration<? extends ZipEntry> entries = in.entries(); entries.hasMoreElements();) {
                final ZipEntry e = entries.nextElement();
                if (e.isDirectory())
                    continue;
                String name = e.getName();
                byte[] data;
                try (InputStream entryInput = in.getInputStream(e)) {
                    data = readAllBytes(entryInput, e.getSize());
                }

                if (this.ignoreJarPathPrefix.stream().anyMatch(name::startsWith)) {
                    excludedEntries.add(Entry.ofFile(name, e.getTime(), data));
                    continue;
                }

                oldEntries.add(Entry.ofFile(name, e.getTime(), data));
            }
        } catch (IOException e) {
            throw new RuntimeException("Could not parse input: " + input.getAbsolutePath(), e);
        }

        List<Entry> newEntries = run(oldEntries);
        newEntries.addAll(excludedEntries);

        Set<String> seen = new HashSet<>();
        String dupes = newEntries.stream().map(Entry::getName)
                .filter(n -> !seen.add(n))
                .sorted()
                .collect(Collectors.joining(", "));
        if (!dupes.isEmpty())
            throw new IllegalStateException("Duplicate entries detected: " + dupes);

        seen.clear();

        if (!output.getParentFile().exists())
            output.getParentFile().mkdirs();

        logger.accept("Writing " + newEntries.size() + " to output " + output.getAbsolutePath());
        try (OutputStream fos = new BufferedOutputStream(Files.newOutputStream(output.toPath()));
                ZipOutputStream zos = new ZipOutputStream(fos)) {

            int amount = 0;
            for (Entry e : newEntries) {
                String name = e.getName();
                int idx = name.lastIndexOf('/');
                if (idx != -1)
                    addDirectory(zos, seen, name.substring(0, idx));

                debug.accept("  " + name);
                ZipEntry entry = new ZipEntry(name);
                entry.setTime(e.getTime());
                zos.putNextEntry(entry);
                zos.write(e.getData());
                zos.closeEntry();
            }
        } catch (IOException e) {
            throw new RuntimeException("Could not write output to file: " + output.getAbsolutePath(), e);
        }
    }

    @Override
    public List<Entry> run(List<Entry> entries) {
        ExecutorService asyncService;
        if (threads <= 0)
            throw new IllegalArgumentException(
                    "Really.. no threads to process things? What do you want me to use a genie?");
        else if (threads == 1)
            asyncService = Executors.newSingleThreadExecutor();
        else
            asyncService = Executors.newWorkStealingPool(threads);

        try {
            return run(entries, asyncService).get();
        } catch (ExecutionException e) {
            throw new RuntimeException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } finally {
            asyncService.shutdown();
        }
    }

    @Override
    public CompletableFuture<List<Entry>> run(List<Entry> oldEntries, ExecutorService executorService) {
        if (this.libraryClasses == null) {
            this.logger.accept("Adding Libraries to Inheritance");
            this.libraryClasses = ClassProvider.fromPaths(this.libraries.toArray(new Path[0]));
        }

        this.sortedClassProvider.clearCache();
        ArrayList<ClassProvider> classProviders = new ArrayList<>(this.classProviders);
        classProviders.add(0, this.libraryClasses);
        this.sortedClassProvider.classProviders = classProviders;

        AsyncHelper async = new AsyncHelper(executorService);

        // Each later mapping needs the declarations produced by the preceding transformers.
        // Keep a single processing stage when there is at most one mapping.
        CompletableFuture<List<Entry>> entries = CompletableFuture.completedFuture(oldEntries);
        int start = 0;
        boolean hasMapping = false;
        for (int index = 0; index < transformers.size(); index++) {
            if (transformers.get(index) instanceof RenamingTransformer) {
                if (hasMapping) {
                    entries = processStage(entries, async, classProviders, start, index);
                    start = index;
                }
                hasMapping = true;
            }
        }

        return processStage(entries, async, classProviders, start, transformers.size())
                .thenApply(newEntries -> {
                    logger.accept("Adding extras");
                    transformers.forEach(t -> newEntries.addAll(t.getExtras()));

                    // We care about stable output, so sort, and single thread write.
                    logger.accept("Sorting");
                    newEntries.sort(this::compare);

                    return newEntries;
                });
    }

    private CompletableFuture<List<Entry>> processStage(CompletableFuture<List<Entry>> input, AsyncHelper async,
            List<ClassProvider> classProviders, int start, int end) {
        return input.thenCompose(entries -> {
            // As for the original input, only base classes contribute to the inheritance map.
            List<ClassEntry> ourClasses = entries.stream()
                    .filter(e -> e instanceof ClassEntry && !e.getName().startsWith("META-INF/"))
                    .map(ClassEntry.class::cast)
                    .collect(Collectors.toList());

            logger.accept("Adding input to inheritance map");
            ClassProvider.Builder inputClassesBuilder = ClassProvider.builder();
            return async.submitConsumeAll(ourClasses, ClassEntry::getClassName,
                    c -> inputClassesBuilder.addClass(c.getName().substring(0, c.getName().length() - 6), c.getData()))
                    .thenCompose(ignored -> {
                        ClassProvider inputClasses = inputClassesBuilder.build();
                        if (start == 0) {
                            classProviders.add(0, inputClasses);
                        } else {
                            classProviders.set(0, inputClasses);
                            sortedClassProvider.clearCache();
                        }

                        for (int index = start; index < end; index++) {
                            Transformer transformer = transformers.get(index);
                            if (transformer instanceof RenamingTransformer) {
                                ((RenamingTransformer) transformer).prepare(ourClasses);
                            }
                        }

                        logger.accept("Processing " + entries.size() + " entries");
                        return async.submitInvokeAll(entries, Entry::getName, entry -> processEntry(entry, start, end));
                    });
        });
    }

    private byte[] readAllBytes(InputStream in, long size) throws IOException {
        // This program will crash if size exceeds MAX_INT anyway since arrays are limited to 32-bit indices
        ByteArrayOutputStream tmp = new ByteArrayOutputStream(size >= 0 ? (int) size : 0);

        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            tmp.write(buffer, 0, read);
        }

        return tmp.toByteArray();
    }

    // Tho Directory entries are not strictly necessary, we add them because some bad implementations of Zip extractors
    // attempt to extract files without making sure the parents exist.
    private void addDirectory(ZipOutputStream zos, Set<String> seen, String path) throws IOException {
        if (!seen.add(path))
            return;

        int idx = path.lastIndexOf('/');
        if (idx != -1)
            addDirectory(zos, seen, path.substring(0, idx));

        debug.accept("  " + path + '/');
        ZipEntry dir = new ZipEntry(path + '/');
        dir.setTime(Entry.STABLE_TIMESTAMP);
        zos.putNextEntry(dir);
        zos.closeEntry();
    }

    private Entry processEntry(Entry entry, int start, int end) {
        for (int index = start; index < end; index++) {
            entry = entry.process(transformers.get(index));
            if (entry == null) {
                return null;
            }
        }
        return entry;
    }

    private int compare(Entry o1, Entry o2) {
        // In order for JarInputStream to work, MANIFEST has to be the first entry, so make it first!
        if (MANIFEST_NAME.equals(o1.getName()))
            return MANIFEST_NAME.equals(o2.getName()) ? 0 : -1;
        if (MANIFEST_NAME.equals(o2.getName()))
            return MANIFEST_NAME.equals(o1.getName()) ? 0 : 1;
        return o1.getName().compareTo(o2.getName());
    }

    @Override
    public void close() throws IOException {
        this.sortedClassProvider.close();
    }
}
