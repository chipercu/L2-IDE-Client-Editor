package dev.chipercu.l2;

import org.joml.Matrix4f;
import org.joml.Quaternionf;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;

import static dev.chipercu.l2.Reader.check;

/** One GLB per UE object. Bone indices are also node indices in both kinds of file. */
final class Glb {
    private final String name;
    private final Map<String,Object> doc = new LinkedHashMap<>();
    private final List<Map<String,Object>> nodes = new ArrayList<>();
    private final List<List<Integer>> children = new ArrayList<>();
    private final List<Integer> roots = new ArrayList<>();
    private final List<Object> views = new ArrayList<>(), accessors = new ArrayList<>();
    private final List<Object> animations = new ArrayList<>(), primitives = new ArrayList<>();
    private final List<Matrix4f> bind = new ArrayList<>();
    private final ByteArrayOutputStream bin = new ByteArrayOutputStream();
    private record Samples(int width, float[] data) {
        @Override public int hashCode() { return 31 * width + Arrays.hashCode(data); }
        @Override public boolean equals(Object other) {
            return other instanceof Samples s && s.width == width && Arrays.equals(s.data, data);
        }
    }
    private final Map<Samples,Integer> shared = new HashMap<>();
    int skippedKeys;
    int invalidUv;

    Glb(String name) {
        this.name = name;
        doc.put("asset", Map.of("version", "2.0", "generator", "L2 Client Asset Exporter"));
        doc.put("scene", 0);
        doc.put("scenes", List.of(Map.of("nodes", roots)));
        doc.put("nodes", nodes);
        doc.put("bufferViews", views);
        doc.put("accessors", accessors);
    }

    static float[] position(Reader r) {
        float x = r.f32(), y = r.f32(), z = r.f32();
        return new float[]{x / 100, z / 100, y / 100};
    }

    static float[] rotation(Reader r, boolean root) {
        float x = r.f32(), y = r.f32(), z = r.f32(), w = r.f32();
        // UE2 root orientations use the opposite convention to child bones.
        Quaternionf q = new Quaternionf(-x, -z, -y, w);
        if (root) q.conjugate();
        check(q.lengthSquared() > 1e-12f, "Invalid quaternion");
        q.normalize();
        return new float[]{q.x, q.y, q.z, q.w};
    }

    void bone(String label, int parent, float[] translation, float[] rotation) {
        int i = nodes.size();
        Map<String,Object> node = new LinkedHashMap<>();
        node.put("name", label);
        nodes.add(node);
        children.add(new ArrayList<>());
        if (i == 0) roots.add(i);
        else {
            check(parent >= 0 && parent < i, "Bad parent of " + label);
            children.get(parent).add(i);
            nodes.get(parent).put("children", children.get(parent));
        }
        if (translation != null) {
            node.put("translation", translation);
            node.put("rotation", rotation);
            Matrix4f m = i == 0 ? new Matrix4f() : new Matrix4f(bind.get(parent));
            bind.add(m.translate(translation[0], translation[1], translation[2])
                    .rotate(new Quaternionf(rotation[0], rotation[1], rotation[2], rotation[3])));
        }
    }

    void geometry(float[] vertices, float[] normals, float[] uv, int[] joints, float[] weights,
                  List<Meshes.Section> sections, int[] indices, Object extras) {
        Map<String,Integer> attributes = new LinkedHashMap<>();
        attributes.put("POSITION", floats(vertices, 3, true));
        attributes.put("NORMAL", floats(normals, 3, false));
        attributes.put("TEXCOORD_0", floats(uv, 2, false));
        Map<String,Object> mesh = new LinkedHashMap<>();
        mesh.put("name", name);
        mesh.put("mesh", 0);
        if (joints != null) {
            attributes.put("JOINTS_0", shorts(joints, 4));
            attributes.put("WEIGHTS_0", floats(weights, 4, false));
            float[] inverse = new float[bind.size() * 16];
            for (int i = 0; i < bind.size(); i++) bind.get(i).invert().get(inverse, i * 16);
            doc.put("skins", List.of(Map.of("joints", java.util.stream.IntStream.range(0, bind.size()).toArray(),
                    "inverseBindMatrices", floats(inverse, 16, false), "skeleton", 0)));
            mesh.put("skin", 0);
        }
        roots.add(nodes.size());
        nodes.add(mesh);
        for (var section : sections) {
            if (section.size() == 0) continue;
            int[] faces = Arrays.copyOfRange(indices, section.start(), section.start() + section.size());
            primitives.add(Map.of("attributes", attributes, "indices", shorts(faces, 1),
                    "extras", Map.of("materialSlot", section.slot())));
        }
        check(!primitives.isEmpty(), "No triangles");
        doc.put("meshes", List.of(Map.of("name", name, "primitives", primitives, "extras", extras)));
    }

