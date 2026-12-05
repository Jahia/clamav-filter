package org.jahia.community.clamav.filters;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;

public class MultiReadHttpServletRequest extends HttpServletRequestWrapper {

    private static final int COPY_BUFFER = 8192;
    private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8;
    private static final BufferBudget UNLIMITED = new BufferBudget(() -> 0L);

    private final long maxBytes;
    private final BufferBudget budget;
    private byte[] cachedBytes;
    private int cachedLength;
    private long reserved;

    public MultiReadHttpServletRequest(HttpServletRequest request, long maxBytes) {
        this(request, maxBytes, UNLIMITED);
    }

    /**
     * @param budget shared total that every buffered body reserves its bytes from; the bytes are
     *               held until {@link #releaseBuffer()} is called
     */
    public MultiReadHttpServletRequest(HttpServletRequest request, long maxBytes, BufferBudget budget) {
        super(request);
        this.maxBytes = maxBytes;
        this.budget = budget;
    }

    @Override
    public ServletInputStream getInputStream() throws IOException {
        if (cachedBytes == null) {
            cacheInputStream();
        }
        return new CachedServletInputStream(cachedBytes, cachedLength);
    }

    /**
     * The size in bytes of the buffered body, buffering it on first access exactly as
     * {@link #getInputStream()} does (including the {@code maxBytes} cap). Lets a caller establish
     * that there is nothing to scan without materializing a second copy of the body.
     */
    public int bufferedLength() throws IOException {
        if (cachedBytes == null) {
            cacheInputStream();
        }
        return cachedLength;
    }

    /**
     * Returns the bytes reserved for this body to the shared budget. Call once the request is
     * complete; calling it again is harmless.
     */
    public void releaseBuffer() {
        budget.release(reserved);
        reserved = 0;
    }

    @Override
    public BufferedReader getReader() throws IOException {
        return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }

    private void cacheInputStream() throws IOException {
        final long declared = getContentLengthLong();
        if (declared > 0) {
            checkSize(declared);
            reserveUpTo(declared);
        }
        byte[] data = new byte[0];
        int size = 0;
        final byte[] buf = new byte[COPY_BUFFER];
        try (InputStream in = super.getInputStream()) {
            int read;
            while ((read = in.read(buf)) >= 0) {
                final long needed = (long) size + read;
                checkSize(needed);
                if (needed > data.length) {
                    data = grow(data, needed, declared);
                }
                System.arraycopy(buf, 0, data, size, read);
                size = (int) needed;
            }
        }
        cachedBytes = data;
        cachedLength = size;
    }

    private void checkSize(long size) throws RequestTooLargeException {
        if (maxBytes > 0 && size > maxBytes) {
            throw new RequestTooLargeException(maxBytes);
        }
        if (size > MAX_ARRAY_SIZE) {
            throw new RequestTooLargeException(MAX_ARRAY_SIZE);
        }
    }

    /**
     * Grows the buffer to hold at least {@code needed} bytes: doubling, but never past the declared
     * length (when the body fits in it) nor past the size cap, so a body of known length is held in
     * an array of exactly that length.
     */
    private byte[] grow(byte[] data, long needed, long declared) throws BufferBudgetExceededException {
        long capacity = Math.max(needed, Math.max((long) data.length * 2, COPY_BUFFER));
        if (declared >= needed) {
            capacity = Math.min(capacity, declared);
        }
        capacity = Math.min(capacity, maxBytes > 0 ? maxBytes : MAX_ARRAY_SIZE);
        reserveUpTo(capacity);
        return Arrays.copyOf(data, (int) capacity);
    }

    private void reserveUpTo(long bytes) throws BufferBudgetExceededException {
        final long missing = bytes - reserved;
        if (missing <= 0) {
            return;
        }
        if (!budget.tryReserve(missing)) {
            throw new BufferBudgetExceededException(budget.limit());
        }
        reserved += missing;
    }

    /** Thrown when the shared buffer budget cannot hold this body at the moment. */
    public static final class BufferBudgetExceededException extends IOException {
        private static final long serialVersionUID = 1L;
        private final long limit;
        BufferBudgetExceededException(long limit) {
            super("Request body does not fit in the shared buffer budget of " + limit + " bytes");
            this.limit = limit;
        }
        public long getLimit() {
            return limit;
        }
    }

    public static final class RequestTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;
        private final long limit;
        RequestTooLargeException(long limit) {
            super("Request body exceeds the configured maximum of " + limit + " bytes");
            this.limit = limit;
        }
        public long getLimit() {
            return limit;
        }
    }

    private static final class CachedServletInputStream extends ServletInputStream {

        private final ByteArrayInputStream input;

        CachedServletInputStream(byte[] bytes, int length) {
            this.input = new ByteArrayInputStream(bytes, 0, length);
        }

        @Override
        public boolean isFinished() {
            return input.available() == 0;
        }

        @Override
        public boolean isReady() {
            return input.available() > 0;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            // no-op
        }

        @Override
        public int read() {
            return input.read();
        }

        @Override
        public int read(byte[] b, int off, int len) {
            return input.read(b, off, len);
        }
    }
}
