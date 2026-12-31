package com.leap.file;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Read-only view of part of a file as fixed-size chunks. The region is
 * memory-mapped in segments, so it is not limited to the 2 GiB of one mapping.
 */
public class FileRegion {
    private static final int SEGMENT_BYTES = 1 << 28;

    private final FileChannel channel;
    private final long offset;
    private final long length;
    private final int chunkSize;
    private final int chunksPerSegment;
    private final MappedByteBuffer[] segments;

    public FileRegion(FileChannel channel, long offset, long length, int chunkSize) {
        this(channel, offset, length, chunkSize, SEGMENT_BYTES);
    }

    FileRegion(FileChannel channel, long offset, long length, int chunkSize, int segmentBytes) {
        this.channel = channel;
        this.offset = offset;
        this.length = length;
        this.chunkSize = chunkSize;
        this.chunksPerSegment = Math.max(1, segmentBytes / chunkSize);
        this.segments = new MappedByteBuffer[(chunks() + chunksPerSegment - 1) / chunksPerSegment];
    }

    public long offset() {
        return offset;
    }

    public long length() {
        return length;
    }

    public int chunkSize() {
        return chunkSize;
    }

    public int chunks() {
        return Math.toIntExact((length + chunkSize - 1) / chunkSize);
    }

    /** The bytes of one chunk, between the returned buffer's position and limit. */
    public ByteBuffer chunk(int index) throws IOException {
        int segment = index / chunksPerSegment;
        if (segments[segment] == null) {
            long start = (long) segment * chunksPerSegment * chunkSize;
            long size = Math.min((long) chunksPerSegment * chunkSize, length - start);
            segments[segment] = channel.map(FileChannel.MapMode.READ_ONLY, offset + start, size);
        }
        ByteBuffer view = segments[segment].duplicate();
        int from = (index % chunksPerSegment) * chunkSize;
        view.limit(Math.min(from + chunkSize, view.capacity())).position(from);
        return view;
    }
}
