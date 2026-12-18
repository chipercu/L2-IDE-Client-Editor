package dev.chipercu.l2;

import acmi.l2.clientmod.io.UnrealPackage;
import com.google.gson.*;
import dev.chipercu.l2.Exporter.Kind;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.ref.SoftReference;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static dev.chipercu.l2.Reader.check;

/** Package tables and export manifests are indexed without decoding texture pixels or motion tracks. */
final class AssetCatalog {
    record Item(String name, String type, Kind kind, Path file, int index, Long offset, Integer length) {
        boolean original() { return index >= 0; }
        @Override public String toString() { return name; }
    }

    record Preview(BufferedImage image, PreviewGlb mesh, Map<Integer,BufferedImage> surfaces,
                   String details, String caption) {
        Preview channel(int channel) {
            if (channel == 0 || image == null) return this;
            var result = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++) {
                int pixel = image.getRGB(x,y);
                result.setRGB(x,y, channel == 1 ? pixel : (pixel >>> 24)*0x010101);
            }
            return new Preview(result, mesh, surfaces, details, caption);
        }
    }
    record Port(String label, Item target) {
        @Override public String toString() { return label; }
    }

    List<Port> ports(Item item) throws IOException {
        List<Port> ports = new ArrayList<>();
        ports.add(new Port("Базовый цвет", item));
        for (var raw : properties(item).getAsJsonArray("properties")) {
            var tag = raw.getAsJsonObject();
            if (tag.get("type").getAsInt() != 5 || !tag.get("value").isJsonPrimitive()) continue;
            var target = find(tag.get("value").getAsString());
            if (target == null || target.kind != Kind.MATERIAL && target.kind != Kind.TEXTURE) continue;
            String label = tag.get("name").getAsString();
            if (label.equalsIgnoreCase("Faces")) label += "[" + tag.get("index").getAsInt() + "]";
            ports.add(new Port(label + " · " + target.name, target));
        }
        return ports;
    }

    static Preview sphere(Preview sample) {
        int columns = 64, rows = 32, stride = columns + 1;
        float[] vertices = new float[(rows+1)*stride*3], uv = new float[(rows+1)*stride*2];
        int[] indices = new int[rows*columns*6];
        int k = 0;
        for (int j = 0; j <= rows; j++) for (int i = 0; i <= columns; i++) {
            int p = j*stride+i;
            double u = (double)i/columns, v = (double)j/rows;
            double theta = (u-.5)*2*Math.PI, phi = v*Math.PI;
            vertices[p*3] = (float)(Math.sin(phi)*Math.sin(theta));
            vertices[p*3+1] = (float)Math.cos(phi);
            vertices[p*3+2] = (float)(Math.sin(phi)*Math.cos(theta));
            uv[p*2] = (float)u;
            uv[p*2+1] = (float)v;
            if (i < columns && j < rows) {
                indices[k++] = p; indices[k++] = p+stride; indices[k++] = p+1;
                indices[k++] = p+1; indices[k++] = p+stride; indices[k++] = p+stride+1;
            }
        }
        var glb = new Glb("Material");
        glb.geometry(vertices, vertices, uv, null, null,
                List.of(new Meshes.Section(0, 0, indices.length, 0, null)), indices, Map.of());
        return new Preview(null, glb.preview(), Map.of(0, sample.image), sample.details, sample.caption);
    }
    private static final Gson PRETTY = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    final List<Item> items = new ArrayList<>();
    final List<String> failures = new ArrayList<>();
    private final Map<String,Item> lookup = new HashMap<>();
    private final Set<String> duplicates = new HashSet<>();
    private final Map<String,JsonObject> metadata = new HashMap<>();
    private SoftReference<PreviewGlb> motion = new SoftReference<>(null);
    private Item motionSource;

    static AssetCatalog open(Path path) throws IOException {
        var catalog = new AssetCatalog();
        if (Files.isDirectory(path) && Files.isRegularFile(path.resolve("manifest.json")))
            path = path.resolve("manifest.json");
        if (path.getFileName() != null && path.getFileName().toString().equalsIgnoreCase("manifest.json")) catalog.manifest(path);
        else if (Files.isRegularFile(path) && !Exporter.supported(path)) {
            String file = Materials.key(path.getFileName().toString());
            if (file.endsWith(".png") || file.endsWith(".ktx2"))
                catalog.add(new Item(file, "Image", Kind.TEXTURE, path, -1, null, null));
            else if (file.endsWith(".glb")) {
                var glb = PreviewGlb.read(path);
                Kind kind = glb.doc.animations() != null ? Kind.ANIMATION
                        : glb.parents.length > 0 ? Kind.SKIN : Kind.STATIC;
                catalog.add(new Item(file, "GLB", kind, path, -1, null, null));
            } else throw new IOException("Откройте пакет, папку клиента или manifest.json");
        } else try (var files = Files.walk(path)) {
            for (Path file : files.filter(Exporter::supported).filter(Files::isRegularFile).sorted().toList()) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Cancelled");
                try (var pkg = Exporter.open(file)) {
                    for (var entry : pkg.getExportTable()) {
                        String type = entry.getFullClassName();
                        Kind kind = Exporter.classify(type);
                        if (kind != null) catalog.add(new Item(entry.getObjectFullName(), type, kind,
                                file, entry.getIndex(), null, null));
                    }
                } catch (RuntimeException | IOException ex) {
                    catalog.failures.add(file.getFileName() + " — " + ex);
                }
            }
        }
        catalog.items.sort(Comparator.comparing(Item::kind).thenComparing(Item::name, String.CASE_INSENSITIVE_ORDER));
        return catalog;
    }

    private void add(Item item) {
        items.add(item);
        String id = Materials.key(item.name);
        if (lookup.putIfAbsent(id, item) != null) duplicates.add(id);
    }

    Item find(String name) {
        if (name == null) return null;
        String id = Materials.key(name);
        return duplicates.contains(id) ? null : lookup.get(id);
    }

    private static Path local(Path root, String name) throws IOException {
        Path file = root.resolve(name).normalize();
        check(file.startsWith(root) && !Path.of(name).isAbsolute(), "Invalid asset path");
        if (Files.exists(file)) check(file.toRealPath().startsWith(root), "External asset path");
        return file;
    }

    private void manifest(Path path) throws IOException {
        Path root = path.toRealPath().getParent();
        try (var stream = Files.newBufferedReader(path)) {
            var report = JsonParser.parseReader(stream).getAsJsonObject();
            int version = report.get("version").getAsInt();
            check(version == 1 || version == 2, "Unsupported manifest");
            Map<String,Path> resolved = new HashMap<>();
            for (var asset : report.getAsJsonArray("assets")) {
                var row = Exporter.JSON.fromJson(asset, Exporter.Asset.class);
                Path file = resolved.get(row.path());
                if (file == null) {
                    file = local(root, row.path());
                    resolved.put(row.path(), file);
                }
                add(new Item(row.name(), row.type(), row.kind(), file, -1, row.offset(), row.length()));
            }
            if (report.has("materialGraph")) {
                try (var reader = Files.newBufferedReader(local(root, report.get("materialGraph").getAsString()))) {
                    var graph = JsonParser.parseReader(reader).getAsJsonObject();
                    for (var raw : graph.getAsJsonArray("nodes")) {
                        var node = raw.getAsJsonObject();
                        metadata.put(node.get("id").getAsString(), node);
                    }
                }
            }
        }
    }

    PreviewGlb model(Item item) throws IOException {
        var cached = motion.get();
        if (item.equals(motionSource) && cached != null) return cached;
        PreviewGlb model;
        if (!item.original()) model = PreviewGlb.read(item.file);
        else try (var pkg = Exporter.open(item.file)) {
            Reader r = reader(pkg, item);
            var tags = Tags.read(r);
            var glb = new Glb(item.name);
            if (item.kind == Kind.ANIMATION) Animations.read(r, glb);
            else Meshes.read(r, glb, item.kind == Kind.SKIN, tags);
            model = glb.preview();
        }
        if (item.kind == Kind.ANIMATION) {
            motion = new SoftReference<>(model);
            motionSource = item;
        }
        return model;
    }

    private static Reader reader(UnrealPackage pkg, Item item) {
        var entry = pkg.getExportTable().get(item.index);
        check(entry.getObjectFullName().equals(item.name), "Пакет изменился, откройте его заново");
        return new Reader(entry);
    }

    private JsonObject properties(Item item) throws IOException {
        var stored = metadata.get(Materials.key(item.name));
        if (stored != null && !item.original()) return stored;
        if (item.original()) try (var pkg = Exporter.open(item.file)) {
            var r = reader(pkg, item);
            JsonObject result = new JsonObject();
            result.addProperty("name", item.name);
            result.addProperty("type", item.type);
            result.add("properties", Exporter.JSON.toJsonTree(Tags.read(r)));
            return result;
        }
        if (item.kind == Kind.TEXTURE) return new JsonObject();
        if (item.offset != null) {
            check(item.length > 0 && item.length <= 8*1024*1024, "Invalid record length");
            var data = ByteBuffer.allocate(item.length);
            try (var in = FileChannel.open(item.file)) {
                in.position(item.offset);
                while (data.hasRemaining()) if (in.read(data) < 0) throw new IOException("Truncated record");
            }
            return JsonParser.parseString(new String(data.array(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
        return JsonParser.parseString(Files.readString(item.file)).getAsJsonObject();
    }

    private BufferedImage texture(Item item) throws IOException {
        if (item.original()) try (var pkg = Exporter.open(item.file)) {
            Reader r = reader(pkg, item);
            return Textures.read(r, Tags.read(r)).images().get(0);
        }
        if (Materials.key(item.file.toString()).endsWith(".ktx2")) return Ktx2.preview(item.file);
        try (var stream = ImageIO.createImageInputStream(item.file.toFile())) {
            var decoder = ImageIO.getImageReadersByFormatName("png").next();
            try {
                decoder.setInput(stream);
                check((long)decoder.getWidth(0)*decoder.getHeight(0) <= 16777216, "Image too large");
                return decoder.read(0);
            } finally { decoder.dispose(); }
        }
    }

    private static BufferedImage solid(JsonElement value) {
        var rgba = value.getAsJsonObject().getAsJsonArray("rgba");
        int color = 0xff000000 | rgba.get(0).getAsInt() << 16 | rgba.get(1).getAsInt() << 8 | rgba.get(2).getAsInt();
        var image = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 128; y++) for (int x = 0; x < 128; x++) image.setRGB(x, y, color);
        return image;
    }

    private final class Resolver {
        final Map<Item,BufferedImage> cache = new HashMap<>();
        final List<String> notes = new ArrayList<>();
        final Set<Item> visited = new HashSet<>();

        BufferedImage surface(Item item) throws IOException {
            if (item == null || visited.size() >= 32 || !visited.add(item)) return null;
            try {
                if (cache.containsKey(item)) return cache.get(item);
                if (cache.size() >= 64) return null;
                BufferedImage image;
                if (item.kind == Kind.TEXTURE) image = texture(item);
                else if (item.kind == Kind.MATERIAL) {
                    Map<String,JsonElement> fields = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                    for (var raw : properties(item).getAsJsonArray("properties")) {
                        var p = raw.getAsJsonObject();
                        fields.putIfAbsent(p.get("name").getAsString(), p.get("value"));
                    }
                    image = null;
                    for (String key : List.of("Diffuse", "Material", "Material1", "Faces", "OrgTexture",
                            "SelfIllumination", "FallbackMaterial", "Color", "Color1", "Material2")) {
                        var value = fields.get(key);
                        if (value == null) continue;
                        if (value.isJsonObject() && value.getAsJsonObject().has("rgba")) image = solid(value);
                        else if (value.isJsonPrimitive()) image = surface(find(value.getAsString()));
                        if (image != null) {
                            notes.add(item.name + " → " + key + " → " + value);
                            break;
                        }
                    }
                } else return null;
                cache.put(item, image);
                return image;
            } finally { visited.remove(item); }
        }
    }

    Preview load(Item item) throws IOException {
        String heading = item.name + "\n" + item.type + "\n" + item.file + "\n\n";
        Resolver resolver = new Resolver();
        if (item.kind == Kind.MATERIAL || item.kind == Kind.TEXTURE) {
            BufferedImage image = resolver.surface(item);
            String caption = image == null ? "Нет доступного цветового входа"
                    : (item.kind == Kind.MATERIAL ? "Базовый цвет · " : "") + image.getWidth() + " × " + image.getHeight();
            return new Preview(image, null, Map.of(), heading + String.join("\n", resolver.notes)
                    + "\n" + PRETTY.toJson(properties(item)), caption);
        }
        if (item.kind == Kind.EFFECT) return new Preview(null, null, Map.of(),
                heading + PRETTY.toJson(properties(item)), "Свойства эмиттера");
        PreviewGlb model = model(item);
        var surfaces = new TreeMap<Integer,BufferedImage>();
        for (var entry : model.materials.entrySet()) {
            try {
                var image = resolver.surface(find(entry.getValue()));
                if (image != null) surfaces.put(entry.getKey(), image);
                else resolver.notes.add("Нет текстуры · " + entry.getValue());
            } catch (RuntimeException | IOException e) { resolver.notes.add(entry.getValue() + " — " + e); }
        }
        int triangles = model.sections.stream().mapToInt(s -> s.indices().length/3).sum();
        String caption = item.kind == Kind.ANIMATION ? model.doc.animations().length + " клипов"
                : model.vertices.length/3 + " вершин · " + triangles + " треугольников · " + surfaces.size() + " текстур";
        if (model.parents.length > 0) caption += " · " + model.parents.length + " костей";
        return new Preview(null, model, surfaces, heading + caption + "\n" + String.join("\n", resolver.notes)
                + "\n" + (model.doc.meshes() == null ? "" : PRETTY.toJson(model.doc.meshes()[0].extras())), caption);
    }
}
