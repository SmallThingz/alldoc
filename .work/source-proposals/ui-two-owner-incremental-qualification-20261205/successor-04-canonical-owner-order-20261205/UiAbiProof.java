import java.io.*;
import java.lang.reflect.Array;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;
import kotlin.Metadata;
import kotlin.metadata.*;
import kotlin.metadata.jvm.*;
import org.jetbrains.kotlin.metadata.jvm.JvmModuleProtoBuf;
import org.jetbrains.org.objectweb.asm.*;
import org.jetbrains.org.objectweb.asm.tree.*;

/** Structural proof only. UI classes are parsed as data and are never loaded. */
public final class UiAbiProof {
    static final String MODULE = "META-INF/native-ui.kotlin_module";
    static final String BUTTON = "NativeMaterialButtonView.kt";
    static final String PAINTER = "AllDocPageStatusTextPainter.kt";
    static final Set<String> OLD = Set.of(
        "smallthingz/ui/components/NativeMaterialButtonStyle",
        "smallthingz/ui/components/NativeMaterialButtonView",
        "smallthingz/ui/components/NativeMaterialButtonView$OutlineGeometry",
        "smallthingz/ui/components/NativeMaterialButtonView$bind$motion$1",
        "smallthingz/ui/components/NativeMaterialButtonView$content$1",
        "smallthingz/ui/components/NativeMaterialButtonView$shape$1");
    static final String NEW = "smallthingz/ui/alldoc/AllDocPageStatusTextPainter";

