package dev.chipercu.l2;

import java.util.*;
import static dev.chipercu.l2.Reader.check;

final class Tags {
    record Property(String name, int type, String struct, int index, Object value, Integer objectRef) {}

    static List<Property> read(Reader r) {
        return read(r, 0);
    }

    private static List<Property> read(Reader r, int depth) {
        check(depth < 12, "Nested properties too deep");
        List<Property> properties = new ArrayList<>();
        while (true) {
            String key = r.name();
            if (key.equalsIgnoreCase("None")) return properties;
            check(properties.size() < 65536, "Too many properties");
            int tag = r.u8(), type = tag & 15;
            String struct = type == 10 ? r.name() : null;
            int size = switch ((tag >> 4) & 7) {
                case 0 -> 1;
                case 1 -> 2;
                case 2 -> 4;
                case 3 -> 12;
                case 4 -> 16;
                case 5 -> r.u8();
                case 6 -> r.u16();
                default -> r.i32();
            };
            boolean flag = tag >= 128;
            int slot = flag && type != 3 ? arrayIndex(r) : 0;
            int start = r.buf.position();
            Object value = type == 3 ? flag : decode(r, key, type, struct, size, depth);
            Integer ref = null;
            if ((type == 5 || type == 8) && value instanceof String) {
                r.buf.position(start);
                ref = r.index();
            }
            properties.add(new Property(key, type, struct, slot, value, ref));
        }
    }

    private static int arrayIndex(Reader r) {
        int b = r.u8();
        if (b < 128) return b;
        if (b < 192) return ((b & 63) << 8) | r.u8();
        return ((b & 63) << 24) | (r.u8() << 16) | (r.u8() << 8) | r.u8();
    }

    private static Object decode(Reader r, String key, int type, String struct, int size, int depth) {
        int pos = r.buf.position(), limit = r.buf.limit();
        check(size >= 0 && size <= r.buf.remaining(), "Invalid property " + key);
        r.buf.limit(pos + size);
        try {
            Object result = switch (type) {
                case 1 -> r.u8();
                case 2 -> r.i32();
                case 4 -> r.f32();
                case 5, 8 -> r.reference();
                case 6 -> r.name();
                case 9 -> {
                    int n = r.count(1);
                    check(n <= 16384, "Too many array elements");
                    List<Object> data = new ArrayList<>();
                    for (int i = 0; i < n; i++)
                        data.add(key.equalsIgnoreCase("Emitters") ? r.reference() : read(r, depth + 1));
                    yield data;
                }
                case 10 -> switch (struct.toLowerCase(Locale.ROOT)) {
                    case "color" -> {
                        int b = r.u8(), g = r.u8(), red = r.u8(), a = r.u8();
                        yield Map.of("rgba", List.of(red, g, b, a));
                    }
                    case "vector" -> List.of(r.f32(), r.f32(), r.f32());
                    case "rotator" -> List.of(r.i32(), r.i32(), r.i32());
                    case "range" -> size == 8 ? List.of(r.f32(), r.f32()) : read(r, depth + 1);
                    default -> read(r, depth + 1);
                };
                case 13 -> r.string();
                default -> null;
            };
            if (result != null && !r.buf.hasRemaining()) return result;
        } catch (RuntimeException ignored) {
            // UE2 custom structures may use a native layout. Preserve their payload.
        } finally {
            r.buf.limit(limit);
        }
        r.buf.position(pos);
        return Map.of("base64", Base64.getEncoder().encodeToString(r.bytes(size)));
    }
}
