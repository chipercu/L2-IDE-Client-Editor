package dev.chipercu.l2;

import acmi.l2.clientmod.io.UnrealPackage.ExportEntry;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.ArrayList;

import static dev.chipercu.l2.Reader.check;

final class Textures {
    record Chain(int sourceFormat, List<BufferedImage> images) {}

    static Chain read(Reader r, List<Tags.Property> tags) {
        int format = 0;
        String palette = "";
        for (var tag : tags) {
            if (tag.name().equals("Format")) format = ((Number) tag.value()).intValue();
            if (tag.name().equals("Palette")) palette = tag.value().toString();
        }
        skipShader(r);
        int levels = r.count(15);
        check(levels > 0 && levels <= 16, "Invalid mip count");
        List<BufferedImage> images = new ArrayList<>();
        int[] colors = format == 0 ? palette(r, palette) : null;
        for (int i = 0; i < levels; i++) {
            r.skip(4);
            int size = r.count(1);
            ByteBuffer data = r.buf.slice(r.buf.position(), size).order(ByteOrder.LITTLE_ENDIAN);
            r.skip(size);
            int width = r.i32(), height = r.i32();
            r.skip(2);
            if (size > 0) {
                if (!images.isEmpty()) {
                    var previous = images.get(images.size() - 1);
                    check((previous.getWidth() > 1 || previous.getHeight() > 1)
                            && width == Math.max(1, previous.getWidth() / 2)
                            && height == Math.max(1, previous.getHeight() / 2), "Invalid mip dimensions");
                }
                images.add(decode(data, format, width, height, colors));
            }
        }
        check(!images.isEmpty(), "No inline mip level");
        return new Chain(format, images);
    }

    private static int[] palette(Reader r, String name) {
        int ref = r.pkg.exportReferenceByName(name, c -> c.endsWith(".Palette"));
        check(ref > 0, "Missing palette " + name);
        Reader p = new Reader((ExportEntry) r.pkg.objectReference(ref));
        Tags.read(p);
        int n = p.count(4);
        check(n <= 256, "Invalid palette");
        int[] colors = new int[n];
        for (int i = 0; i < n; i++)
            colors[i] = p.u8() << 16 | p.u8() << 8 | p.u8() | p.u8() << 24;
        return colors;
    }

    private static void skipShader(Reader r) {
        int license = r.pkg.getLicense();
        if (license <= 10 || license >= 29 && license <= 32) return;
        if (license >= 37) {
            r.skip(license >= 40 || r.pkg.getVersion() == 129 ? 92 : 36);
            for (int n = r.count(2); n > 0; n--) {
                r.string();
                for (int j = r.u8(); j > 0; j--) r.string();
            }
            r.string();
        } else if (license >= 33) {
            r.skip(license == 36 ? 1058 : 1067);
            for (int j = 0; j < 17; j++) r.string();
        }
        r.skip(4);
    }

    static BufferedImage decode(ByteBuffer data, int format, int w, int h, int[] palette) {
        check(w > 0 && h > 0 && (long) w * h <= 16777216, "Invalid or oversized image");
        int expected = switch (format) {
            case 0, 9 -> w * h;
            case 3, 7, 8 -> ((w + 3) / 4) * ((h + 3) / 4) * (format == 3 ? 8 : 16);
            case 4 -> w * h * 3;
            case 5 -> w * h * 4;
            case 10 -> w * h * 2;
            default -> throw new IllegalArgumentException("Unsupported texture format " + format);
        };
        check(expected == data.remaining(), "Mip size does not match dimensions");
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        if (format == 3 || format == 7 || format == 8) {
            int[] colors = new int[4], alpha = new int[8];
            for (int y = 0; y < h; y += 4)
                for (int x = 0; x < w; x += 4)
                    block(data, format, image, x, y, colors, alpha);
        } else {
            for (int i = 0; i < w * h; i++) {
                int argb = switch (format) {
                    case 0 -> palette[data.get() & 255];
                    case 4 -> 0xff000000 | (data.get() & 255) | (data.get() & 255) << 8 | (data.get() & 255) << 16;
                    case 5 -> data.getInt();
                    case 9 -> 0xff000000 | (data.get() & 255) * 0x010101;
                    default -> 0xff000000 | (Short.toUnsignedInt(data.getShort()) >>> 8) * 0x010101;
                };
                image.setRGB(i % w, i / w, argb);
            }
        }
        return image;
    }

    private static void block(ByteBuffer data, int format, BufferedImage img, int x, int y, int[] c, int[] a) {
        long bits = format == 3 ? 0 : data.getLong();
        if (format == 8) {
            a[0] = (int) bits & 255;
            a[1] = (int) (bits >>> 8) & 255;
            bits >>>= 16;
            int steps = a[0] > a[1] ? 7 : 5;
            a[6] = 0;
            a[7] = 255;
            for (int i = 1; i < steps; i++)
                a[i + 1] = ((steps - i) * a[0] + i * a[1]) / steps;
        }
        int lo = Short.toUnsignedInt(data.getShort()), hi = Short.toUnsignedInt(data.getShort());
        c[0] = rgb565(lo);
        c[1] = rgb565(hi);
        boolean cutout = format == 3 && lo <= hi;
        c[2] = blend(c[0], c[1], cutout ? 1 : 2);
        c[3] = cutout ? 0 : blend(c[1], c[0], 2);
        int lookup = data.getInt();
        for (int i = 0; i < 16; i++) {
            int u = x + i % 4, v = y + i / 4;
            if (u >= img.getWidth() || v >= img.getHeight()) continue;
            int idx = lookup >>> (2 * i) & 3;
            int alpha = switch (format) {
                case 7 -> (int) (bits >>> (4 * i) & 15) * 17;
                case 8 -> a[(int) (bits >>> (3 * i)) & 7];
                default -> cutout && idx == 3 ? 0 : 255;
            };
            img.setRGB(u, v, c[idx] | alpha << 24);
        }
    }

    private static int rgb565(int word) {
        return ((word >>> 11) * 255 / 31 << 16) | ((word >>> 5 & 63) * 255 / 63 << 8)
                | (word & 31) * 255 / 31;
    }

    private static int blend(int x, int y, int weight) {
        int rgb = 0;
        for (int shift = 0; shift <= 16; shift += 8)
            rgb |= (((x >>> shift & 255) * weight + (y >>> shift & 255)) / (weight + 1)) << shift;
        return rgb;
    }
}
