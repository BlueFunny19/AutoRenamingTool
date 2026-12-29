/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 * Modified for NeoForge 26.3 by BlueFunny and OpenAI Codex on 2026-12-29.
 */

package net.neoforged.art.internal;

import static org.objectweb.asm.Opcodes.ACC_INTERFACE;
import static org.objectweb.asm.Opcodes.ACC_PRIVATE;
import static org.objectweb.asm.Opcodes.ACC_PROTECTED;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ACC_STATIC;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.Remapper;

import net.neoforged.art.api.ClassProvider;
import net.neoforged.art.api.ClassProvider.IClassInfo;
import net.neoforged.art.api.ClassProvider.IFieldInfo;
import net.neoforged.art.api.ClassProvider.IMethodInfo;
import net.neoforged.srgutils.IMappingFile;

/**
 * Resolves names through a class hierarchy. Subclasses can supply extra name lookups
 * without reimplementing ART's handling of inherited members and lambda call sites.
 */
public class EnhancedRemapper extends Remapper {
    private final ClassProvider classProvider;
    private final IMappingFile map;
    @Nullable
    private final Map<String, Map<String, String>> fileFields;
    private final Map<String, Optional<MClass>> resolved = new ConcurrentHashMap<>();
    private final Consumer<String> log;
    private boolean preparing;

    public EnhancedRemapper(ClassProvider classProvider, IMappingFile map, Consumer<String> log) {
        this(classProvider, map, log, null);
    }

    EnhancedRemapper(ClassProvider classProvider, IMappingFile map, Consumer<String> log,
            @Nullable Map<String, Map<String, String>> fileFields) {
        this.classProvider = classProvider;
        this.map = map;
        this.log = log;
        this.fileFields = fileFields;
    }

    /**
     * Creates a visitor for a single class, without collecting the optional
     * decompiler parameter file. The visitor writes remapped bytecode to the supplied target.
     *
     * @param target
     *            the visitor in the destination namespace
     * @return a fresh visitor for bytecode in the source namespace
     */
    public final ClassVisitor createClassRemapper(ClassVisitor target) {
        return new EnhancedClassRemapper(target, this, null);
    }

    /**
     * Looks up source methods that share one destination signature, including inherited methods.
     * A non-injective mapping can produce multiple matches.
     *
     * @param owner
     *            the internal class name in the source namespace
     * @param name
     *            the method name in the destination namespace
     * @param descriptor
     *            the method descriptor in the destination namespace
     * @return matching methods with their original names and descriptors
     */
    public final Stream<? extends IMethodInfo> findSourceMethods(String owner, String name, String descriptor) {
        return stream(getClass(owner))
                .flatMap(type -> type.getMethods().stream())
                .flatMap(EnhancedRemapper::stream)
                .filter(method -> method.getMapped().equals(name))
                .filter(method -> mapMethodDesc(method.getDescriptor()).equals(descriptor));
    }

    @Override
    public String mapModuleName(final String name) {
        return name;
    } // TODO? None of the mapping formats support this.
    @Override
    public String mapInvokeDynamicMethodName(final String name, final String descriptor) {
        return name;
    } // TODO: Lookup how the JVM resolves this and attempt to resolve it to get the owner?

    @Override
    public String mapMethodName(final String owner, final String name, final String descriptor) {
        return getClass(owner)
                .flatMap(c -> c.getMethod(name, descriptor))
                .map(MClass.MMethod::getMapped)
                .orElse(name);
    }

    @Override // We'll treat this like fields for now, tho at the bytecode level I have no idea what this references
    public String mapRecordComponentName(final String owner, final String name, final String descriptor) {
        return mapFieldName(owner, name, descriptor);
    }

    @Override
    public String mapFieldName(final String owner, final String name, final String descriptor) {
        return getClass(owner).map(c -> c.resolveField(name, descriptor == null ? null : fieldKey(name, descriptor)))
                .orElse(name);
    }

    public Optional<String> mapJavadocMember(final String owner, final String name, final int paramCount) {
        return findMethod(owner, name, paramCount)
                .map(method -> method.getMapped()
                        + JavadoctorRemapper.getJavadocDesc(Type.getMethodType(mapMethodDesc(method.getDescriptor()))));
    }

    private Optional<MClass.MMethod> findMethod(final String owner, final String name, final int paramCount) {
        return stream(getClass(owner))
                .flatMap(c -> c.getMethods().stream().flatMap(EnhancedRemapper::stream))
                .filter(m -> m.getName().equals(name)
                        && Type.getMethodType(m.getDescriptor()).getArgumentTypes().length == paramCount)
                .findFirst();
    }

