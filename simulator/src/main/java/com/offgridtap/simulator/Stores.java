package com.offgridtap.simulator;

import com.offgridtap.phone.BlobStore;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** Snapshot stores for the simulator. */
public final class Stores {

    private Stores() {
    }

    /** In memory; survives a simulated crash as long as the same instance is reused. */
    public static final class Memory implements BlobStore {
        private byte[] snapshot;
        private int saves;

        @Override
        public synchronized byte[] load() {
            return snapshot == null ? null : snapshot.clone();
        }

        @Override
        public synchronized void save(byte[] s) {
            snapshot = s.clone();
            saves++;
        }

        public synchronized int saveCount() {
            return saves;
        }
    }

    /**
     * Simulates the process dying during a save: the {@code failAt}-th save from now (1-based)
     * fails without writing, and so does every later one, as if the app were gone. Reopen the
     * wallet or terminal on {@link #underlying()} to "restart the app".
     */
    public static final class Crashing implements BlobStore {
        private final BlobStore underlying;
        private int remaining;
        private boolean dead;

        public Crashing(BlobStore underlying, int failAt) {
            this.underlying = underlying;
            this.remaining = failAt;
        }

        @Override
        public synchronized byte[] load() throws IOException {
            return underlying.load();
        }

        @Override
        public synchronized void save(byte[] s) throws IOException {
            if (dead || --remaining == 0) {
                dead = true;
                throw new IOException("simulated crash");
            }
            underlying.save(s);
        }

        public synchronized boolean crashed() {
            return dead;
        }

        public BlobStore underlying() {
            return underlying;
        }
    }

    /** One file, replaced atomically: write a temp file, fsync it, rename over the old one. */
    public static final class FileBacked implements BlobStore {
        private final File file;

        public FileBacked(File file) {
            this.file = file;
        }

        @Override
        public byte[] load() throws IOException {
            return file.exists() ? Files.readAllBytes(file.toPath()) : null;
        }

        @Override
        public void save(byte[] s) throws IOException {
            File tmp = new File(file.getPath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(s);
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        }
    }
}
