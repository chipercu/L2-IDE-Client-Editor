package dev.chipercu.l2;

import acmi.l2.clientmod.io.RandomAccessFile;
import acmi.l2.clientmod.io.UnrealPackage;
import com.google.gson.JsonParser;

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
            pkg.addNameEntries("Format", "Rate", "Solid");
            var tex = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN);
            tex.put((byte)pkg.nameReference("Format")).put((byte)1).put((byte)5).put((byte)0);
            tex.position(tex.position()+98);
            tex.put((byte)1).putInt(0).put((byte)4).putInt(0xffff8040)
                    .putInt(1).putInt(1).putShort((short)0);
            pkg.addExportEntry("Swatch", "Engine.Texture", null, Arrays.copyOf(tex.array(), tex.position()), 0);
            for (String name : List.of("Spark", "Smoke")) {
                pkg.addExportEntry(name, "Engine.SpriteEmitter", null,
                        new byte[]{(byte)pkg.nameReference("Solid"), (byte)0x83,
                                (byte)pkg.nameReference("Rate"), 0x22, 42, 0, 0, 0, 0}, 0);
            }
            pkg.addExportEntry("Triangle", "Engine.StaticMesh", null, triangle(), 0);
        }
        byte[] before = Files.readAllBytes(file);
        Files.write(input.resolve("Broken.ukx"), new byte[60]);
        var result = Exporter.run(input, root, EnumSet.allOf(Exporter.Kind.class), "", s -> {});
        var folder = result.folder();
        var report = JsonParser.parseString(Files.readString(folder.resolve("manifest.json"))).getAsJsonObject();
        assert result.exported() == 4 && result.errors() == 1 : report;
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
                case "STATIC" -> {
                    var b = ByteBuffer.wrap(Files.readAllBytes(out)).order(ByteOrder.LITTLE_ENDIAN);
                    assert b.getInt() == 0x46546c67 && b.getInt() == 2 && b.getInt() == b.limit();
                    int bin = 28 + b.getInt();
                    assert b.getFloat(bin + 12) == 1 && b.getFloat(bin + 32) == 1;
                }
                default -> throw new AssertionError(asset);
            }
        }
        var second = Exporter.run(file, root, EnumSet.of(Exporter.Kind.EFFECT), "smok", s -> {});
        assert second.exported() == 1 && second.errors() == 0 && !second.folder().equals(folder);
        assert Arrays.equals(before, Files.readAllBytes(file));

        for (int format : new int[]{3,7,8}) {
            var block = ByteBuffer.allocate(format == 3 ? 8 : 16).order(ByteOrder.LITTLE_ENDIAN);
            if (format != 3) block.putLong(format == 7 ? -1L : 255L);
            block.putInt(0xf800).putInt(0).flip();
            assert Textures.decode(block, format, 3, 2, null).getRGB(2,1) == 0xffff0000;
        }
        System.out.println("Package, effects index, DXT, PNG, GLB, error isolation and filter tests passed");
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
