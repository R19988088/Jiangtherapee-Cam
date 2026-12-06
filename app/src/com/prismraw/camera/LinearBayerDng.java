package com.prismraw.camera;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Update the radiometric metadata of a Camera2 DNG after linear Bayer fusion. */
final class LinearBayerDng {
    private LinearBayerDng() {}

    static void normalize(File file, int black, int white) throws IOException {
        try (RandomAccessFile tiff = new RandomAccessFile(file, "rw")) {
            byte[] header = new byte[8];
            tiff.readFully(header);
            ByteOrder order;
            if (header[0] == 'I' && header[1] == 'I') order = ByteOrder.LITTLE_ENDIAN;
            else if (header[0] == 'M' && header[1] == 'M') order = ByteOrder.BIG_ENDIAN;
            else throw new IOException("Invalid TIFF byte order");
            ByteBuffer h = ByteBuffer.wrap(header).order(order);
            if (Short.toUnsignedInt(h.getShort(2)) != 42 || black < 0 || white <= black || white > 65535)
                throw new IOException("Invalid classic DNG or linear range");
            ArrayDeque<Long> pending = new ArrayDeque<>();
            pending.add(Integer.toUnsignedLong(h.getInt(4)));
            Set<Long> visited = new HashSet<>();
            int changed = 0;
            while (!pending.isEmpty()) {
                long offset = pending.removeFirst();
                if (offset == 0 || !visited.add(offset)) continue;
                if (visited.size() > 16 || offset > tiff.length() - 2) throw new IOException("Invalid DNG directory");
                tiff.seek(offset);
                byte[] countBytes = new byte[2]; tiff.readFully(countBytes);
                int count = Short.toUnsignedInt(ByteBuffer.wrap(countBytes).order(order).getShort());
                if (offset + 2L + 12L * count + 4 > tiff.length()) throw new IOException("Truncated DNG directory");
                byte[] contents = new byte[12 * count + 4]; tiff.readFully(contents);
                ByteBuffer directory = ByteBuffer.wrap(contents).order(order);
                pending.add(Integer.toUnsignedLong(directory.getInt(12 * count)));
                boolean mosaic = false;
                List<byte[]> entries = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    byte[] bytes = new byte[12];
                    directory.position(12 * i); directory.get(bytes);
                    ByteBuffer entry = ByteBuffer.wrap(bytes).order(order);
                    int tag = Short.toUnsignedInt(entry.getShort(0));
                    int type = Short.toUnsignedInt(entry.getShort(2));
                    long n = Integer.toUnsignedLong(entry.getInt(4));
                    if (tag == 262 && type == 3 && n == 1 && Short.toUnsignedInt(entry.getShort(8)) == 32803) mosaic = true;
                    if (tag == 330 && (type == 4 || type == 13) && n > 0 && n <= 16) {
                        if (n == 1) pending.add(Integer.toUnsignedLong(entry.getInt(8)));
                        else {
                            long sub = Integer.toUnsignedLong(entry.getInt(8));
                            if (sub + n * 4 > tiff.length()) throw new IOException("Invalid DNG SubIFDs");
                            byte[] children = new byte[(int)n * 4];
                            tiff.seek(sub); tiff.readFully(children);
                            ByteBuffer values = ByteBuffer.wrap(children).order(order);
                            while (values.hasRemaining()) pending.add(Integer.toUnsignedLong(values.getInt()));
                        }
                    }
                    entries.add(bytes);
                }
                if (!mosaic) continue;
                if (++changed != 1) throw new IOException("Ambiguous CFA directory");
                boolean hasBlack = false, hasWhite = false;
                List<byte[]> normalized = new ArrayList<>();
                for (byte[] bytes : entries) {
                    ByteBuffer entry = ByteBuffer.wrap(bytes).order(order);
                    int tag = Short.toUnsignedInt(entry.getShort(0));
                    if (tag == 50712 || tag == 50715 || tag == 50716 || tag == 51041) continue;
                    if (tag == 50713) {
                        entry.putShort(2, (short)3).putInt(4, 2).putShort(8, (short)1).putShort(10, (short)1);
                    } else if (tag == 50714 || tag == 50717) {
                        entry.putShort(2, (short)4).putInt(4, 1).putInt(8, tag == 50714 ? black : white);
                        hasBlack |= tag == 50714;
                        hasWhite |= tag == 50717;
                    }
                    normalized.add(bytes);
                }
                if (!hasBlack || !hasWhite) throw new IOException("Camera DNG missing radiometric tags");
                ByteBuffer updated = ByteBuffer.allocate(2 + normalized.size() * 12 + 4).order(order);
                updated.putShort((short)normalized.size());
                for (byte[] bytes : normalized) updated.put(bytes);
                updated.putInt(directory.getInt(12 * count));
                tiff.seek(offset); tiff.write(updated.array());
            }
            if (changed != 1) throw new IOException("No Bayer DNG directory found");
        }
    }
}
