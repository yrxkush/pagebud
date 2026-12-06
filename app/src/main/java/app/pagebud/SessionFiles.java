package app.pagebud;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.util.UUID;

/** Private, per-activity workspace. A lock distinguishes live editors from interrupted jobs. */
final class SessionFiles {
    final File dir;
    private final RandomAccessFile marker;
    private final FileLock lock;

    SessionFiles(File parent) throws IOException {
        synchronized (SessionFiles.class) {
            File root = new File(parent, "work");
            if (!root.isDirectory() && !root.mkdirs()) throw new IOException("Private storage is unavailable.");
            dir = new File(root, UUID.randomUUID().toString());
            if (!dir.mkdir()) throw new IOException("Could not prepare private storage.");
            marker = new RandomAccessFile(new File(dir, ".active"), "rw");
            lock = marker.getChannel().lock();
        }
    }

    void sweepAbandoned() {
        synchronized (SessionFiles.class) {
            File root = dir.getParentFile();
            File[] old = root.listFiles();
            if (old != null) for (File directory : old) {
                if (directory.equals(dir) || !directory.isDirectory()) continue;
                try (RandomAccessFile handle = new RandomAccessFile(new File(directory, ".active"), "rw")) {
                    try (FileLock previous = handle.getChannel().tryLock()) {
                        if (previous != null) remove(directory);
                    }
                } catch (OverlappingFileLockException | IOException ignored) {
                    // A different activity can be working on another document.
                }
            }
        }
    }

    File file(String suffix) {
        if (!suffix.matches("\\.[a-zA-Z0-9]{1,8}")) throw new IllegalArgumentException("Invalid file extension");
        return new File(dir, UUID.randomUUID() + suffix);
    }

    void clear() {
        File[] list = dir.listFiles();
        if (list != null) for (File file : list) if (!file.getName().equals(".active")) remove(file);
    }

    void close() {
        synchronized (SessionFiles.class) {
            try { remove(dir); } finally {
                try { lock.release(); } catch (IOException ignored) {}
                try { marker.close(); } catch (IOException ignored) {}
            }
        }
    }

    private static void remove(File file) {
        File[] children = file.isDirectory() ? file.listFiles() : null;
        if (children != null) for (File child : children) remove(child);
        file.delete();
    }
}