    static void need(boolean value, String message) {
        if (!value) throw new IllegalStateException(message);
    }
    static String sha(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
    static ClassNode parse(byte[] data, boolean code) {
        ClassNode node = new ClassNode();
        new ClassReader(data).accept(node, code ? ClassReader.SKIP_FRAMES : ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
        return node;
    }
    static Map<String, byte[]> payload(Path path) throws Exception {
        Map<String, byte[]> result = new TreeMap<>();
        Set<String> names = new HashSet<>();
        try (ZipFile jar = new ZipFile(path.toFile())) {
            for (ZipEntry entry : Collections.list(jar.entries())) {
                need(names.add(entry.getName()), "Duplicate ZIP entry: " + entry.getName());
                if (!entry.isDirectory()) {
                    try (InputStream stream = jar.getInputStream(entry)) {
                        result.put(entry.getName(), stream.readAllBytes());
                    }
                }
            }
        }
        return result;
    }
    static Map<String, ClassNode> headers(Map<String, byte[]> files) {
        Map<String, ClassNode> nodes = new TreeMap<>();
        for (var entry : files.entrySet()) {
            if (!entry.getKey().endsWith(".class")) continue;
            ClassNode node = parse(entry.getValue(), false);
            need(entry.getKey().equals(node.name + ".class"), "Class/member name mismatch");
            need(nodes.put(node.name, node) == null, "Duplicate JVM owner");
        }
        return nodes;
    }
    static Set<String> owned(Map<String, ClassNode> nodes, String source) {
        Set<String> result = new TreeSet<>();
        for (ClassNode node : nodes.values()) if (source.equals(node.sourceFile)) result.add(node.name);
        return result;
    }

    record ModuleProof(List<Integer> version, int flags, int packageParts, int metadataParts) {}
    static ModuleProof module(byte[] bytes, Set<String> members, boolean partial) throws Exception {
        DataInputStream stream = new DataInputStream(new ByteArrayInputStream(bytes));
        need(stream.readInt() == 3, "Unsupported module header length");
        List<Integer> version = List.of(stream.readInt(), stream.readInt(), stream.readInt());
        int flags = stream.readInt();
        need(version.equals(List.of(2, 4, 0)) && flags == 0, "Unexpected module version/flags");
        var value = JvmModuleProtoBuf.Module.parseFrom(stream.readAllBytes());
        need(value.getJvmPackageNameCount() == 0 && value.getOptionalAnnotationClassCount() == 0
             && value.getAnnotationCount() == 0, "Unsupported module extension pattern");
        if (partial) {
            need(value.getPackagePartsCount() == 0 && value.getMetadataPartsCount() == 0,
                 "Partial module has package or metadata parts");
        } else {
            need(value.getMetadataPartsCount() == 0, "Unsupported baseline metadata parts");
            for (var part : value.getPackagePartsList()) {
                need(part.getClassWithJvmPackageNameShortNameCount() == 0,
                     "Unsupported JVM-package-name module mapping");
                String prefix = part.getPackageFqName().replace('.', '/') + "/";
                for (String name : part.getShortClassNameList()) {
                    need(members.contains(prefix + name + ".class") && !OLD.contains(prefix + name),
                         "Full module package part would be removed: " + prefix + name);
                }
                for (String name : part.getMultifileFacadeShortNameList()) {
                    need(members.contains(prefix + name + ".class") && !OLD.contains(prefix + name),
                         "Full module facade would be removed");
                }
            }
        }
        return new ModuleProof(version, flags, value.getPackagePartsCount(), value.getMetadataPartsCount());
    }

    static boolean privateVisibility(Visibility visibility) {
        return visibility == Visibility.PRIVATE || visibility == Visibility.PRIVATE_TO_THIS || visibility == Visibility.LOCAL;
    }
    static Metadata annotation(ClassNode node) {
        AnnotationNode metadata = null;
        if (node.visibleAnnotations != null) {
            for (AnnotationNode item : node.visibleAnnotations) if (item.desc.equals("Lkotlin/Metadata;")) metadata = item;
        }
        need(metadata != null, "Kotlin metadata missing: " + node.name);
        Map<String, Object> fields = new HashMap<>();
        if (metadata.values != null) {
            for (int i = 0; i < metadata.values.size(); i += 2) {
                fields.put((String) metadata.values.get(i), metadata.values.get(i + 1));
            }
        }
        return (Metadata) Proxy.newProxyInstance(Metadata.class.getClassLoader(), new Class<?>[] {Metadata.class},
            (proxy, method, args) -> {
                if (method.getName().equals("annotationType")) return Metadata.class;
                Object value = fields.containsKey(method.getName()) ? fields.get(method.getName()) : method.getDefaultValue();
                if (method.getReturnType().isArray() && value instanceof List<?> list) {
                    Object array = Array.newInstance(method.getReturnType().getComponentType(), list.size());
                    for (int i = 0; i < list.size(); i++) Array.set(array, i, list.get(i));
                    return array;
                }
                return value;
            });
    }
    static String metadataValue(Metadata metadata) {
        return metadata.k() + "|" + Arrays.toString(metadata.mv()) + "|" + metadata.xi() + "|"
            + metadata.xs() + "|" + metadata.pn() + "|" + Arrays.toString(metadata.d1()) + "|" + Arrays.toString(metadata.d2());
    }
    record MetadataAbi(String canonical, Set<String> inlineMethods) {}
    static MetadataAbi metadataAbi(ClassNode node) {
        Metadata raw = annotation(node);
        need(Arrays.equals(raw.mv(), new int[] {2, 4, 0}), "Unsupported Kotlin metadata version");
        KotlinClassMetadata parsed = KotlinClassMetadata.readStrict(raw);
        Set<String> inline = new TreeSet<>();
        if (parsed instanceof KotlinClassMetadata.Class klass) {
            KmClass model = klass.getKmClass();
            // ReadStrict resolves string/type tables. Rewriting the filtered model creates a
            // canonical semantic view independent of old/private string-table positions.
            model.getFunctions().removeIf(fn -> privateVisibility(Attributes.getVisibility(fn)));
            model.getProperties().removeIf(prop -> privateVisibility(Attributes.getVisibility(prop)));
            model.getConstructors().removeIf(ctor -> privateVisibility(Attributes.getVisibility(ctor)));
            model.getTypeAliases().removeIf(alias -> privateVisibility(Attributes.getVisibility(alias)));
            if (!JvmExtensionsKt.getLocalDelegatedProperties(model).isEmpty()) JvmExtensionsKt.getLocalDelegatedProperties(model).clear();
            for (KmFunction fn : model.getFunctions()) {
                if (Attributes.isInline(fn)) {
                    JvmMethodSignature signature = JvmExtensionsKt.getSignature(fn);
                    need(signature != null, "Missing inline JVM signature");
                    inline.add(signature.getName() + signature.getDescriptor());
                }
            }
            for (KmProperty prop : model.getProperties()) {
                if (Attributes.isInline(prop.getGetter())) {
                    JvmMethodSignature signature = JvmExtensionsKt.getGetterSignature(prop);
                    need(signature != null, "Missing inline getter signature");
                    inline.add(signature.getName() + signature.getDescriptor());
                }
                if (prop.getSetter() != null && Attributes.isInline(prop.getSetter())) {
                    JvmMethodSignature signature = JvmExtensionsKt.getSetterSignature(prop);
                    need(signature != null, "Missing inline setter signature");
                    inline.add(signature.getName() + signature.getDescriptor());
                }
            }
        } else {
            need(parsed instanceof KotlinClassMetadata.SyntheticClass, "File facade or unsupported Kotlin metadata kind");
        }
        return new MetadataAbi(metadataValue(parsed.write()), inline);
    }

    static String atom(Object value) {
        if (value == null) return "null";
        if (value instanceof Type t) return "TYPE:" + t.getDescriptor();
        if (value instanceof Handle h) return "HANDLE:" + h.getTag() + ":" + h.getOwner() + ":" + h.getName() + ":" + h.getDesc() + ":" + h.isInterface();
        if (value instanceof ConstantDynamic c) {
            List<String> args = new ArrayList<>();
            for (int i = 0; i < c.getBootstrapMethodArgumentCount(); i++) args.add(atom(c.getBootstrapMethodArgument(i)));
            return "CONDY:" + c.getName() + ":" + c.getDescriptor() + ":" + atom(c.getBootstrapMethod()) + args;
        }
        if (value instanceof AnnotationNode a) return annotationValue(a);
        if (value instanceof List<?> list) return list.stream().map(UiAbiProof::atom).toList().toString();
        if (value.getClass().isArray()) {
            List<String> result = new ArrayList<>();
            for (int i = 0; i < Array.getLength(value); i++) result.add(atom(Array.get(value, i)));
            return result.toString();
        }
        return value.getClass().getName() + ":" + value;
    }
    static String annotationValue(AnnotationNode node) {
        SortedMap<String, String> values = new TreeMap<>();
        if (node.values != null) {
            for (int i = 0; i < node.values.size(); i += 2) values.put((String) node.values.get(i), atom(node.values.get(i + 1)));
        }
        String extra = node instanceof TypeAnnotationNode t ? ":" + t.typeRef + ":" + t.typePath : "";
        return node.desc + extra + values;
    }
    static String annotations(List<? extends AnnotationNode> nodes) {
        if (nodes == null) return "[]";
        return nodes.stream().filter(node -> !node.desc.equals("Lkotlin/Metadata;")
                    && !node.desc.equals("Lkotlin/jvm/internal/SourceDebugExtension;"))
            .map(UiAbiProof::annotationValue).sorted().toList().toString();
    }
    static String parameters(List<AnnotationNode>[] annotations) {
        if (annotations == null) return "null";
        List<String> result = new ArrayList<>();
        for (var list : annotations) result.add(annotations(list));
        return result.toString();
    }
    static String fieldAbi(FieldNode field) {
        return field.access + "|" + field.signature + "|" + atom(field.value) + "|"
            + annotations(field.visibleAnnotations) + annotations(field.invisibleAnnotations)
            + annotations(field.visibleTypeAnnotations) + annotations(field.invisibleTypeAnnotations);
    }
    static String methodAbi(MethodNode method) {
        return method.access + "|" + method.signature + "|" + method.exceptions + "|"
            + annotations(method.visibleAnnotations) + annotations(method.invisibleAnnotations)
            + annotations(method.visibleTypeAnnotations) + annotations(method.invisibleTypeAnnotations)
            + parameters(method.visibleParameterAnnotations) + parameters(method.invisibleParameterAnnotations)
            + atom(method.annotationDefault);
    }
    static Map<String, MethodNode> methods(ClassNode node) {
        Map<String, MethodNode> result = new TreeMap<>();
        for (MethodNode method : node.methods) need(result.put(method.name + method.desc, method) == null, "Duplicate method");
        return result;
    }
    static String code(MethodNode method) {
        Map<LabelNode, Integer> labels = new IdentityHashMap<>();
        int index = 0;
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof LabelNode label) labels.put(label, index);
            if (insn.getOpcode() >= 0) index++;
        }
        List<String> code = new ArrayList<>();
        for (AbstractInsnNode insn : method.instructions) {
            if (insn.getOpcode() < 0) continue;
            String line = Integer.toString(insn.getOpcode());
            if (insn instanceof VarInsnNode n) line += ":" + n.var;
            else if (insn instanceof IntInsnNode n) line += ":" + n.operand;
            else if (insn instanceof TypeInsnNode n) line += ":" + n.desc;
            else if (insn instanceof FieldInsnNode n) line += ":" + n.owner + ":" + n.name + ":" + n.desc;
            else if (insn instanceof MethodInsnNode n) line += ":" + n.owner + ":" + n.name + ":" + n.desc + ":" + n.itf;
            else if (insn instanceof InvokeDynamicInsnNode n) line += ":" + n.name + ":" + n.desc + ":" + atom(n.bsm) + ":" + atom(n.bsmArgs);
            else if (insn instanceof LdcInsnNode n) line += ":" + atom(n.cst);
            else if (insn instanceof IincInsnNode n) line += ":" + n.var + ":" + n.incr;
            else if (insn instanceof JumpInsnNode n) line += ":" + labels.get(n.label);
            else if (insn instanceof TableSwitchInsnNode n) line += ":" + n.min + ":" + n.max + ":" + labels.get(n.dflt) + ":" + n.labels.stream().map(labels::get).toList();
            else if (insn instanceof LookupSwitchInsnNode n) line += ":" + n.keys + ":" + labels.get(n.dflt) + ":" + n.labels.stream().map(labels::get).toList();
            else if (insn instanceof MultiANewArrayInsnNode n) line += ":" + n.desc + ":" + n.dims;
            else need(insn instanceof InsnNode, "Unsupported instruction kind");
            code.add(line);
        }
        for (TryCatchBlockNode handler : method.tryCatchBlocks) {
            code.add("CATCH:" + labels.get(handler.start) + ":" + labels.get(handler.end) + ":" + labels.get(handler.handler) + ":" + handler.type);
        }
        return code.toString();
    }
    static Map<String, String> innerIdentity(ClassNode node) {
        Map<String, String> result = new TreeMap<>();
        for (InnerClassNode inner : node.innerClasses) {
            if (inner.name.equals(node.name) || OLD.contains(inner.name)
                || (Objects.equals(inner.outerName, node.name) && (inner.access & Opcodes.ACC_PRIVATE) == 0)) {
                result.put(inner.name, inner.outerName + "|" + inner.innerName + "|" + inner.access);
            }
        }
        return result;
    }
    static int compare(ClassNode old, ClassNode replacement) {
        need(old.name.equals(replacement.name) && old.version == replacement.version && old.access == replacement.access
             && Objects.equals(old.superName, replacement.superName) && old.interfaces.equals(replacement.interfaces)
             && Objects.equals(old.signature, replacement.signature)
             && annotations(old.visibleAnnotations).equals(annotations(replacement.visibleAnnotations))
             && annotations(old.invisibleAnnotations).equals(annotations(replacement.invisibleAnnotations)),
             "JVM class ABI changed: " + old.name);
        need(Objects.equals(old.outerClass, replacement.outerClass)
             && Objects.equals(old.outerMethod, replacement.outerMethod)
             && Objects.equals(old.outerMethodDesc, replacement.outerMethodDesc)
             && Objects.equals(old.nestHostClass, replacement.nestHostClass)
             && new HashSet<>(replacement.nestMembers == null ? List.of() : replacement.nestMembers)
                 .containsAll(old.nestMembers == null ? List.of() : old.nestMembers)
             && innerIdentity(old).equals(innerIdentity(replacement)),
             "Enclosing/inner/nest identity changed: " + old.name);
        Map<String, FieldNode> fields = new HashMap<>();
        for (FieldNode field : replacement.fields) fields.put(field.name + ":" + field.desc, field);
        for (FieldNode field : old.fields) {
            if ((field.access & Opcodes.ACC_PRIVATE) != 0) continue;
            FieldNode next = fields.get(field.name + ":" + field.desc);
            need(next != null && fieldAbi(field).equals(fieldAbi(next)), "Field ABI changed: " + old.name + "." + field.name);
        }
        MetadataAbi before = metadataAbi(old);
        MetadataAbi after = metadataAbi(replacement);
        need(before.canonical.equals(after.canonical) && before.inlineMethods.equals(after.inlineMethods),
             "Resolved Kotlin metadata ABI changed: " + old.name);
        Map<String, MethodNode> next = methods(replacement);
        int bodies = 0;
        for (MethodNode method : old.methods) {
            if ((method.access & Opcodes.ACC_PRIVATE) != 0 || method.name.equals("<clinit>")) continue;
            MethodNode value = next.get(method.name + method.desc);
            need(value != null && methodAbi(method).equals(methodAbi(value)), "Method ABI changed: " + old.name + "." + method.name + method.desc);
            boolean defaultBody = method.name.endsWith("$default") || method.desc.contains("Lkotlin/jvm/internal/DefaultConstructorMarker;");
            if (defaultBody || before.inlineMethods.contains(method.name + method.desc)) {
                need(code(method).equals(code(value)), "Default/inline body changed: " + old.name + "." + method.name);
                bodies++;
            }
        }
        return bodies;
    }

