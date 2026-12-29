/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 * Modified for NeoForge 26.3 by BlueFunny and OpenAI Codex on 2026-12-29.
 */

package net.neoforged.art.internal;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.neoforged.art.api.Transformer;
import net.neoforged.srgutils.IMappingFile;
import net.neoforged.srgutils.INamedMappingFile;

public final class MappingFiles {
    private MappingFiles() {
    }

    public static Transformer.Factory renamerFactory(List<File> files, boolean reverse, boolean collectAbstractParams)
            throws IOException {
        if (files.isEmpty()) {
            throw new IllegalArgumentException("At least one mapping file is required");
        }

        IMappingFile merged = null;
        Map<String, Map<String, String>> fields = new HashMap<>();
        for (File file : files) {
            INamedMappingFile input = INamedMappingFile.load(file);
            List<String> namespaces = input.getNames();
            IMappingFile mapping = input.getMap(namespaces.get(0), namespaces.get(1));
            merged = merged == null ? mapping : merged.merge(mapping);
            readFieldRows(file.toPath(), namespaces.size(), mapping).forEach((owner, current) -> {
                Map<String, String> earlier = fields.putIfAbsent(owner, current);
                if (earlier != null) {
                    // A fallback from an earlier file already covers later exact rows for that name.
                    current.keySet().removeIf(key -> {
                        int separator = key.indexOf('.');
                        return separator != -1 && earlier.containsKey(key.substring(0, separator));
                    });
                    current.forEach(earlier::putIfAbsent);
                }
            });
        }

        IMappingFile mapping = reverse ? merged.reverse() : merged;
        Map<String, Map<String, String>> fieldMappings = reverse ? reverseFields(merged, mapping, fields) : fields;
        return ctx -> new RenamingTransformer(ctx.getClassProvider(), mapping, ctx.getLog(), collectAbstractParams,
                fieldMappings);
    }

    private static Map<String, Map<String, String>> reverseFields(IMappingFile forward, IMappingFile reverse,
            Map<String, Map<String, String>> fields) throws IOException {
        Map<String, Map<String, String>> reversed = new HashMap<>();
        for (IMappingFile.IClass owner : reverse.getClasses()) {
            Map<String, String> members = fields.get(owner.getMapped());
            if (members == null) {
                continue;
            }
            String targetOwner = owner.getOriginal();
            Map<String, String> dest = new HashMap<>();
            for (Map.Entry<String, String> field : members.entrySet()) {
                if (field.getKey().indexOf('.') == -1) {
                    putInverse(dest, targetOwner, field.getValue(), field.getKey());
                }
            }
            for (Map.Entry<String, String> field : members.entrySet()) {
                String key = field.getKey();
                int separator = key.indexOf('.');
                if (separator == -1) {
                    continue;
                }
                String name = key.substring(0, separator);
                String descriptor = key.substring(separator + 1);
                String mapped = field.getValue();
                String mappedDescriptor = forward.remapDescriptor(descriptor);
                String mappedKey = EnhancedRemapper.fieldKey(mapped, mappedDescriptor);
                String fallback = dest.get(mapped);
                // An exact row may use another field's fallback destination only at an excluded signature.
                if (fallback != null && !fallback.equals(name)
                        && !members.containsKey(EnhancedRemapper.fieldKey(fallback, descriptor))) {
                    throw ambiguousInverse(targetOwner, mappedKey, fallback, name);
                }
                putInverse(dest, targetOwner, mappedKey, name);

                String forwardFallback = members.get(name);
                if (forwardFallback != null) {
                    // The forward fallback never received this signature. A real inverse row can still use it.
                    dest.putIfAbsent(EnhancedRemapper.fieldKey(forwardFallback, mappedDescriptor), null);
                }
            }
            reversed.put(targetOwner, dest);
        }
        return reversed;
    }

    private static void putInverse(Map<String, String> fields, String owner, String key, String name)
            throws IOException {
        String previous = fields.putIfAbsent(key, name);
        if (previous != null && !previous.equals(name)) {
            throw ambiguousInverse(owner, key, previous, name);
        }
    }

    private static IOException ambiguousInverse(String owner, String key, String first, String second) {
        return new IOException("Ambiguous inverse field mapping for " + owner + '/' + key + ": " + first + " and "
                + second);
    }

