package dev.chipercu.l2;

import acmi.l2.clientmod.io.UnrealPackage;
import acmi.l2.clientmod.io.UnrealPackage.ExportEntry;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

final class Reader {
    final UnrealPackage pkg;
    final ByteBuffer buf;
    final int base;

    Reader(ExportEntry e) {
        check(e.getSize() > 0 && e.getSize() <= 128 * 1024 * 1024, "Invalid or oversized export");
        pkg = e.getUnrealPackage();
        base = e.getOffset();
        buf = ByteBuffer.wrap(e.getObjectRawData()).order(ByteOrder.LITTLE_ENDIAN);
    }

    static void check(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }

    int u8() { return Byte.toUnsignedInt(buf.get()); }
    int u16() { return Short.toUnsignedInt(buf.getShort()); }
    int i32() { return buf.getInt(); }
    float f32() {
        float x = buf.getFloat();
        check(Float.isFinite(x), "Non-finite float");
        return x;
    }

    int index() {
        int head = u8(), n = head & 63;
        if ((head & 64) != 0) {
            for (int shift = 6; shift <= 27; shift += 7) {
                int b = u8();
                check(shift < 27 || b <= 15, "Invalid compact index");
                n |= (b & 127) << shift;
                if (b < 128) break;
            }
        }
        return head >= 128 ? -n : n;
    }

    int count(int stride) {
        int n = index();
        check(n >= 0 && n <= buf.remaining() / stride, "Bad array size at " + buf.position());
        return n;
    }

    void skip(int bytes) {
        check(bytes >= 0 && bytes <= buf.remaining(), "Bad length at " + buf.position());
        buf.position(buf.position() + bytes);
    }

    void array(int stride) { skip(count(stride) * stride); }
    String name() { return pkg.nameReference(index()); }
    String reference() {
        var e = pkg.objectReference(index());
        return e == null ? "None" : e.getObjectFullName();
    }
    String string() {
        int len = index();
        int start = buf.position();
        skip(len < 0 ? Math.multiplyExact(len, -2) : len);
        if (len == 0) return "";
        return new String(buf.array(), start, buf.position() - start - (len < 0 ? 2 : 1),
                len < 0 ? StandardCharsets.UTF_16LE : pkg.getFile().getCharset());
    }
    byte[] bytes(int n) {
        int start = buf.position();
        skip(n);
        return Arrays.copyOfRange(buf.array(), start, buf.position());
    }
}