    @Override
    public String mapPackageName(final String name) {
        return this.map.remapPackage(name);
    }

    @Override
    public String map(final String name) {
        return getClass(name).map(MClass::getMapped).orElse(map.remapClass(name));
    }

    public String mapParameterName(final String owner, final String methodName, final String methodDescriptor,
            final int index, final String paramName) {
        return getClass(owner)
                .flatMap(c -> c.getMethod(methodName, methodDescriptor))
                .map(m -> m.mapParameter(index, paramName))
                .orElse(paramName);
    }

    @Override
    public Object mapValue(final Object value) {
        if (value instanceof Handle) {
            // Backport of ASM!327 https://gitlab.ow2.org/asm/asm/-/merge_requests/327
            final Handle handle = (Handle) value;
            final boolean isFieldHandle = handle.getTag() <= Opcodes.H_PUTSTATIC;

            return new Handle(
                    handle.getTag(),
                    this.mapType(handle.getOwner()),
                    isFieldHandle
                            ? this.mapFieldName(handle.getOwner(), handle.getName(), handle.getDesc())
                            : this.mapMethodName(handle.getOwner(), handle.getName(), handle.getDesc()),
                    isFieldHandle ? this.mapDesc(handle.getDesc()) : this.mapMethodDesc(handle.getDesc()),
                    handle.isInterface());
        } else {
            return super.mapValue(value);
        }
    }

    @Override
    public String mapAnnotationAttributeName(String descriptor, String name) {
        return findMethod(Type.getType(descriptor).getInternalName(), name, 0)
                .map(MClass.MMethod::getMapped)
                .orElse(name);
    }

    /**
     * Resolve shared implementations before any worker writes bytecode. A subclass can be the
     * only link between an implementation and a mapped interface. Call once per input set,
     * before any concurrent lookups.
     *
     * @param classes
     *            internal class names in the source namespace
     */
    public final void prepare(Stream<String> classes) {
        resolved.clear();
        preparing = true;
        try {
            classes.sequential().sorted().forEachOrdered(this::getClass);
        } finally {
            preparing = false;
        }
    }

    private Optional<MClass> getClass(String cls) {
        if (cls == null || cls.charAt(0) == '[') {
            return Optional.empty();
        }

        Optional<MClass> cached = resolved.get(cls);
        if (cached != null) {
            return cached;
        }

        // Providers may remap headers in the opposite direction and recursively resolve parents.
        // Keep those calls outside both the map's locks and any shared class-name monitor.
        Optional<MClass> computed = computeClass(cls);
        Optional<MClass> existing = resolved.putIfAbsent(cls, computed);
        return existing != null ? existing : computed;
    }

    /** @return the provider used for hierarchy lookups in the source namespace */
    protected final ClassProvider getClassProvider() {
        return this.classProvider;
    }

    private IMappingFile getMap() {
        return this.map;
    }

    private Optional<MClass> computeClass(String cls) {
        Optional<? extends IClassInfo> icls = this.getClassProvider().getClass(cls);
        IMappingFile.IClass mcls = this.map.getClass(cls);
        if (!icls.isPresent() && mcls == null)
            return Optional.empty();
        Map<String, String> fields = this.fileFields == null || mcls == null
                ? null
                : this.fileFields.getOrDefault(cls, Collections.emptyMap());
        return Optional.of(new MClass(icls.orElse(null), mcls, fields));
    }

    private static <T> Stream<T> stream(Optional<T> optional) {
        return optional.isPresent() ? Stream.of(optional.get()) : Stream.empty();
    }

    static String fieldKey(String name, @Nullable String desc) {
        // '.' cannot occur in an unqualified field name.
        return desc == null ? name : name + '.' + desc;
    }

    @Nullable
    private static String declaredField(Map<String, String> fields, String name, @Nullable String key) {
        if (key == null) {
            return fields.get(name);
        }
        String mapped = fields.get(key);
        if (mapped != null) {
            return mapped;
        }
        // A null exact entry excludes this signature from a reversed fallback.
        String fallback = fields.get(name);
        return fallback != null && !fields.containsKey(key) ? fallback : null;
    }

    private class MClass {
        private final IClassInfo icls;
        private final IMappingFile.IClass mcls;
        private final String mappedName;
        private final Map<String, String> fields;
        private final List<MClass> parents;
        private final boolean hasSuperclass;
        private final Map<String, Optional<MMethod>> methods = new ConcurrentHashMap<>();
        private final Collection<Optional<MMethod>> methodsView = Collections.unmodifiableCollection(methods.values());

