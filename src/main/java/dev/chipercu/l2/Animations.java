package dev.chipercu.l2;

import java.util.*;
import static dev.chipercu.l2.Reader.check;

final class Animations {
    record Sequence(String name, int frames, float fps, List<Object> events) {}

    static void read(Reader r, Glb glb) {
        check(r.pkg.getVersion() >= 123 && r.pkg.getLicense() >= 27, "Unsupported MeshAnimation version");
        r.skip(4);
        int bones = r.count(9);
        check(bones > 0 && bones < 4096, "Invalid animation skeleton");
        for (int i = 0; i < bones; i++) {
            String label = r.name();
            r.skip(4);
            glb.bone(label, r.i32(), null, null);
        }

        // Sequence metadata follows the motion blocks. Read it first to convert key times to seconds.
        int end = r.i32() - r.base;
        int count = r.count(4);
        int start = r.buf.position();
        r.buf.position(end);
        check(r.count(21) == count && count > 0, "Sequence count mismatch");
        List<Sequence> sequences = new ArrayList<>();
        for (int i = 0; i < count; i++) sequences.add(sequence(r));
        r.buf.position(start);
        for (Sequence seq : sequences) {
            int next = r.i32() - r.base;
            check(next > r.buf.position() && next <= end, "Bad motion offset");
            r.skip(12);
            float span = r.f32();
            r.skip(8);
            int refs = r.count(4);
            check(refs == bones || refs == 0, "Unsupported partial skeleton");
            int[] mapping = new int[bones];
            for (int i = 0; i < bones; i++) mapping[i] = refs == 0 ? i : r.i32();
            int tracks = r.count(7);
            check(tracks <= bones, "Too many bone tracks");
            var clip = glb.new Clip();
            int skipped = 0;
            int[] target = new int[tracks];
            Arrays.fill(target, -1);
            for (int i = 0; i < bones; i++) {
                int index = mapping[i];
                if (index >= 0) {
                    check(index < tracks && target[index] == -1, "Invalid bone map");
                    target[index] = i;
                }
            }
            for (int i = 0; i < tracks; i++) {
                int bone = target[i];
                check(bone >= 0, "No bone for track");
                r.skip(4);
                float[] rot = keys(r, 4, bone), pos = keys(r, 3, bone);
                float[] time = new float[r.count(4)];
                for (int j = 0; j < time.length; j++) time[j] = r.f32();
                skipped += channel(clip, seq, span, bone, rot, time, 4);
                skipped += channel(clip, seq, span, bone, pos, time, 3);
            }
            r.buf.position(next); // extra root motion channel is separate from the skeletal root
            glb.skippedKeys += skipped;
            clip.finish(seq.name, Map.of("frames", seq.frames, "fps", seq.fps, "events", seq.events,
                    "skippedKeys", skipped));
        }
        check(r.buf.position() == end, "Bad motion table length");
    }

    private static Sequence sequence(Reader r) {
        r.skip(4);
        String name = r.name();
        for (int n = r.count(1); n > 0; n--) r.index();
        r.skip(4);
        int frames = r.i32();
        List<Object> events = new ArrayList<>();
        for (int n = r.count(6); n > 0; n--) {
            events.add(Map.of("time", r.f32(), "function", r.name(), "object", r.reference()));
            if (r.pkg.getVersion() >= 131) r.skip(Math.multiplyExact(r.i32(), 2));
        }
        float fps = r.f32();
        check(frames > 0 && fps > 0, "Invalid frame rate for " + name);
        r.skip(12);
        r.index();
        r.skip(9);
        r.array(8);
        for (int n = r.count(5); n > 0; n--) {
            r.skip(4);
            r.array(8);
        }
        r.skip(8);
        r.array(8);
        return new Sequence(name, frames, fps, events);
    }

    private static float[] keys(Reader r, int width, int bone) {
        float[] data = new float[r.count(width * 4) * width];
        for (int i = 0; i < data.length; i += width) {
            // Some Salvation clips contain NaN or zero quaternions. Preserve valid sample times.
            int offset = r.buf.position();
            float len = 0;
            for (int j = 0; j < width; j++) {
                float x = r.buf.getFloat(offset + j*4);
                len += x*x;
            }
            if (!Float.isFinite(len) || width == 4 && len <= 1e-12f) {
                data[i] = Float.NaN;
                r.skip(width * 4);
                continue;
            }
            float[] v = width == 3 ? Glb.position(r) : Glb.rotation(r, bone == 0);
            System.arraycopy(v, 0, data, i, width);
        }
        return data;
    }

    private static int channel(Glb.Clip clip, Sequence seq, float span, int bone,
                                float[] keys, float[] times, int width) {
        int n = keys.length / width;
        if (n == 0) return 0;
        float[] seconds = new float[n];
        if (n > 1) {
            check(times.length == n || times.length == 0, "Mismatched times for " + seq.name);
            for (int i = 0; i < n; i++) {
                float frame = times.length == 0 ? i * (seq.frames - 1f) / (n - 1)
                        : times[i] * (span > 0 ? seq.frames / span : 1);
                seconds[i] = frame / seq.fps;
                check(seconds[i] >= 0 && (i == 0 || seconds[i] > seconds[i-1]), "Bad key times for " + seq.name);
            }
        }
        int valid = 0;
        for (int i = 0; i < n; i++) {
            if (Float.isNaN(keys[i * width])) continue;
            seconds[valid] = seconds[i];
            System.arraycopy(keys, i * width, keys, valid * width, width);
            valid++;
        }
        if (valid > 0) clip.channel(bone, Arrays.copyOf(seconds, valid), Arrays.copyOf(keys, valid * width), width);
        return n - valid;
    }
}
