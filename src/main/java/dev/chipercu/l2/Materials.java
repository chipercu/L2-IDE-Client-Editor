package dev.chipercu.l2;

import acmi.l2.clientmod.io.UnrealPackage.ExportEntry;
import dev.chipercu.l2.Exporter.Asset;
import dev.chipercu.l2.Exporter.Format;
import dev.chipercu.l2.Exporter.Kind;

import javax.imageio.ImageIO;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.function.Consumer;

import static dev.chipercu.l2.Reader.check;

/** Offline UE2 material graph. No package objects or pixel buffers survive the inventory pass. */
final class Materials {
    private static final Set<String> DATA = Set.of("opacity", "mask", "normalmap", "specularitymask",
            "specularmap", "selfilluminationmask", "bumpmaterial", "masktexture");
    private static final Set<String> COLOR = Set.of("diffuse", "selfillumination", "detail", "specular", "faces");
    private static final Set<String> STATE = Set.of("alphatest", "alpharef", "outputblending",
            "framebufferblending", "twosided", "treatastwosided", "ztest", "zwrite", "balphatexture",
            "bmasked", "btwosided", "alphablend", "rendertwosided");
    private static final Set<String> SAMPLER = Set.of("uclampmode", "vclampmode", "minfilter",
            "magfilter", "mipfilter", "uclamp", "vclamp");
    private static final Set<String> OPERATIONS = Set.of("combineoperation", "alphaoperation", "invertmask",
            "modulate2x", "modulate4x", "alphaop", "colorop");
    private final Map<String,Node> nodes = new TreeMap<>();
    private final Set<String> collisions = new TreeSet<>();
    private final Set<String> meshInputs = new TreeSet<>();
    private final Map<Path,Source> sources = new LinkedHashMap<>();

    private record Source(String path, String sha256, int version, int license) {}
    private record Input(String port, int index, int ref, String target, String usage) {}
    private record Link(Input input, String status) {}
    private record Level(int width, int height) {}
    private record Texture(int sourceFormat, List<Level> levels, Map<String,String> variants) {}
    private record Graph(String schema, int schemaVersion, Collection<Source> packages,
                         Collection<Node> nodes, Set<String> collisions) {}

    private static final class Node {
        final String id, name, type, source;
        final Kind kind;
        final int ref;
        final List<Tags.Property> properties;
        final List<Link> inputs = new ArrayList<>();
        final Map<String,Object> renderState = new TreeMap<>(), sampler = new TreeMap<>(),
                operations = new TreeMap<>(), parameters = new TreeMap<>();
        final transient String stem;
        final transient Path file;
        final transient List<Input> edges = new ArrayList<>();
        final transient Set<String> usages = new TreeSet<>();
        final int nativeBytes;
        Texture texture;
        String path;

        Node(Path file, String source, ExportEntry entry, Kind kind, String stem) {
            this.file = file;
            this.source = source;
            this.stem = stem;
            this.kind = kind;
            name = entry.getObjectFullName();
            id = key(name);
            type = entry.getFullClassName();
            ref = entry.getObjectReference();
            var reader = new Reader(entry);
            properties = Tags.read(reader);
            nativeBytes = reader.buf.remaining();
            for (var property : properties) {
                String port = property.name();
                String field = key(port);
                if (property.objectRef() != null) {
                    // Palette data is consumed when decoding P8, not a material input.
                    if (field.equals("palette")) continue;
                    String usage = DATA.contains(field) ? "linear" : COLOR.contains(field) ? "srgb" : "inherit";
                    edges.add(new Input(port, property.index(), property.objectRef(),
                            property.objectRef() == 0 ? null : key((String)property.value()), usage));
                } else {
                    var group = STATE.contains(field) ? renderState : SAMPLER.contains(field) ? sampler
                            : OPERATIONS.contains(field) ? operations : parameters;
                    group.put(property.index() == 0 ? port : port + "[" + property.index() + "]", property.value());
                }
            }
        }
    }

    static String key(String name) { return name.toLowerCase(Locale.ROOT); }

    void includeSlots(List<Tags.Property> tags) { meshInputs.addAll(slots(tags).values()); }

    static Map<Integer,String> slots(List<Tags.Property> tags) {
        Map<Integer,String> result = new TreeMap<>();
        for (var tag : tags) {
            if (!tag.name().equalsIgnoreCase("Materials") || !(tag.value() instanceof List<?> items)) continue;
            for (int i = 0; i < items.size(); i++) {
                if (!(items.get(i) instanceof List<?> fields)) continue;
                for (Object field : fields) {
                    if (field instanceof Tags.Property p && p.name().equalsIgnoreCase("Material")
                            && p.value() instanceof String name && !name.equalsIgnoreCase("None"))
                        result.put(i, key(name));
                }
            }
        }
        return result;
    }

    void collect(Path file, String source, ExportEntry entry, Kind kind, String stem) throws IOException {
        if (!sources.containsKey(file)) {
            var pkg = entry.getUnrealPackage();
            sources.put(file, new Source(source, hash(file), pkg.getVersion(), pkg.getLicense()));
        }
        Node node = new Node(file, source, entry, kind, stem);
        if (nodes.putIfAbsent(node.id, node) != null) collisions.add(node.id);
    }

    private static String hash(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(file), digest)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private Node target(Input edge) {
        return edge.target == null || collisions.contains(edge.target) ? null : nodes.get(edge.target);
    }

