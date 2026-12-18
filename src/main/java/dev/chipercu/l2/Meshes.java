package dev.chipercu.l2;

import java.util.*;
import static dev.chipercu.l2.Reader.check;

final class Meshes {
    record Section(int slot, int start, int size, int bone, int[] palette) {}
    private final float[] pos, normal, uv;
    private final int[] joints;
    private final float[] weights;

    private Meshes(int n, boolean skinned) {
        check(n > 0 && n <= 65536, "Invalid vertex count " + n);
        pos = new float[n * 3];
        normal = new float[n * 3];
        uv = new float[n * 2];
        joints = skinned ? new int[n * 4] : null;
        weights = skinned ? new float[n * 4] : null;
    }

    static void read(Reader r, Glb glb, boolean skinned, List<Tags.Property> tags) {
        r.skip(41); // UPrimitive bounds
        if (skinned) {
            skeletal(r, glb);
            return;
        }
        List<Section> sections = new ArrayList<>();
        int count = r.count(14);
        for (int i = 0; i < count; i++) {
            r.skip(4);
            int first = r.u16();
            r.skip(6);
            sections.add(new Section(i, first, 3 * r.u16(), 0, null));
        }
        r.skip(25);
        int n = r.count(24);
        Meshes m = new Meshes(n, false);
        for (int i = 0; i < n; i++) m.vertex(r, i);
        r.skip(4);
        for (int i = 0; i < 2; i++) {
            r.array(4);
            r.skip(4);
        }
        int streams = r.count(9);
        for (int i = 0; i < streams; i++) {
            int pairs = r.count(8);
            if (i == 0) {
                check(pairs == n, "Incomplete UV stream");
                for (int j = 0; j < m.uv.length; j++) {
                    float value = r.buf.getFloat();
                    if (Float.isFinite(value)) m.uv[j] = value;
                    else glb.invalidUv++;
                }
            } else r.skip(pairs * 8);
            r.skip(8);
        }
        m.emit(glb, sections, indices(r), Map.of("properties", tags, "invalidUv", glb.invalidUv,
                "materialIds", Materials.slots(tags)));
    }

    private void vertex(Reader r, int i) {
        System.arraycopy(Glb.position(r), 0, pos, i * 3, 3);
        float x = r.f32(), y = r.f32(), z = r.f32();
        double length = Math.sqrt((double)x*x + (double)y*y + (double)z*z);
        if (length < 1e-10) normal[3*i+1] = 1;
        else {
            normal[3*i] = (float)(x / length);
            normal[3*i+1] = (float)(z / length);
            normal[3*i+2] = (float)(y / length);
        }
    }

    private static int[] indices(Reader r) {
        int n = r.count(2);
        check(n <= 6000000, "Too many indices");
        int[] data = new int[n];
        for (int i = 0; i < n; i++) data[i] = r.u16();
        r.skip(4);
        return data;
    }

    private void emit(Glb glb, List<Section> sections, int[] idx, Object extras) {
        for (int i : idx) check(i < pos.length / 3, "Vertex out of range");
        for (Section s : sections) {
            check(s.size == 0 || s.start + s.size <= idx.length, "Section out of range");
            // Match the face winding to the supplied normals after the axis swap.
            double alignment = 0;
            for (int i = s.start; i < s.start + s.size; i += 3) {
                int a = idx[i]*3, b = idx[i+1]*3, c = idx[i+2]*3;
                for (int k = 0; k < 3; k++) {
                    int u = (k+1)%3, v = (k+2)%3;
                    alignment += ((pos[b+u]-pos[a+u])*(pos[c+v]-pos[a+v])
                            - (pos[b+v]-pos[a+v])*(pos[c+u]-pos[a+u]))
                            * (normal[a+k]+normal[b+k]+normal[c+k]);
                }
            }
            if (alignment < 0) {
                for (int i = s.start; i < s.start + s.size; i += 3) {
                    int t = idx[i+1];
                    idx[i+1] = idx[i+2];
                    idx[i+2] = t;
                }
            }
        }
        glb.geometry(pos, normal, uv, joints, weights, sections, idx, extras);
    }

    private static List<Section> sections(Reader r) {
        List<Section> list = new ArrayList<>();
        for (int n = r.count(19); n > 0; n--) {
            int slot = r.u16();
            r.skip(8);
            int bone = r.u16();
            r.skip(2);
            int start = r.u16(), faces = r.u16();
            int[] palette = new int[r.count(4)];
            for (int i = 0; i < palette.length; i++) palette[i] = r.i32();
            list.add(new Section(slot, 3 * start, 3 * faces, bone, palette));
        }
        return list;
    }

