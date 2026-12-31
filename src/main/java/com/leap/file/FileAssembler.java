package com.leap.file;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

/**
 * Buffered sequential writer starting at a given file offset, so several
 * streams can fill different regions of one file through a shared channel.
 */
public class FileAssembler {
    private static final int BUFFER = 256 * 1024;

    private final FileChannel channel;
    private final boolean ownsChannel;
    private final ByteBuffer pending = ByteBuffer.allocateDirect(BUFFER);
    private long position;

    public FileAssembler(String filePath) throws IOException {
        Path path = Paths.get(filePath);
        channel = FileChannel.open(path, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        ownsChannel = true;
    }

    public FileAssembler(FileChannel shared, long offset) {
        channel = shared;
        ownsChannel = false;
        position = offset;
    }

    public void writeChunk(byte[] chunk) throws Exception {
        if (chunk.length > pending.remaining()) flush();
        pending.put(chunk);
    }

    public void flush() throws IOException {
        pending.flip();
        while (pending.hasRemaining()) {
            position += channel.write(pending, position);
        }
        pending.clear();
    }

    public void close() throws IOException {
        flush();
        if (ownsChannel) channel.close();
    }
}
