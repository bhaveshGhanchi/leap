package com.leap.file;

import java.io.IOException;
import java.util.TreeMap;

/**
 * Buffers out-of-order payloads and writes them in sequence number order.
 * Late retransmits of already-delivered seqs are ignored.
 */
public class InOrderAssembler {
    private final FileAssembler dest;
    private final TreeMap<Integer, byte[]> buffer = new TreeMap<>();
    private int expectedSeq;

    public InOrderAssembler(FileAssembler dest) {
        this.dest = dest;
    }

    /**
     * @return true if {@link #expectedSeq()} advanced
     */
    public boolean offer(int seq, byte[] payload) throws Exception {
        if (seq < expectedSeq) {
            return false;
        }
        buffer.putIfAbsent(seq, payload);
        boolean advanced = false;
        byte[] next;
        while ((next = buffer.remove(expectedSeq)) != null) {
            dest.writeChunk(next);
            expectedSeq++;
            advanced = true;
        }
        return advanced;
    }

    public int expectedSeq() {
        return expectedSeq;
    }

    public boolean has(int seq) {
        return seq < expectedSeq || buffer.containsKey(seq);
    }

    public boolean hasGap() {
        return !buffer.isEmpty();
    }

    /** SACK bitmap: bit i set means seq {@code expectedSeq + 1 + i} is buffered. */
    public byte[] sackBitmap() {
        if (buffer.isEmpty()) return new byte[0];
        int first = expectedSeq + 1;
        byte[] bits = new byte[(buffer.lastKey() - first) / 8 + 1];
        for (int seq : buffer.keySet()) {
            int i = seq - first;
            bits[i / 8] |= (byte) (1 << (i % 8));
        }
        return bits;
    }

    public void close() throws IOException {
        dest.close();
    }
}
