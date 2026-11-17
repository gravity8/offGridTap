package com.offgridtap.phone;

import java.io.IOException;

/**
 * Durable storage for one state snapshot. {@link #save} must be atomic and durable before it
 * returns (write to a temp file, fsync, rename; or one database transaction): after a crash,
 * {@link #load} returns either the previous snapshot or the new one, never a mix.
 *
 * <p>The wallet's snapshot is a payments database: losing a PENDING entry is a money bug.
 */
public interface BlobStore {
    /** The last saved snapshot, or null if nothing was ever saved. */
    byte[] load() throws IOException;

    void save(byte[] snapshot) throws IOException;
}