    // Propagate through UV modifiers, combiners and animated textures. Each node is visited at most
    // once per color space, including when AnimNext closes a loop.
    private void mark(Node start, String usage) {
        if (start == null || !start.usages.add(usage)) return;
        Deque<Node> queue = new ArrayDeque<>();
        queue.add(start);
        while (!queue.isEmpty()) {
            for (var edge : queue.removeFirst().edges) {
                Node next = target(edge);
                if (edge.usage.equals("inherit") && next != null && next.usages.add(usage)) queue.add(next);
            }
        }
    }

    private Map<String,Node> select(Set<Kind> kinds, String filter) {
        Set<String> incoming = new HashSet<>();
        var queue = new ArrayDeque<Node>();
        for (var node : nodes.values()) {
            if (collisions.contains(node.id)) continue;
            if (kinds.contains(node.kind) && (Exporter.matches(node.id, filter) || meshInputs.contains(node.id)))
                queue.add(node);
            for (var edge : node.edges) {
                if (edge.target != null) incoming.add(edge.target);
                if (!edge.usage.equals("inherit")) mark(target(edge), edge.usage);
            }
        }
        for (Node n : nodes.values()) if (!incoming.contains(n.id) && !collisions.contains(n.id)) mark(n, "srgb");
        var selected = new TreeMap<String,Node>();
        while (!queue.isEmpty()) {
            Node n = queue.removeFirst();
            if (selected.putIfAbsent(n.id, n) != null) continue;
            if (n.usages.isEmpty()) mark(n, "srgb");
            for (var edge : n.edges) {
                Node dependency = target(edge);
                if (dependency != null && kinds.contains(dependency.kind)) queue.add(dependency);
            }
        }
        return selected;
    }

    void write(Path folder, Set<Kind> kinds, String filter, Format format, Consumer<String> progress,
               List<Asset> assets, List<String> warnings, List<String> errors) throws IOException {
        for (String id : collisions) warnings.add("Ambiguous material ID: " + id);
        for (String id : meshInputs) if (!nodes.containsKey(id)) warnings.add("Missing mesh material: " + id);
        Map<String,Node> selected = select(kinds, filter);
        Map<Path,List<Node>> textures = new LinkedHashMap<>();
        for (var n : selected.values()) {
            if (n.kind == Kind.TEXTURE) textures.computeIfAbsent(n.file, k -> new ArrayList<>()).add(n);
            else n.path = n.stem + ".json";
        }
        for (var batch : textures.entrySet()) {
            try (var pkg = Exporter.open(batch.getKey())) {
                for (Node n : batch.getValue()) {
                    progress.accept(n.name);
                    try {
                        var entry = pkg.getExportTable().get(n.ref - 1);
                        check(n.name.equals(entry.getObjectFullName()), "Package changed during export");
                        encode(folder, n, entry, format);
                    } catch (RuntimeException | IOException ex) {
                        errors.add(n.source + " / " + n.name + " — " + ex);
                    }
                }
            }
        }
        selected.values().removeIf(n -> n.path == null);
        for (Node n : selected.values()) {
            progress.accept(n.name);
            for (Input input : n.edges) {
                String id = input.target;
                String status = id == null ? "null" : collisions.contains(id) ? "ambiguous"
                        : selected.containsKey(id) ? "resolved" : !nodes.containsKey(id) ? "missing"
                        : !kinds.contains(nodes.get(id).kind) ? "excluded" : "failed";
                n.inputs.add(new Link(input, status));
                if (!status.equals("resolved") && !status.equals("null") && !status.equals("excluded"))
                    warnings.add(n.id + "." + input.port + " -> " + id + " (" + status + ")");
            }
            if (n.kind == Kind.MATERIAL) {
                Path target = folder.resolve(n.path);
                Files.createDirectories(target.getParent());
                Files.writeString(target, Exporter.JSON.toJson(n));
            }
            assets.add(new Asset(n.source, n.name, n.type, n.kind, n.path, null, null));
        }
        var graph = new Graph("l2-material-ir", 1, sources.values(), selected.values(), collisions);
        try (var writer = Files.newBufferedWriter(folder.resolve("materials.json"))) {
            Exporter.JSON.toJson(graph, writer);
        }
    }

    private static void encode(Path folder, Node node, ExportEntry entry, Format format) throws IOException {
        var reader = new Reader(entry);
        Tags.read(reader);
        var chain = Textures.read(reader, node.properties);
        var levels = chain.images().stream().map(b -> new Level(b.getWidth(), b.getHeight())).toList();
        Files.createDirectories(folder.resolve(node.stem).getParent());
        Map<String,String> variants = new TreeMap<>();
        String primary = node.usages.contains("srgb") ? "srgb" : "linear";
        if (format != Format.PNG) {
            for (String usage : node.usages) {
                String file = node.stem + (usage.equals(primary) ? "" : "." + usage) + ".ktx2";
                Ktx2.write(folder.resolve(file), chain.images(), usage.equals("srgb"));
                variants.put(usage, file);
            }
        }
        if (format != Format.KTX2) {
            String png = node.stem + ".png";
            check(ImageIO.write(chain.images().get(0), "png", folder.resolve(png).toFile()), "PNG unavailable");
            variants.put("png", png);
        }
        node.texture = new Texture(chain.sourceFormat(), levels, variants);
        node.path = variants.get(format == Format.PNG ? "png" : primary);
    }
}
