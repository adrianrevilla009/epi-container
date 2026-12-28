package dev.epi.runner;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/** Fails once more than a fixed number of bytes is written, because containers are not trusted. */
final class LimitedOutputStream extends FilterOutputStream {

    private long remaining;

    LimitedOutputStream(OutputStream out, long limit) {
        super(out);
        this.remaining = limit;
    }

    @Override
    public void write(int value) throws IOException {
        write(new byte[] {(byte) value}, 0, 1);
    }

    @Override
    public void write(byte[] data, int offset, int length) throws IOException {
        if (length > remaining) {
            throw new IOException("The container sent more data than allowed");
        }
        remaining -= length;
        out.write(data, offset, length);
    }
}
