package dev.chipercu.l2;

import com.google.gson.JsonObject;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.IOException;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static dev.chipercu.l2.Reader.check;

/** Reader for the packed GLBs produced by Glb. Source previews use the same in-memory representation. */
final class PreviewGlb {
    record Node(String name, int[] children, float[] rotation, float[] translation) {}
    record Accessor(int bufferView, int count, int componentType, String type) {}
    record View(int byteOffset, int byteLength) {}
    record Skin(int[] joints, int inverseBindMatrices) {}
    record Primitive(int indices, Map<String,Integer> attributes, JsonObject extras) {}
    record Mesh(Primitive[] primitives, JsonObject extras) {}
    record Target(int node, String path) {}
    record Channel(int sampler, Target target) {}
    record Sampler(int input, int output) {}
    record Animation(String name, Channel[] channels, Sampler[] samplers, JsonObject extras) {}
    record Document(Node[] nodes, Accessor[] accessors, View[] bufferViews, Skin[] skins,
                    Mesh[] meshes, Animation[] animations) {}
    record Section(int slot, int[] indices) {}

    final Document doc;
    private final ByteBuffer data;
    final int[] parents;
    final Map<String,Integer> boneIds = new HashMap<>();
    final List<Section> sections = new ArrayList<>();
    final Map<Integer,String> materials = new TreeMap<>();
    final String animation;
    final Matrix4f[] inverse;
    final float[] vertices, uv, weights;
    final int[] joints;

    static PreviewGlb read(Path path) throws IOException {
        check(Files.size(path) <= 128L << 20, "GLB exceeds preview limit");
        var b = ByteBuffer.wrap(Files.readAllBytes(path)).order(ByteOrder.LITTLE_ENDIAN);
        check(b.getInt() == 0x46546c67 && b.getInt() == 2 && b.getInt() == b.limit(), "Invalid GLB");
        int length = b.getInt();
        check(b.getInt() == 0x4e4f534a && length > 0 && length <= b.remaining() - 8, "Invalid JSON chunk");
        String json = new String(b.array(), b.position(), length, StandardCharsets.UTF_8);
        b.position(b.position() + length);
        int binary = b.getInt();
        check(b.getInt() == 0x004e4942 && b.remaining() == binary, "Invalid BIN chunk");
        return new PreviewGlb(json, b.slice());
    }

    PreviewGlb(String json, ByteBuffer binary) {
        doc = Exporter.JSON.fromJson(json, Document.class);
        data = binary.order(ByteOrder.LITTLE_ENDIAN);
        int bones = doc.skins != null ? doc.skins[0].joints.length : doc.animations != null ? doc.nodes.length : 0;
        check(bones <= 4096 && bones <= doc.nodes.length, "Unsupported skeleton");
        parents = new int[bones];
        Arrays.fill(parents, -1);
        for (int i = 0; i < bones; i++) {
            Node node = doc.nodes[i];
            boneIds.put(Materials.key(node.name), i);
            if (node.children != null) for (int child : node.children) {
                check(child > i && child < bones, "Invalid bone hierarchy");
                parents[child] = i;
            }
        }
        if (doc.meshes == null) {
            check(doc.animations != null && doc.animations.length > 0, "No animations");
            vertices = uv = weights = new float[0];
            joints = new int[0];
            inverse = new Matrix4f[0];
            animation = null;
            return;
        }
        var mesh = doc.meshes[0];
        var attrs = mesh.primitives[0].attributes;
        vertices = floats(attrs.get("POSITION"), 3);
        uv = floats(attrs.get("TEXCOORD_0"), 2);
        int n = vertices.length / 3;
        check(n > 0 && n <= 65536 && uv.length == 2*n, "Bad vertex data");
        for (Primitive part : mesh.primitives) {
            int[] idx = indices(part.indices, 1);
            check(idx.length % 3 == 0, "Expected triangles");
            for (int i : idx) check(i < n, "Invalid preview vertex");
            sections.add(new Section(part.extras.get("materialSlot").getAsInt(), idx));
        }
        inverse = new Matrix4f[bones];
        if (bones > 0) {
            weights = floats(attrs.get("WEIGHTS_0"), 4);
            joints = indices(attrs.get("JOINTS_0"), 4);
            float[] matrices = floats(doc.skins[0].inverseBindMatrices, 16);
            check(weights.length == 4*n && joints.length == 4*n && matrices.length == 16*bones, "Invalid skin");
            for (int j : joints) check(j < bones, "Invalid skin joint");
            for (int j = 0; j < bones; j++) inverse[j] = new Matrix4f().set(matrices, j*16);
        } else {
            weights = new float[0];
            joints = new int[0];
        }
        JsonObject extras = mesh.extras;
        animation = extras.has("animation") ? extras.get("animation").getAsString() : null;
        if (extras.has("materialIds")) extras.getAsJsonObject("materialIds").entrySet().forEach(e ->
                materials.put(Integer.parseInt(e.getKey()), e.getValue().getAsString()));
        else if (extras.has("textures")) {
            int slot = 0;
            for (var texture : extras.getAsJsonArray("textures")) materials.put(slot++, texture.getAsString());
        } else if (extras.has("properties")) {
            // Earlier exporter versions only stored the raw UE2 Materials array.
            for (var raw : extras.getAsJsonArray("properties")) {
                var tag = raw.getAsJsonObject();
                if (!"Materials".equals(tag.get("name").getAsString()) || !tag.get("value").isJsonArray()) continue;
                int slot = 0;
                for (var group : tag.getAsJsonArray("value")) {
                    for (var rawField : group.getAsJsonArray()) {
                        var field = rawField.getAsJsonObject();
                        if ("Material".equals(field.get("name").getAsString()))
                            materials.put(slot, field.get("value").getAsString());
                    }
                    slot++;
                }
            }
        }
    }

