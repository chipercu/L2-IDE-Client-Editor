package dev.chipercu.l2;

import acmi.l2.clientmod.io.RandomAccessFile;
import acmi.l2.clientmod.io.UnrealPackage;
import com.google.gson.JsonParser;
import io.airlift.compress.zstd.ZstdDecompressor;

import javax.imageio.ImageIO;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class TestExport {
    public static void main(String[] args) throws Exception {
        var root = Files.createDirectories(Path.of(args[0]));
        var input = Files.createDirectory(root.resolve("input"));
        var file = input.resolve("Demo.utx");
        var io = new RandomAccessFile(file.toFile(), false, StandardCharsets.US_ASCII);
        try (var pkg = UnrealPackage.create(io, 132, 40)) {
            pkg.addNameEntries("Format", "Rate", "Solid", "Diffuse", "Opacity", "AlphaRef", "FallbackMaterial");
            var tex = ByteBuffer.allocate(170).order(ByteOrder.LITTLE_ENDIAN);
            tex.put((byte)pkg.nameReference("Format")).put((byte)1).put((byte)5).put((byte)0);
            tex.position(tex.position()+98);
            tex.put((byte)2).putInt(0).put((byte)16);
            for (int i = 0; i < 4; i++) tex.putInt(0xffff8040);
            tex.putInt(2).putInt(2).putShort((short)0x101);
            tex.putInt(0).put((byte)4).putInt(0x40201008)
                    .putInt(1).putInt(1).putShort((short)0);
            pkg.addExportEntry("Swatch", "Engine.Texture", null, Arrays.copyOf(tex.array(), tex.position()), 0);
            pkg.addExportEntry("Coating", "Engine.Shader", null,
                    new byte[]{(byte)pkg.nameReference("Diffuse"),5,1,(byte)pkg.nameReference("Opacity"),5,1,
                            (byte)pkg.nameReference("AlphaRef"),1,35,
                            (byte)pkg.nameReference("FallbackMaterial"),5,0,0}, 0);
            for (String name : List.of("Spark", "Smoke")) {
                pkg.addExportEntry(name, "Engine.SpriteEmitter", null,
                        new byte[]{(byte)pkg.nameReference("Solid"), (byte)0x83,
                                (byte)pkg.nameReference("Rate"), 0x22, 42, 0, 0, 0, 0}, 0);
            }
            pkg.addExportEntry("Triangle", "Engine.StaticMesh", null, triangle(), 0);
        }
        byte[] before = Files.readAllBytes(file);
        Files.write(input.resolve("Broken.ukx"), new byte[60]);
        var result = Exporter.run(input, root, EnumSet.allOf(Exporter.Kind.class), "", Exporter.Format.PNG, s -> {});
        var folder = result.folder();
        var report = JsonParser.parseString(Files.readString(folder.resolve("manifest.json"))).getAsJsonObject();
        assert result.exported() == 5 && result.errors() == 1 : report;
        for (var item : report.getAsJsonArray("assets")) {
            var asset = item.getAsJsonObject();
            Path out = folder.resolve(asset.get("path").getAsString());
            switch (asset.get("kind").getAsString()) {
                case "EFFECT" -> {
                    String line = new String(Files.readAllBytes(out), asset.get("offset").getAsInt(),
                            asset.get("length").getAsInt(), StandardCharsets.UTF_8);
                    var object = JsonParser.parseString(line).getAsJsonObject();
                    assert object.get("name").equals(asset.get("name"));
                    assert object.getAsJsonArray("properties").get(0).getAsJsonObject().get("value").getAsBoolean();
                    assert object.getAsJsonArray("properties").get(1).getAsJsonObject().get("value").getAsInt() == 42;
                }
                case "TEXTURE" -> { assert ImageIO.read(out.toFile()).getRGB(0,0) == 0xffff8040; }
                case "MATERIAL" -> {
                    var shader = JsonParser.parseString(Files.readString(out)).getAsJsonObject();
                    assert shader.getAsJsonObject("renderState").get("AlphaRef").getAsInt() == 35;
                    assert shader.getAsJsonArray("inputs").get(2).getAsJsonObject().get("status").getAsString().equals("null");
                }
                case "STATIC" -> {
                    var b = ByteBuffer.wrap(Files.readAllBytes(out)).order(ByteOrder.LITTLE_ENDIAN);
                    assert b.getInt() == 0x46546c67 && b.getInt() == 2 && b.getInt() == b.limit();
                    int bin = 28 + b.getInt();
                    assert b.getFloat(bin + 12) == 1 && b.getFloat(bin + 32) == 1;
                }
                default -> throw new AssertionError(asset);
            }
        }
        var second = Exporter.run(file, root, EnumSet.of(Exporter.Kind.EFFECT), "smok", Exporter.Format.KTX2, s -> {});
        assert second.exported() == 1 && second.errors() == 0 && !second.folder().equals(folder);
        var graph = Exporter.run(file, root, EnumSet.of(Exporter.Kind.MATERIAL, Exporter.Kind.TEXTURE),
                "coating", Exporter.Format.BOTH, s -> {});
        assert graph.exported() == 2 && graph.errors() == 0 && graph.materialWarnings() == 0 : graph;
        var nodes = JsonParser.parseString(Files.readString(graph.folder().resolve("materials.json")))
                .getAsJsonObject().getAsJsonArray("nodes");
        assert nodes.size() == 2;
        var link = nodes.get(0).getAsJsonObject().getAsJsonArray("inputs").get(0).getAsJsonObject();
        assert link.get("status").getAsString().equals("resolved");
        assert link.getAsJsonObject("input").get("target").getAsString().equals("demo.swatch");
        var variants = nodes.get(1).getAsJsonObject().getAsJsonObject("texture").getAsJsonObject("variants");
        assert Files.exists(graph.folder().resolve(variants.get("png").getAsString()));
        for (String space : List.of("linear", "srgb")) {
            var data = Files.readAllBytes(graph.folder().resolve(variants.get(space).getAsString()));
            var ktx = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            assert ktx.getInt(12) == (space.equals("srgb") ? 43 : 37);
            assert ktx.getInt(40) == 2 && ktx.getInt(44) == 2;
            assert ktx.getLong(104) < ktx.getLong(80);
            for (int i = 0; i < 2; i++) {
                int start = 80 + i*24;
                byte[] raw = new byte[i == 0 ? 16 : 4];
                int n = new ZstdDecompressor().decompress(data, (int) ktx.getLong(start),
                        (int) ktx.getLong(start+8), raw, 0, raw.length);
                assert n == raw.length;
                assert ByteBuffer.wrap(raw).getInt() == (i == 0 ? 0xff8040ff : 0x20100840);
            }
        }
        var only = Exporter.run(file, root, EnumSet.of(Exporter.Kind.MATERIAL), "", Exporter.Format.KTX2, s -> {});
        assert only.exported() == 1 && Files.readString(only.folder().resolve("materials.json")).contains("\"excluded\"");
        for (Path source : List.of(file, folder.resolve("manifest.json"), graph.folder())) {
            var catalog = AssetCatalog.open(source);
            var material = catalog.find("DEMO.coating");
            assert catalog.ports(material).size() == 3;
            var color = catalog.load(material);
            assert color.image().getRGB(0,0) == 0xffff8040;
            var renderer = new MeshRenderer(AssetCatalog.sphere(color), null);
            var sphere = renderer.render(128,128,0,0,1,false,false,null,0);
            assert (sphere.getRGB(64,64) >>> 24) == 255;
            var triangle = catalog.find("Demo.Triangle");
            if (triangle != null) assert catalog.load(triangle).mesh().vertices.length == 9;
        }
        testAnimation(root);
        assert Arrays.equals(before, Files.readAllBytes(file));

        for (int format : new int[]{3,7,8}) {
            var block = ByteBuffer.allocate(format == 3 ? 8 : 16).order(ByteOrder.LITTLE_ENDIAN);
            if (format != 3) block.putLong(format == 7 ? -1L : 255L);
            block.putInt(0xf800).putInt(0).flip();
            assert Textures.decode(block, format, 3, 2, null).getRGB(2,1) == 0xffff0000;
        }
        System.out.println("Export, preview, KTX2, material graph, GLB, skinning, animation and filter tests passed");
    }

    private static void testAnimation(Path root) throws Exception {
        Glb mesh = new Glb("Rig");
        mesh.bone("Root", 0, new float[3], new float[]{0,0,0,1});
        mesh.geometry(new float[]{0,0,0, 1,0,0, 0,1,0}, new float[]{0,0,1, 0,0,1, 0,0,1},
                new float[6], new int[12], new float[]{1,0,0,0, 1,0,0,0, 1,0,0,0},
                List.of(new Meshes.Section(0,0,3,0,null)), new int[]{0,1,2}, Map.of());
        Glb motion = new Glb("Motion");
        motion.bone("root", 0, null, null);
        var clip = motion.new Clip();
        clip.channel(0, new float[]{0,1}, new float[]{0,0,0, 2,0,0}, 3);
        clip.finish("Move", Map.of());
        Path glb = root.resolve("Motion.glb");
        motion.write(glb);
        PreviewGlb model = mesh.preview();
        for (var animation : List.of(motion.preview(), PreviewGlb.read(glb))) {
            var frame = model.pose(animation.clip(0, model), .5f);
            assert frame.positions()[0] == 1 && frame.positions()[3] == 2;
            assert frame.bones()[0].x == 1;
        }
    }

    private static byte[] triangle() {
        var b = ByteBuffer.allocate(240).order(ByteOrder.LITTLE_ENDIAN);
        b.position(42);
        b.put((byte)1).putInt(0).putShort((short)0).putShort((short)0).putShort((short)2)
                .putShort((short)1).putShort((short)1);
        b.position(b.position()+25);
        b.put((byte)3);
        for (int i = 0; i < 3; i++)
            b.putFloat(i == 1 ? 100 : 0).putFloat(i == 2 ? 100 : 0).putFloat(0)
                    .putFloat(0).putFloat(0).putFloat(1);
        b.position(b.position()+15);
        b.put((byte)3).putShort((short)0).putShort((short)1).putShort((short)2).putInt(0);
        return Arrays.copyOf(b.array(), b.position());
    }
}