    private static void skeletal(Reader r, Glb glb) {
        int version = r.i32();
        check(version >= 3 && version <= 6 && r.pkg.getLicense() >= 28, "Unsupported LodMesh " + version);
        r.skip(4);
        r.array(r.pkg.getVersion() >= 133 ? 12 : 4);
        List<String> textures = new ArrayList<>();
        for (int n = r.count(1); n > 0; n--) textures.add(r.reference());
        var scale = List.of(r.f32(), r.f32(), r.f32());
        var origin = List.of(r.f32(), r.f32(), r.f32());
        var rotation = List.of(r.i32(), r.i32(), r.i32());
        r.array(2);
        r.array(8);
        r.array(2);
        r.array(10);
        r.array(8);
        r.skip(28);
        r.index();
        r.skip(52);
        if (version >= 4) r.skip(4);
        if (version >= 5) r.skip(4);
        if (version >= 6) r.skip(1);
        r.array(12);
        int bones = r.count(57);
        check(bones > 0 && bones <= 65535, "Invalid skeleton");
        for (int i = 0; i < bones; i++) {
            String label = r.name();
            r.skip(4);
            float[] q = Glb.rotation(r, i == 0), t = Glb.position(r);
            r.skip(20);
            glb.bone(label, r.i32(), t, q);
        }
        String animation = r.reference();
        r.skip(4);
        for (int n = r.count(5); n > 0; n--) {
            r.array(2);
            r.skip(4);
        }
        r.array(4);
        for (int i = 0; i < 2; i++) for (int n = r.count(1); n > 0; n--) r.index();
        r.array(48);
        check(r.count(1) > 0, "No LODs");
        // First LOD. Lineage 2 stores vertices either in a rigid stream or in soft wedges.
        r.array(4);
        r.array(16);
        r.skip(4);
        var soft = sections(r);
        var rigid = sections(r);
        int[] softIdx = indices(r), rigidIdx = indices(r);
        r.skip(12);
        int rigidCount = r.count(32);
        int vertices = r.buf.position();
        r.skip(rigidCount * 32);
        for (int stride : new int[]{8, 10, 8, 12}) {
            r.skip(4);
            r.array(stride);
        }
        r.skip(28);
        int softCount = r.count(52);
        boolean weighted = softCount != 0;
        check(!weighted || rigidCount == 0, "Mixed LOD streams");
        int n = weighted ? softCount : rigidCount;
        var sections = weighted ? soft : rigid;
        int[] idx = weighted ? softIdx : rigidIdx;
        if (!weighted) r.buf.position(vertices);
        Meshes m = new Meshes(n, true);
        Section[] owners = new Section[n];
        for (var s : sections) {
            check(s.start + s.size <= idx.length, "Bad section");
            for (int i = s.start; i < s.start + s.size; i++) owners[idx[i]] = s;
        }
        for (int i = 0; i < n; i++) {
            m.vertex(r, i);
            m.uv[i*2] = r.f32();
            m.uv[i*2+1] = r.f32();
            Section s = owners[i];
            if (weighted) {
                int ids = r.i32();
                float sum = 0;
                for (int k = 0; k < 4; k++) {
                    float value = r.f32();
                    if (value <= 0 || s == null) continue;
                    int bone = s.palette[(ids >>> (8*k)) & 255];
                    check(bone >= 0 && bone < bones, "Bad bone index");
                    int slot = 4*i;
                    while (slot < 4*i+k && m.weights[slot] > 0 && m.joints[slot] != bone) slot++;
                    m.joints[slot] = bone;
                    m.weights[slot] += value;
                    sum += value;
                }
                if (sum > 0) for (int k = 0; k < 4; k++) m.weights[4*i+k] /= sum;
                else m.weights[4*i] = 1;
            } else {
                m.joints[4*i] = s == null ? 0 : s.bone;
                check(m.joints[4*i] < bones, "Invalid rigid bone");
                m.weights[4*i] = 1;
            }
        }
        m.emit(glb, sections, idx, Map.of("animation", animation, "textures", textures,
                "ueScale", scale, "ueOrigin", origin, "ueRotation", rotation));
    }
}