    private ByteBuffer buffer(int id, int component, int width) {
        var a = doc.accessors[id];
        var v = doc.bufferViews[a.bufferView];
        String type = width == 16 ? "MAT4" : width == 1 ? "SCALAR" : "VEC" + width;
        check(a.componentType == component && a.type.equals(type)
                && (long)a.count * width * (component == 5126 ? 4 : 2) == v.byteLength, "Unexpected accessor");
        return data.slice(v.byteOffset, v.byteLength).order(ByteOrder.LITTLE_ENDIAN);
    }

    private float[] floats(int id, int width) {
        var b = buffer(id, 5126, width).asFloatBuffer();
        float[] values = new float[b.remaining()];
        b.get(values);
        for (float value : values) check(Float.isFinite(value), "Invalid GLB float");
        return values;
    }

    private int[] indices(int id, int width) {
        var b = buffer(id, 5123, width).asShortBuffer();
        int[] values = new int[b.remaining()];
        for (int i = 0; i < values.length; i++) values[i] = Short.toUnsignedInt(b.get());
        return values;
    }

    record Track(int bone, int width, float[] time, float[] value) {
        void sample(float seconds, Vector3f[] translations, Quaternionf[] rotations) {
            int index = Arrays.binarySearch(time, seconds);
            int lo = index < 0 ? Math.max(0, -index-2) : index;
            int hi = Math.min(time.length-1, lo+1);
            float ratio = lo == hi ? 0 : Math.max(0, Math.min(1, (seconds-time[lo])/(time[hi]-time[lo])));
            int a = lo*width, b = hi*width;
            if (width == 3) translations[bone].set(value[a], value[a+1], value[a+2])
                    .lerp(new Vector3f(value[b], value[b+1], value[b+2]), ratio);
            else rotations[bone].set(value[a], value[a+1], value[a+2], value[a+3])
                    .slerp(new Quaternionf(value[b], value[b+1], value[b+2], value[b+3]), ratio);
        }
    }
    record Clip(List<Track> tracks, float duration) {}

    Clip clip(int index, PreviewGlb rig) {
        Animation a = doc.animations[index];
        List<Track> tracks = new ArrayList<>();
        float duration = 0;
        for (Channel c : a.channels) {
            Integer bone = rig.boneIds.get(Materials.key(doc.nodes[c.target.node].name));
            if (bone == null) continue;
            int width = c.target.path.equals("rotation") ? 4 : 3;
            Sampler sampler = a.samplers[c.sampler];
            float[] time = floats(sampler.input, 1);
            float[] values = floats(sampler.output, width);
            check(time.length > 0 && time.length * width == values.length, "Invalid track");
            for (int i = 1; i < time.length; i++) check(time[i] > time[i-1], "Invalid key order");
            duration = Math.max(duration, time[time.length-1]);
            tracks.add(new Track(bone, width, time, values));
        }
        check(!tracks.isEmpty(), "Нет общих костей");
        return new Clip(tracks, Math.max(duration, 0.033f));
    }

    record Pose(float[] positions, Vector3f[] bones) {}

    Pose pose(Clip clip, float seconds) {
        int count = parents.length;
        if (count == 0) return new Pose(vertices, new Vector3f[0]);
        var positions = new Vector3f[count];
        var rotations = new Quaternionf[count];
        for (int i = 0; i < count; i++) {
            var node = doc.nodes[i];
            float[] t = node.translation, q = node.rotation;
            positions[i] = t == null ? new Vector3f() : new Vector3f(t[0], t[1], t[2]);
            rotations[i] = q == null ? new Quaternionf() : new Quaternionf(q[0], q[1], q[2], q[3]);
        }
        if (clip != null) for (Track track : clip.tracks) track.sample(seconds, positions, rotations);
        Matrix4f[] world = new Matrix4f[count];
        for (int i = 0; i < count; i++) {
            Matrix4f parent = parents[i] < 0 ? new Matrix4f() : new Matrix4f(world[parents[i]]);
            world[i] = parent.translate(positions[i]).rotate(rotations[i]);
            world[i].getTranslation(positions[i]);
        }
        if (clip == null || vertices.length == 0) return new Pose(vertices, positions);
        for (int i = 0; i < count; i++) world[i].mul(inverse[i]);
        float[] animated = new float[vertices.length];
        Vector3f p = new Vector3f();
        for (int v = 0; v < vertices.length/3; v++) {
            int k = v*3;
            for (int j = v*4; j < v*4+4; j++) {
                if (weights[j] == 0) continue;
                p.set(vertices[k], vertices[k+1], vertices[k+2]);
                world[joints[j]].transformPosition(p);
                animated[k] += weights[j]*p.x;
                animated[k+1] += weights[j]*p.y;
                animated[k+2] += weights[j]*p.z;
            }
        }
        return new Pose(animated, positions);
    }
}
