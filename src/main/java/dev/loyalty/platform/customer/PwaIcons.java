package dev.loyalty.platform.customer;

import java.nio.ByteBuffer;
import java.util.zip.Deflater;

final class PwaIcons {

    private PwaIcons() {
    }

    static byte[] png(String name) {
        return switch (name) {
            case "icon-192.png" -> paint(192, 0.34);
            case "icon-512.png" -> paint(512, 0.34);
            case "icon-maskable-512.png" -> paint(512, 0.22);
            default -> null;
        };
    }

    private static byte[] paint(int size, double scale) {
        byte[] raw = new byte[size * (1 + size * 4)];
        int index = 0;
        double center = (size - 1) / 2.0;
        double outer = size * scale;
        double cup = outer * 0.42;
        for (int y = 0; y < size; y++) {
            raw[index++] = 0;
            for (int x = 0; x < size; x++) {
                double distance = Math.hypot(x - center, y - center);
                int red = 0x27;
                int green = 0x26;
                int blue = 0x22;
                if (distance <= cup) {
                    red = 0xD9;
                    green = 0xA4;
                    blue = 0x78;
                } else if (distance <= outer) {
                    red = 0xFB;
                    green = 0xF9;
                    blue = 0xF5;
                }
                raw[index++] = (byte) red;
                raw[index++] = (byte) green;
                raw[index++] = (byte) blue;
                raw[index++] = (byte) 255;
            }
        }
        byte[] compressed = deflate(raw);
        ByteBuffer out = ByteBuffer.allocate(8 + chunk(13) + chunk(compressed.length) + chunk(0));
        out.put(new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
        writeChunk(out, "IHDR", ihdr(size));
        writeChunk(out, "IDAT", compressed);
        writeChunk(out, "IEND", new byte[0]);
        return out.array();
    }

    private static byte[] ihdr(int size) {
        ByteBuffer header = ByteBuffer.allocate(13);
        header.putInt(size);
        header.putInt(size);
        header.put((byte) 8);
        header.put((byte) 6);
        header.put((byte) 0);
        header.put((byte) 0);
        header.put((byte) 0);
        return header.array();
    }

    private static int chunk(int dataLength) {
        return 12 + dataLength;
    }

    private static void writeChunk(ByteBuffer out, String type, byte[] data) {
        out.putInt(data.length);
        byte[] tag = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.put(tag);
        out.put(data);
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(tag);
        crc.update(data);
        out.putInt((int) crc.getValue());
    }

    private static byte[] deflate(byte[] raw) {
        Deflater deflater = new Deflater();
        deflater.setInput(raw);
        deflater.finish();
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        while (!deflater.finished()) {
            int length = deflater.deflate(buffer);
            output.write(buffer, 0, length);
        }
        deflater.end();
        return output.toByteArray();
    }
}
