package dev.alkon.testcontainers;

import java.io.*;
import java.nio.ByteBuffer;

/** Non-TTY Docker multiplexed raw-stream: stream byte, 3 zero bytes, uint32 big-endian size. */
final class DockerFrames {
    static void write(OutputStream out, int stream, byte[] bytes, int count) throws IOException {
        if (count == 0) return;
        synchronized (out) {
            out.write(ByteBuffer.allocate(8).put((byte) stream).put(new byte[3]).putInt(count).array());
            out.write(bytes, 0, count);
            out.flush();
        }
    }
}