        MClass(IClassInfo icls, IMappingFile.IClass mcls, @Nullable Map<String, String> fileFields) {
            if (icls == null && mcls == null)
                throw new IllegalArgumentException("Can't pass in both nulls..");

            this.icls = icls;
            this.mcls = mcls;
            this.mappedName = mcls == null
                    ? EnhancedRemapper.this.getMap().remapClass(icls.getName())
                    : mcls.getMapped();

            // IClass.getField(name) cannot distinguish two JVM fields with the same name.
            // Index the full mapping set, but only expose declarations present in available bytecode.
            Map<String, String> mappings = fileFields;
            if (mappings == null) {
                if (mcls == null || mcls.getFields().isEmpty()) {
                    mappings = Collections.emptyMap();
                } else {
                    mappings = new HashMap<>();
                    for (IMappingFile.IField field : mcls.getFields()) {
                        mappings.put(fieldKey(field.getOriginal(), field.getDescriptor()), field.getMapped());
                    }
                }
            }

            if (icls == null) {
                // Without a class header, an owner-local mapping is the only evidence of a declaration.
                fields = mappings;
                parents = Collections.emptyList();
                hasSuperclass = false;
                mcls.getMethods().stream().map(m -> new MMethod(null, m))
                        .forEach(m -> methods.put(m.getKey(), Optional.of(m)));
                return;
            }

            fields = new HashMap<>();
            Optional<MClass> superclass = EnhancedRemapper.this.getClass(icls.getSuper());
            hasSuperclass = superclass.isPresent();
            parents = new ArrayList<>();
            superclass.ifPresent(parents::add);
            icls.getInterfaces().stream().map(EnhancedRemapper.this::getClass)
                    .forEach(parent -> parent.ifPresent(parents::add));

            // A known owner can only use its fallback for signatures it actually declares.
            for (IFieldInfo field : icls.getFields()) {
                String name = field.getName();
                String key = fieldKey(name, field.getDescriptor());
                String mapped = declaredField(mappings, name, key);
                fields.put(key, mapped != null ? mapped : name);
            }

            icls.getMethods().stream()
                    .map(m -> new MMethod(m, mcls == null ? null : mcls.getMethod(m.getName(), m.getDescriptor())))
                    .forEach(m -> methods.put(m.getKey(), Optional.of(m)));

            for (MClass parentCls : parents) {
                for (Optional<MMethod> mtdOpt : parentCls.getMethods()) {
                    if (!mtdOpt.isPresent())
                        continue;

                    MMethod mtd = mtdOpt.get();
                    /*
                     * https://docs.oracle.com/javase/specs/jvms/se16/html/jvms-5.html#jvms-5.4.3.3
                     * According to the spec, it does not check access on super classes, but it checks
                     * on interfaces if it is not ACC_PRIVATE or ACC_STATIC.
                     *
                     * Here are some examples:
                     * class A {
                     * static void foo(){}
                     * }
                     * class B extends A {
                     * static void test(){
                     * foo(); // Compiles to invokestatic B.foo()Z resolved at runtime to A.foo()Z
                     * A.foo(); // Compiles to invokestatic A.foo()Z
                     * }
                     * ----------------------------------------------------
                     * interface A {
                     * static void foo(){}
                     * }
                     * class B extends A {
                     * static void test(){
                     * foo(); // Compiles error
                     * A.foo(); // Compiles to invokestatic A.foo()Z
                     * }
                     * ----------------------------------------------------
                     */
                    if (parentCls.isInterface() && !mtd.isVirtual())
                        continue;

                    Optional<MMethod> existingOpt = this.methods.get(mtd.getKey());
                    if (existingOpt == null || !existingOpt.isPresent()) {
                        /*
                         * If there is none existing, then we pull in what we have found from the parents.
                         * This intentionally uses the same object as the parents so that if we have weird edge
                         * cases, we can migrate the mapping transitively.
                         */
                        this.methods.put(mtd.getKey(), mtdOpt);
                    } else {
                        MMethod existing = existingOpt.get();
                        if (existing == mtd || !mtd.isVirtual() || !mtd.visibleFrom(this))
                            continue;
                        if (existing.owner() != this && !existing.visibleFrom(this)) {
                            this.methods.put(mtd.getKey(), mtdOpt);
                            continue;
                        }
                        if (!existing.isVirtual())
                            continue;

                        if (preparing) {
                            existing.link(mtd);
                        } else if (!existing.hasMapping() && existing.getMapped().equals(existing.getName())
                                && !mtd.getMapped().equals(mtd.getName())) {
                            // A late lookup can inherit a name but must never mutate a published ancestor.
                            if (existing.owner() == this)
                                existing.inherited = mtd;
                            else
                                this.methods.put(mtd.getKey(), mtdOpt);
                        }
                    }
                }
            }
        }

