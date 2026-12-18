package dev.chipercu.l2;

import io.airlift.compress.zstd.ZstdCompressor;
import io.airlift.compress.zstd.ZstdDecompressor;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import static dev.chipercu.l2.Reader.check;

/** Single 2D image with original mip levels. Each RGBA8 level is an independent Zstd frame. */
final class Ktx2 {
    private static final byte[] ID = {(byte)0xab, 'K', 'T', 'X', ' ', '2', '0', (byte)0xbb, 13, 10, 26, 10};
    private static final int HEADER = 80, ENTRY = 24, DFD = 92;

    static BufferedImage preview(Path file) throws IOException {
        try (var in = FileChannel.open(file)) {
            ByteBuffer b = ByteBuffer.allocate(HEADER + ENTRY).order(ByteOrder.LITTLE_ENDIAN);
            while (b.hasRemaining()) if (in.read(b) < 0) throw new IOException("Truncated KTX2");
            check(Arrays.equals(ID, Arrays.copyOf(b.array(), 12)), "Invalid KTX2");
            int vk = b.getInt(12), w = b.getInt(20), h = b.getInt(24);
            check((vk == 43 || vk == 37) && b.getInt(32) == 0 && b.getInt(36) == 1
                    && b.getInt(44) == 2, "Поддерживается KTX2 RGBA8 Zstd 2D");
            check(w > 0 && h > 0 && (long)w*h <= 16777216 && b.getLong(96) == (long)w*h*4,
                    "Invalid KTX2 dimensions");
            long size = b.getLong(88);
            check(size > 0 && size <= 80L << 20, "Invalid mip size");
            ByteBuffer input = ByteBuffer.allocate((int)size);
            in.position(b.getLong(80));
            while (input.hasRemaining()) if (in.read(input) < 0) throw new IOException("Truncated mip");
            byte[] raw = new byte[w*h*4];
            check(new ZstdDecompressor().decompress(input.array(), 0, (int)size, raw, 0, raw.length) == raw.length,
                    "Invalid RGBA8 payload");
            var image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            var pixels = ByteBuffer.wrap(raw);
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++)
                image.setRGB(x, y, Integer.rotateRight(pixels.getInt(), 8));
            return image;
        }
    }

    static void write(Path file, List<BufferedImage> images, boolean srgb) throws IOException {
        int count = images.size();
        int descriptor = HEADER + count * ENTRY;
        ByteBuffer header = ByteBuffer.allocate(descriptor + DFD).order(ByteOrder.LITTLE_ENDIAN);
        header.put(ID).putInt(srgb ? 43 : 37).putInt(1);
        header.putInt(images.get(0).getWidth()).putInt(images.get(0).getHeight());
        header.putInt(0).putInt(0).putInt(1).putInt(count).putInt(2);
        header.putInt(descriptor).putInt(DFD);

        // Khronos basic data format descriptor, BT.709 primaries, straight linear alpha.
        header.position(descriptor);
        header.putInt(DFD).putInt(0).putShort((short)2).putShort((short)(DFD - 4));
        header.put((byte)1).put((byte)1).put((byte)(srgb ? 2 : 1)).put((byte)0);
        header.putInt(0).putLong(4);
        for (int c = 0; c < 4; c++) {
            int channel = c == 3 ? (srgb ? 31 : 15) : c;
            header.putShort((short)(8*c)).put((byte)7).put((byte)channel);
            header.putInt(0).putInt(0).putInt(255);
        }

        var compressor = new ZstdCompressor();
        try (var out = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            out.position(header.capacity());
            for (int i = count - 1; i >= 0; i--) {
                byte[] raw = rgba(images.get(i));
                byte[] compressed = new byte[compressor.maxCompressedLength(raw.length)];
                int size = compressor.compress(raw, 0, raw.length, compressed, 0, compressed.length);
                header.position(HEADER + i * ENTRY);
                header.putLong(out.position()).putLong(size).putLong(raw.length);
                writeFully(out, ByteBuffer.wrap(compressed, 0, size));
            }
            out.position(0);
            writeFully(out, header.clear());
        }
    }

    private static void writeFully(FileChannel out, ByteBuffer data) throws IOException {
        while (data.hasRemaining()) out.write(data);
    }

    private static byte[] rgba(BufferedImage image) {
        int w = image.getWidth(), h = image.getHeight();
        byte[] data = new byte[w * h * 4];
        int[] row = new int[w];
        int index = 0;
        for (int y = 0; y < h; y++) {
            image.getRGB(0, y, w, 1, row, 0, w);
            for (int pixel : row) {
                data[index++] = (byte)(pixel >>> 16);
                data[index++] = (byte)(pixel >>> 8);
                data[index++] = (byte)pixel;
                data[index++] = (byte)(pixel >>> 24);
            }
        }
        return data;
    }
}