    static String resolve(Map<String, ClassNode> graph, String owner, String name, String desc, boolean field, Set<String> seen) {
        if (!seen.add(owner)) return "CYCLE:" + owner;
        ClassNode node = graph.get(owner);
        if (node == null) return "PINNED_EXTERNAL_BOUNDARY:" + owner;
        if (field) {
            for (FieldNode member : node.fields) if (member.name.equals(name) && member.desc.equals(desc)) return owner + ":" + fieldAbi(member);
        } else {
            for (MethodNode member : node.methods) if (member.name.equals(name) && member.desc.equals(desc)) return owner + ":" + methodAbi(member);
            if (name.equals("<init>")) return "MISSING_CONSTRUCTOR:" + owner;
        }
        List<String> paths = new ArrayList<>();
        if (node.superName != null) paths.add(resolve(graph, node.superName, name, desc, field, seen));
        for (String iface : node.interfaces) paths.add(resolve(graph, iface, name, desc, field, new HashSet<>(seen)));
        return owner + paths;
    }
    static int reference(Map<String, ClassNode> before, Map<String, ClassNode> after, String owner, String name, String desc, boolean field) {
        if (!OLD.contains(owner)) return 0;
        need(after.containsKey(owner), "Retained reference lost its class owner");
        String was = resolve(before, owner, name, desc, field, new HashSet<>());
        String now = resolve(after, owner, name, desc, field, new HashSet<>());
        need(was.equals(now) && !was.contains("MISSING_CONSTRUCTOR:"), "Retained member resolution changed: " + owner + "." + name + desc);
        return 1;
    }
    static int constantRefs(Object constant, Map<String, ClassNode> before, Map<String, ClassNode> after) {
        if (constant instanceof Handle handle) {
            int tag = handle.getTag();
            return reference(before, after, handle.getOwner(), handle.getName(), handle.getDesc(),
                             tag >= Opcodes.H_GETFIELD && tag <= Opcodes.H_PUTSTATIC);
        }
        if (constant instanceof ConstantDynamic dynamic) {
            int count = constantRefs(dynamic.getBootstrapMethod(), before, after);
            for (int i = 0; i < dynamic.getBootstrapMethodArgumentCount(); i++) count += constantRefs(dynamic.getBootstrapMethodArgument(i), before, after);
            return count;
        }
        return 0;
    }