    final class Clip {
        private final List<Object> channels = new ArrayList<>(), samplers = new ArrayList<>();
        void channel(int bone, float[] times, float[] data, int width) {
            int input = shared.computeIfAbsent(new Samples(1, times), k -> floats(times, 1, true));
            int output = data.length == width
                    ? shared.computeIfAbsent(new Samples(width, data), k -> floats(data, width, false))
                    : floats(data, width, false);
            channels.add(Map.of("sampler", samplers.size(), "target",
                    Map.of("node", bone, "path", width == 3 ? "translation" : "rotation")));
            samplers.add(Map.of("input", input, "output", output));
        }

        void finish(String label, Object extras) {
            check(!channels.isEmpty(), "Empty sequence " + label);
            animations.add(Map.of("name", label, "samplers", samplers, "channels", channels, "extras", extras));
        }
    }

    private int floats(float[] data, int width, boolean bounds) {
        ByteBuffer b = ByteBuffer.allocate(data.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        b.asFloatBuffer().put(data);
        var accessor = add(b, data.length, 5126, width);
        if (bounds) {
            float[] min = Arrays.copyOf(data, width), max = min.clone();
            for (int i = 0; i < data.length; i++) {
                int j = i % width;
                min[j] = Math.min(min[j], data[i]);
                max[j] = Math.max(max[j], data[i]);
            }
            accessor.put("min", min);
            accessor.put("max", max);
        }
        return accessors.size() - 1;
    }

    private int shorts(int[] data, int width) {
        ByteBuffer b = ByteBuffer.allocate(data.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i : data) {
            check(i >= 0 && i <= 65535, "Invalid index");
            b.putShort((short) i);
        }
        add(b, data.length, 5123, width);
        return accessors.size() - 1;
    }

    private Map<String,Object> add(ByteBuffer b, int length, int component, int width) {
        check(length > 0 && length % width == 0, "Invalid accessor length");
        Map<String,Object> a = new LinkedHashMap<>();
        a.put("bufferView", views.size());
        a.put("componentType", component);
        a.put("count", length / width);
        a.put("type", width == 16 ? "MAT4" : width == 1 ? "SCALAR" : "VEC" + width);
        views.add(Map.of("buffer", 0, "byteOffset", bin.size(), "byteLength", b.capacity()));
        bin.writeBytes(b.array());
        while (bin.size() % 4 != 0) bin.write(0);
        accessors.add(a);
        return a;
    }

    private String metadata() {
        if (!animations.isEmpty()) doc.put("animations", animations);
        check(!views.isEmpty(), "Empty GLB");
        doc.put("buffers", List.of(Map.of("byteLength", bin.size())));
        return Exporter.JSON.toJson(doc);
    }

    PreviewGlb preview() {
        return new PreviewGlb(metadata(), ByteBuffer.wrap(bin.toByteArray()));
    }

    void write(Path file) throws IOException {
        byte[] json = metadata().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int padded = (json.length + 3) & ~3;
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
            out.writeBytes("glTF");
            out.writeInt(Integer.reverseBytes(2));
            out.writeInt(Integer.reverseBytes(28 + padded + bin.size()));
            out.writeInt(Integer.reverseBytes(padded));
            out.writeBytes("JSON");
            out.write(json);
            for (int i = json.length; i < padded; i++) out.write(' ');
            out.writeInt(Integer.reverseBytes(bin.size()));
            out.writeBytes("BIN\0");
            bin.writeTo(out);
        }
    }
}