        public String getName() {
            return this.icls != null ? this.icls.getName() : this.mcls.getOriginal();
        }

        public String getMapped() {
            return this.mappedName;
        }

        public int getAccess() {
            if (this.icls == null)
                return ACC_PRIVATE;
            return this.icls.getAccess();
        }

        public boolean isInterface() {
            return (getAccess() & ACC_INTERFACE) != 0;
        }

        @Nullable
        private String resolveField(String name, @Nullable String key) {
            String mapped = declaredField(fields, name, key);
            if (mapped != null) {
                return mapped;
            }
            // JVMS 5.4.3.2: search each direct superinterface recursively before the superclass.
            for (int i = hasSuperclass ? 1 : 0; i < parents.size(); i++) {
                mapped = parents.get(i).resolveField(name, key);
                if (mapped != null) {
                    return mapped;
                }
            }
            return hasSuperclass && !isInterface() ? parents.get(0).resolveField(name, key) : null;
        }

        public Collection<Optional<MMethod>> getMethods() {
            return this.methodsView;
        }

        public Optional<MMethod> getMethod(String name, String desc) {
            return this.methods.computeIfAbsent(name + desc, k -> Optional.empty());
        }

        @Override
        public String toString() {
            return getName();
        }

        public class MMethod implements IMethodInfo {
            private final IMethodInfo imtd;
            private final IMappingFile.IMethod mmtd;
            private MMethod inherited;
            private final String[] params;
            private final String key;

            MMethod(IMethodInfo imtd, IMappingFile.IMethod mmtd) {
                this.imtd = imtd;
                this.mmtd = mmtd;
                // Mapping-only classes have no access flags to locate the first parameter slot.
                if (imtd != null && mmtd != null && !mmtd.getDescriptor().contains("()")) {
                    List<String> tmp = new ArrayList<>();
                    if ((imtd.getAccess() & ACC_STATIC) == 0)
                        tmp.add("this");

                    Type[] args = Type.getArgumentTypes(mmtd.getDescriptor());
                    for (int x = 0; x < args.length; x++) {
                        String name = mmtd.remapParameter(x, null);
                        tmp.add(name);
                        if (args[x].getSize() == 2)
                            tmp.add(name);
                    }

                    this.params = tmp.toArray(new String[tmp.size()]);
                } else {
                    this.params = null;
                }
                this.key = getName() + getDescriptor();
            }

            public String getName() {
                return this.imtd != null ? this.imtd.getName() : this.mmtd.getOriginal();
            }

            public String getDescriptor() {
                return this.imtd != null ? this.imtd.getDescriptor() : this.mmtd.getDescriptor();
            }

            public String getMapped() {
                MMethod root = root();
                return root.mmtd == null ? root.getName() : root.mmtd.getMapped();
            }

            private MClass owner() {
                return MClass.this;
            }

            private MMethod root() {
                MMethod current = this;
                while (current.inherited != null)
                    current = current.inherited;
                return current;
            }

            // Link the whole override group, including implementations seen before the mapped interface.
            private void link(MMethod other) {
                MMethod first = root();
                MMethod second = other.root();
                if (first == second)
                    return;

                if (!first.hasMapping())
                    first.inherited = second;
                else if (!second.hasMapping())
                    second.inherited = first;
                else if (!first.getMapped().equals(second.getMapped()))
                    log.accept("Conflicting explicit mappings for " + first + " and " + second);
            }

            public String getKey() {
                return this.key;
            }

            public boolean hasMapping() {
                return this.mmtd != null;
            }

            public int getAccess() {
                if (this.imtd == null)
                    return ACC_PRIVATE;
                return this.imtd.getAccess();
            }

            private boolean isVirtual() {
                return (getAccess() & (ACC_PRIVATE | ACC_STATIC)) == 0 && !getName().startsWith("<");
            }

            private boolean visibleFrom(MClass child) {
                if ((getAccess() & (ACC_PUBLIC | ACC_PROTECTED)) != 0)
                    return true;
                if ((getAccess() & ACC_PRIVATE) != 0)
                    return false;
                // Package-private methods only participate in overrides in their source package.
                String parentName = owner().getName();
                String childName = child.getName();
                int slash = parentName.lastIndexOf('/');
                return slash == childName.lastIndexOf('/') && parentName.regionMatches(0, childName, 0, slash + 1);
            }

            public String mapParameter(int index, String name) {
                return this.params != null && index >= 0 && index < this.params.length ? this.params[index] : name;
            }

            @Override
            public String toString() {
                return MClass.this.getName() + '/' + getName() + getDescriptor();
            }
        }
    }
}