    static Map<String, Object> prove(String mode, Path baseline, Path output) throws Exception {
        Map<String, byte[]> base = payload(baseline);
        Map<String, ClassNode> old = headers(base);
        need(owned(old, BUTTON).equals(OLD), "SourceFile ownership is not exactly the six recorded owners");
        need(owned(old, PAINTER).isEmpty() && !old.containsKey(NEW), "Painter already exists in baseline");
        ModuleProof full = module(base.get(MODULE), base.keySet(), false);
        Map<String, Object> result = new TreeMap<>();
        result.put("mode", mode); result.put("oldOwners", OLD.stream().map(name -> name + ".class").sorted().toList());
        result.put("basePayloadCount", base.size()); result.put("fullModuleSha256", sha(base.get(MODULE)));
        result.put("fullModulePackageParts", full.packageParts);
        if (mode.equals("baseline")) return result;
        need(mode.equals("qualify") && output != null, "Unsupported proof mode");
        Map<String, byte[]> emitted = new TreeMap<>();
        try (var paths = Files.walk(output)) {
            for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
                need(!Files.isSymbolicLink(path), "Emitted output alias");
                String name = output.relativize(path).toString().replace(File.separatorChar, '/');
                need(name.endsWith(".class") || name.equals(MODULE), "Unexpected emitted artifact: " + name);
                emitted.put(name, Files.readAllBytes(path));
            }
        }
        need(emitted.containsKey(MODULE), "Partial module missing");
        ModuleProof partial = module(emitted.get(MODULE), emitted.keySet(), true);
        need(partial.version.equals(full.version) && partial.flags == full.flags, "Module headers differ");
        Map<String, ClassNode> next = headers(emitted);
        need(next.keySet().containsAll(OLD) && next.containsKey(NEW), "Whole button/style or painter owner missing");
        for (ClassNode node : next.values()) {
            need(node.version == Opcodes.V17, "Emitted Kotlin class target differs");
            need(BUTTON.equals(node.sourceFile) || PAINTER.equals(node.sourceFile), "Unexpected emitted SourceFile");
            need(!old.containsKey(node.name) || OLD.contains(node.name), "Emitted class collides with retained runtime");
            metadataAbi(node);
        }
        need(owned(next, BUTTON).containsAll(OLD) && owned(next, PAINTER).contains(NEW), "New SourceFile ownership differs");
        int defaultInlineBodies = 0;
        for (String name : OLD) {
            defaultInlineBodies += compare(parse(base.get(name + ".class"), true), parse(emitted.get(name + ".class"), true));
        }
        Map<String, ClassNode> combined = new TreeMap<>(old);
        OLD.forEach(combined::remove); combined.putAll(next);
        int retainedReferences = 0;
        for (var entry : base.entrySet()) {
            if (!entry.getKey().endsWith(".class") || OLD.contains(entry.getKey().substring(0, entry.getKey().length() - 6))) continue;
            ClassNode node = parse(entry.getValue(), true);
            for (MethodNode method : node.methods) {
                for (AbstractInsnNode insn : method.instructions) {
                    if (insn instanceof FieldInsnNode n) retainedReferences += reference(old, combined, n.owner, n.name, n.desc, true);
                    else if (insn instanceof MethodInsnNode n) retainedReferences += reference(old, combined, n.owner, n.name, n.desc, false);
                    else if (insn instanceof LdcInsnNode n) retainedReferences += constantRefs(n.cst, old, combined);
                    else if (insn instanceof InvokeDynamicInsnNode n) {
                        retainedReferences += constantRefs(n.bsm, old, combined);
                        for (Object arg : n.bsmArgs) retainedReferences += constantRefs(arg, old, combined);
                    }
                }
            }
        }
        result.put("newOwners", next.keySet().stream().map(name -> name + ".class").toList());
        result.put("newOwnership", next.values().stream().map(node -> List.of(node.name + ".class", node.sourceFile)).toList());
        result.put("retainedMemberReferencesChecked", retainedReferences);
        result.put("defaultAndInlineBodiesCompared", defaultInlineBodies);
        result.put("partialModulePackageParts", partial.packageParts);
        result.put("partialModuleMetadataParts", partial.metadataParts);
        result.put("partialModuleSha256", sha(emitted.get(MODULE)));
        result.put("kotlinMetadataAbi", "Resolved public/protected/internal model reserialized after private-member filtering");
        result.put("referenceBoundary", "Exact preserved UI hierarchy or identical pinned external superclass/interface boundary");
        result.put("status", "ABI_OWNERSHIP_AND_EMPTY_PARTIAL_MODULE_PROVED");
        return result;
    }
    static String json(Object value) {
        if (value == null) return "null";
        if (value instanceof Number || value instanceof Boolean) return value.toString();
        if (value instanceof Map<?, ?> map) {
            List<String> items = new ArrayList<>();
            map.forEach((key, item) -> items.add(json(key.toString()) + ":" + json(item)));
            return "{" + String.join(",", items) + "}";
        }
        if (value instanceof Collection<?> collection) return "[" + String.join(",", collection.stream().map(UiAbiProof::json).toList()) + "]";
        StringBuilder result = new StringBuilder("\"");
        for (char ch : value.toString().toCharArray()) {
            if (ch == '\\' || ch == '"') result.append('\\').append(ch);
            else if (ch < 32) result.append(String.format("\\u%04x", (int) ch));
            else result.append(ch);
        }
        return result.append('"').toString();
    }
    public static void main(String[] args) throws Exception {
        need(args.length == 2 || args.length == 3, "Expected baseline|qualify baseline.jar [fresh classes]");
        System.out.println(json(prove(args[0], Path.of(args[1]), args.length == 3 ? Path.of(args[2]) : null)));
    }
}
