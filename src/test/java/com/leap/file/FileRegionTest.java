package com.leap.file;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class FileRegionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void chunksSpanningSeveralSegmentsRestoreTheRegion() throws Exception {
        byte[] original = new byte[10_007];
        new Random(1).nextBytes(original);
        Path src = tmp.newFile("src.bin").toPath();
        Path dst = tmp.newFile("dst.bin").toPath();
        Files.write(src, original);
        int offset = 1_000;

        try (FileChannel in = FileChannel.open(src)) {
            // 100-byte chunks in 1 KiB segments: many mappings, short last chunk
            FileRegion region = new FileRegion(in, offset, original.length - offset, 100, 1024);
            assertEquals(91, region.chunks());
            FileAssembler assembler = new FileAssembler(dst.toString());
            for (int i = 0; i < region.chunks(); i++) {
                ByteBuffer chunk = region.chunk(i);
                byte[] bytes = new byte[chunk.remaining()];
                chunk.get(bytes);
                assembler.writeChunk(bytes);
            }
            assembler.close();
        }

        byte[] expected = java.util.Arrays.copyOfRange(original, offset, original.length);
        assertArrayEquals(expected, Files.readAllBytes(dst));
    }
}
