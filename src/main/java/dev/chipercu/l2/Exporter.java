package dev.chipercu.l2;

import acmi.l2.clientmod.io.RandomAccessFile;
import acmi.l2.clientmod.io.UnrealPackage;
import acmi.l2.clientmod.io.UnrealPackage.ExportEntry;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.BufferedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

import static dev.chipercu.l2.Reader.check;

public final class Exporter {
    enum Format { KTX2, BOTH, PNG }
    enum Kind {
        TEXTURE("ktx2"), STATIC("glb"), SKIN("glb"), ANIMATION("glb"), EFFECT("jsonl"), MATERIAL("json");
        final String ext;
        Kind(String ext) { this.ext = ext; }
    }
    static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();
    static final Set<String> SUFFIXES = Set.of("utx", "usx", "ukx", "u", "unr");
    record Asset(String source, String name, String type, Kind kind, String path, Long offset, Integer length) {}
    record Result(Path folder, int exported, int errors, int skippedKeys, int invalidUv, int materialWarnings) {}
    private final Materials materials = new Materials();
    private int skippedKeys;
    private int invalidUv;
    private final List<String> warnings = new ArrayList<>();
    private final List<Asset> assets = new ArrayList<>();
    private final List<Map<String, Object>> packages = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();

    static boolean supported(Path file) {
        if (file.getFileName() == null) return false;
        String s = file.getFileName().toString();
        int dot = s.lastIndexOf('.');
        return dot > 0 && SUFFIXES.contains(s.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    static boolean matches(String name, String filter) {
        String key = name.toLowerCase(Locale.ROOT);
        return filter.startsWith("=") ? key.equalsIgnoreCase(filter.substring(1))
                : key.contains(filter.toLowerCase(Locale.ROOT));
    }

    static Kind classify(String type) {
        String last = type.substring(type.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        return switch (last) {
            case "texture" -> Kind.TEXTURE;
            case "staticmesh" -> Kind.STATIC;
            case "skeletalmesh" -> Kind.SKIN;
            case "meshanimation" -> Kind.ANIMATION;
            case "shader", "combiner", "finalblend", "texpanner", "texrotator", "texscaler",
                    "texoscillator", "constantcolor", "animatedsprite", "facingshader", "cubemap",
                    "texenvmap", "texoscillatortriggered", "fadecolor", "texcoordsource",
                    "colormodifier", "l2colormodifier", "opacitymodifier", "glowmodifier",
                    "materialswitch", "materialsequence", "bumpshader", "colormask", "terrainmaterial",
                    "custommakedmaterial", "userdefinablematerial", "texpannertriggered" -> Kind.MATERIAL;
            default -> last.endsWith("emitter") || last.endsWith("particle") ? Kind.EFFECT : null;
        };
    }

    static Result run(Path input, Path output, Set<Kind> kinds, String filter, Format format, Consumer<String> progress)
            throws IOException {
        check(!kinds.isEmpty(), "Выберите типы ресурсов");
        List<Path> files;
        try (var paths = Files.walk(input)) {
            files = paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(Exporter::supported).sorted().toList();
        }
        check(!files.isEmpty(), "Пакеты не найдены");
        Files.createDirectories(output);
        Path folder = Files.createTempDirectory(output, "l2-");
        Exporter batch = new Exporter();
        int index = 0;
        for (Path file : files) {
            String src = (Files.isDirectory(input) ? input.relativize(file) : file.getFileName())
                    .toString().replace('\\', '/');
            String group = (++index) + "-" + safe(file.getFileName().toString());
            progress.accept(index + "/" + files.size() + "  " + src);
            try {
                batch.read(file, src, group, folder, kinds, filter.toLowerCase(Locale.ROOT), progress);
            } catch (RuntimeException | IOException e) {
                if (canceled(e)) throw (RuntimeException) e;
                batch.errors.add(src + " — " + e);
            }
        }
        var manifest = new LinkedHashMap<String,Object>();
        int previous = batch.warnings.size();
        if (kinds.contains(Kind.MATERIAL) || kinds.contains(Kind.TEXTURE)) {
            batch.materials.write(folder, kinds, filter, format, progress, batch.assets, batch.warnings, batch.errors);
            manifest.put("materialGraph", "materials.json");
            manifest.put("textureFormat", format);
        }
        manifest.put("version", 2);
        manifest.put("meshAxes", "X,Z,Y");
        manifest.put("unitsPerMeter", 100);
        manifest.put("skippedKeys", batch.skippedKeys);
        manifest.put("invalidUv", batch.invalidUv);
        manifest.put("warnings", batch.warnings);
        manifest.put("packages", batch.packages);
        manifest.put("assets", batch.assets);
        manifest.put("errors", batch.errors);
        try (var writer = Files.newBufferedWriter(folder.resolve("manifest.json"))) {
            JSON.toJson(manifest, writer);
        }
        return new Result(folder, batch.assets.size(), batch.errors.size(), batch.skippedKeys, batch.invalidUv,
                batch.warnings.size() - previous);
    }

    private static boolean canceled(Throwable e) {
        return e instanceof java.util.concurrent.CancellationException
                || e.getClass().getName().equals("com.intellij.openapi.progress.ProcessCanceledException");
    }

    static UnrealPackage open(Path file) throws IOException {
        long length = Files.size(file);
        check(length >= 56 && length <= Integer.MAX_VALUE, "Invalid package length");
        var io = new RandomAccessFile(file.toFile(), true, UnrealPackage.getDefaultCharset()) {
            @Override public String readLine() {
                int n = readCompactInt();
                check(n >= -8192 && n <= 16384, "Invalid name length");
                if (n == 0) return "";
                byte[] bytes = new byte[n < 0 ? -2 * n : n];
                readFully(bytes);
                return new String(bytes, 0, bytes.length - (n < 0 ? 2 : 1),
                        n < 0 ? StandardCharsets.UTF_16LE : getCharset());
            }
        };
        try {
            check(io.readInt() == UnrealPackage.UNREAL_PACKAGE_MAGIC, "Unsupported package");
            for (int at : new int[]{12, 20, 28, 52}) {
                io.setPosition(at);
                int count = io.readInt();
                check(count >= 0 && count <= Math.min(length / 4, 1000000), "Invalid table size");
            }
            return new UnrealPackage(io);
        } catch (RuntimeException e) {
            io.close();
            throw e;
        }
    }

    private void read(Path file, String source, String group, Path folder, Set<Kind> kinds,
                      String filter, Consumer<String> progress) throws IOException {
        long length = Files.size(file);
        try (var pkg = open(file); var effects = new Effects(folder, group)) {
            packages.add(Map.of("source", source, "version", pkg.getVersion(), "license", pkg.getLicense(),
                    "objects", pkg.getExportTable().size()));
            for (var entry : pkg.getExportTable()) {
                String name = "#" + entry.getIndex();
                try {
                    String type = entry.getFullClassName();
                    Kind kind = classify(type);
                    if (kind == Kind.MATERIAL || kind == Kind.TEXTURE) {
                        if (kinds.contains(Kind.MATERIAL) || kinds.contains(Kind.TEXTURE)) {
                            name = entry.getObjectFullName();
                            progress.accept(name);
                            check((long) entry.getOffset() + entry.getSize() <= length, "Object exceeds file size");
                            String stem = group + "/" + kind.name().toLowerCase(Locale.ROOT) + "/"
                                    + entry.getIndex() + "-" + safe(entry.getObjectName().getName());
                            materials.collect(file, source, entry, kind, stem);
                        }
                        continue;
                    }
                    if (kind == null || !kinds.contains(kind)) continue;
                    name = entry.getObjectFullName();
                    if (!matches(name, filter)) continue;
                    progress.accept(name);
                    check((long) entry.getOffset() + entry.getSize() <= length, "Object exceeds file size");
                    if (kind == Kind.EFFECT) {
                        assets.add(effects.append(source, entry));
                        continue;
                    }
                    String path = group + "/" + kind.name().toLowerCase(Locale.ROOT) + "/"
                            + entry.getIndex() + "-" + safe(entry.getObjectName().getName()) + "." + kind.ext;
                    Path target = folder.resolve(path);
                    Files.createDirectories(target.getParent());
                    export(entry, kind, target);
                    assets.add(new Asset(source, name, type, kind, path, null, null));
                } catch (RuntimeException | IOException ex) {
                    if (canceled(ex)) throw (RuntimeException) ex;
                    errors.add(source + " / " + name + " — " + ex);
                }
            }
        }
    }

    private static final class Effects implements AutoCloseable {
        final String path;
        final Path file;
        BufferedOutputStream output;
        long offset;

        Effects(Path folder, String group) {
            path = group + "/effects.jsonl";
            file = folder.resolve(path);
        }

        Asset append(String source, ExportEntry entry) throws IOException {
            Reader r = new Reader(entry);
            var tags = Tags.read(r);
            byte[] line = JSON.toJson(Map.of("name", entry.getObjectFullName(), "class", entry.getFullClassName(),
                    "properties", tags, "nativeBytes", r.buf.remaining())).getBytes(StandardCharsets.UTF_8);
            if (output == null) {
                Files.createDirectories(file.getParent());
                output = new BufferedOutputStream(Files.newOutputStream(file));
            }
            Asset asset = new Asset(source, entry.getObjectFullName(), entry.getFullClassName(), Kind.EFFECT,
                    path, offset, line.length);
            output.write(line);
            output.write('\n');
            offset += line.length + 1L;
            return asset;
        }

        @Override public void close() throws IOException {
            if (output != null) output.close();
        }
    }

    private void export(ExportEntry entry, Kind kind, Path target) throws IOException {
        Reader r = new Reader(entry);
        var tags = Tags.read(r);
        switch (kind) {
            case TEXTURE, EFFECT, MATERIAL -> throw new IllegalArgumentException("Unexpected export " + kind);
            case STATIC, SKIN, ANIMATION -> {
                var glb = new Glb(entry.getObjectFullName());
                if (kind == Kind.ANIMATION) Animations.read(r, glb);
                else Meshes.read(r, glb, kind == Kind.SKIN, tags);
                glb.write(target);
                if (kind == Kind.STATIC) materials.includeSlots(tags);
                skippedKeys += glb.skippedKeys;
                invalidUv += glb.invalidUv;
                if (glb.skippedKeys > 0) warnings.add(entry.getObjectFullName()
                        + ": skipped " + glb.skippedKeys + " invalid animation keys");
                if (glb.invalidUv > 0) warnings.add(entry.getObjectFullName()
                        + ": replaced " + glb.invalidUv + " non-finite UV components with zero");
            }
        }
    }

    private static String safe(String name) {
        return name.substring(0, Math.min(name.length(), 72)).replaceAll("[^a-zA-Z0-9_.-]", "_")
                .replaceAll("[.]+$", "_");
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 2 || args.length > 4)
            throw new IllegalArgumentException("Usage: Exporter input output [filter] [--format=ktx2|both|png]");
        String filter = "";
        Format format = Format.KTX2;
        for (int i = 2; i < args.length; i++) {
            if (args[i].startsWith("--format=")) format = Format.valueOf(args[i].substring(9).toUpperCase(Locale.ROOT));
            else if (args[i].startsWith("--") || !filter.isEmpty()) throw new IllegalArgumentException(args[i]);
            else filter = args[i];
        }
        var result = run(Path.of(args[0]), Path.of(args[1]), EnumSet.allOf(Kind.class), filter, format, s -> {});
        System.out.println(result);
        if (result.errors > 0 || result.exported == 0) System.exit(1);
    }
}