    // SRGUtils validates the file and supplies classes, methods and packages. Recover field rows
    // separately where its name-only index can discard a descriptor or fallback.
    private static Map<String, Map<String, String>> readFieldRows(Path path, int namespaceCount, IMappingFile mapping)
            throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String header;
            do {
                header = reader.readLine();
                if (header == null) {
                    return Collections.emptyMap();
                }
                header = stripComment(header);
            } while (header.isEmpty());
            if (header.startsWith("CL: ") || header.startsWith("FD: ") || header.startsWith("MD: ")
                    || header.startsWith("PK: ")) {
                return readSrgFields(header, reader);
            }
            if (header.startsWith("v1\t")) {
                return readTinyV1Fields(reader);
            }
            if (header.startsWith("tiny\t")) {
                return readTinyV2Fields(reader);
            }
            if (header.startsWith("tsrg2 ") && !header.contains(" -> ")) {
                return readTsrg2Fields(reader, namespaceCount);
            }
        }

        Map<String, Map<String, String>> owners = new HashMap<>();
        for (IMappingFile.IClass owner : mapping.getClasses()) {
            for (IMappingFile.IField field : owner.getFields()) {
                putField(owners, owner.getOriginal(), field.getOriginal(), field.getDescriptor(), field.getMapped());
            }
        }
        return owners;
    }

    private static Map<String, Map<String, String>> readSrgFields(String line, BufferedReader reader)
            throws IOException {
        Map<String, Map<String, String>> owners = new HashMap<>();
        while (line != null) {
            if (line.startsWith("FD: ")) {
                String[] parts = line.split(" ");
                int separator = parts[1].lastIndexOf('/');
                boolean typed = parts.length == 5;
                String mapped = parts[typed ? 3 : 2];
                putField(owners, parts[1].substring(0, separator), parts[1].substring(separator + 1),
                        typed ? parts[2] : null, mapped.substring(mapped.lastIndexOf('/') + 1));
            }
            line = reader.readLine();
            if (line != null) {
                line = stripComment(line);
            }
        }
        return owners;
    }

    private static Map<String, Map<String, String>> readTsrg2Fields(BufferedReader reader, int namespaceCount)
            throws IOException {
        Map<String, Map<String, String>> owners = new HashMap<>();
        String owner = null;
        for (String line; (line = reader.readLine()) != null;) {
            String content = stripComment(line);
            if (content.isEmpty()) {
                continue;
            }
            if (content.charAt(0) != '\t') {
                owner = content.substring(0, content.indexOf(' '));
            } else if (!content.startsWith("\t\t")) {
                String[] parts = content.substring(1).split(" ");
                if (parts.length == namespaceCount) {
                    putField(owners, owner, parts[0], null, parts[1]);
                } else if (!parts[1].startsWith("(")) {
                    putField(owners, owner, parts[0], parts[1], parts[2]);
                }
            }
        }
        return owners;
    }

    private static Map<String, Map<String, String>> readTinyV1Fields(BufferedReader reader) throws IOException {
        Map<String, Map<String, String>> owners = new HashMap<>();
        for (String line; (line = reader.readLine()) != null;) {
            String content = stripComment(line);
            if (content.startsWith("FIELD\t")) {
                String[] parts = content.split("\t");
                putField(owners, parts[1], parts[3], parts[2], parts[4]);
            }
        }
        return owners;
    }

    private static Map<String, Map<String, String>> readTinyV2Fields(BufferedReader reader) throws IOException {
        Map<String, Map<String, String>> owners = new HashMap<>();
        boolean escapedNames = false;
        String owner = null;
        for (String line; (line = reader.readLine()) != null;) {
            String content = stripComment(line);
            if (content.startsWith("c\t")) {
                owner = tinyName(content.split("\t")[1], escapedNames);
            } else if (owner != null && content.startsWith("\tf\t")) {
                String[] parts = content.split("\t");
                putField(owners, owner, tinyName(parts[3], escapedNames), tinyName(parts[2], escapedNames),
                        tinyName(parts[4], escapedNames));
            } else if (owner == null
                    && (content.equals("\tescaped-names") || content.startsWith("\tescaped-names\t"))) {
                escapedNames = true;
            }
        }
        return owners;
    }

    private static void putField(Map<String, Map<String, String>> owners, String owner, String name,
            String descriptor, String mapped) {
        owners.computeIfAbsent(owner, ignored -> new HashMap<>())
                .put(EnhancedRemapper.fieldKey(name, descriptor), mapped);
    }

    private static String stripComment(String line) {
        // Match SRGUtils: remove the character before '#', then trim trailing ASCII spaces.
        int comment = line.indexOf('#');
        int end = comment == -1 ? line.length() : Math.max(0, comment - 1);
        while (end > 1 && line.charAt(end - 1) == ' ') {
            end--;
        }
        return line.substring(0, end);
    }

    private static String tinyName(String name, boolean escaped) {
        // Use the same replacement order as SRGUtils for Tiny v2 escaped tokens.
        return escaped
                ? name.replace("\\\\", "\\").replace("\\n", "\n").replace("\\r", "\r")
                        .replace("\\t", "\t").replace("\\0", "\0")
                : name;
    }
}
