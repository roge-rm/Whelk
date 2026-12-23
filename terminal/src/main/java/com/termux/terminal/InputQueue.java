package com.termux.terminal;

import java.util.ArrayDeque;

/**
 * What the user typed or pasted, waiting for the writer thread. Writing never waits for room: it
 * happens on the main thread, which would freeze behind a slow line or a login that needs it.
 */
final class InputQueue {

    /** Past this, writes are dropped, as the far end can ask for replies without reading them. */
    static final int MAX_BYTES = 8 * 1024 * 1024;

    private final ArrayDeque<byte[]> mChunks = new ArrayDeque<>();
    /** How much of the first chunk has been read. */
    private int mOffset;
    private int mStoredBytes;
    private boolean mOpen = true;

    public synchronized void close() {
        mOpen = false;
        mChunks.clear();
        notifyAll();
    }

    /** Returns false if it was dropped. */
    public synchronized boolean write(byte[] data, int offset, int count) {
        if (!mOpen || count > MAX_BYTES - mStoredBytes) return false;
        if (count <= 0) return true;
        byte[] chunk = new byte[count];
        System.arraycopy(data, offset, chunk, 0, count);
        mChunks.add(chunk);
        mStoredBytes += count;
        notifyAll();
        return true;
    }

    /** Waits for input and fills as much of the buffer as there is. Returns -1 once closed. */
    public synchronized int read(byte[] buffer) {
        while (mStoredBytes == 0 && mOpen) {
            try {
                wait();
            } catch (InterruptedException e) {
                // Ignore.
            }
        }
        if (!mOpen) return -1;
        int total = 0;
        while (total < buffer.length && !mChunks.isEmpty()) {
            byte[] chunk = mChunks.peek();
            int n = Math.min(chunk.length - mOffset, buffer.length - total);
            System.arraycopy(chunk, mOffset, buffer, total, n);
            total += n;
            mOffset += n;
            if (mOffset == chunk.length) {
                mChunks.remove();
                mOffset = 0;
            }
        }
        mStoredBytes -= total;
        return total;
    }
}
