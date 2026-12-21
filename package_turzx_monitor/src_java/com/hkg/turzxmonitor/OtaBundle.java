package com.hkg.turzxmonitor;

import java.io.*;
import java.nio.channels.FileLock;
import java.security.MessageDigest;
import java.util.Arrays;
import static com.hkg.turzxmonitor.OtaManifest.*;
import static com.hkg.turzxmonitor.TurzxMonitorMain.*;

/**
 * One signed generation per restart. The daemon never starts a mixed generation.
 * Durable states: installing -> pending -> trial -> confirmed, or -> restored.
 * The private previous/ slot is independent of the old launcher's mutable .bak.
 */
public final class OtaBundle {
    static final String[] PATHS = {"bin/turzxmonitor.jar", "svc/turzx-daemon.sh", "bin/launch.sh", "config/version.json"};
    static final String[] NAMES = {"turzxmonitor.b64", "turzx-daemon.sh", "launch.sh"};
    static final int CURRENT = 0, AVAILABLE = 1, PENDING = 2;

    interface Source {
        byte[] get(String name, int limit) throws IOException;
        void check() throws IOException;
    }

    // One filesystem for the journal, staging and targets. Never fall back to truncating a live file.
    static class Storage {
        void move(File from, File to) throws IOException {
            require(from.renameTo(to), "rename " + to.getName());
        }
        void sync() throws IOException {
            try {
                String[] command = new File("/system/bin/sync").canExecute()
                        ? new String[]{"/system/bin/sync"} : new String[]{"/system/bin/busybox", "sync"};
                require(Runtime.getRuntime().exec(command).waitFor() == 0, "sync");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("sync interrupted", e);
            }
        }
    }

    final File root, journal, previous, next;
    private final Storage storage;

    OtaBundle(File root, Storage storage) {
        this.root = root;
        this.storage = storage;
        journal = new File(root, ".ota");
        previous = new File(journal, "previous");
        next = new File(journal, "next");
    }

    private static void mkdir(File dir) throws IOException {
        require(dir.isDirectory() || dir.mkdirs() || dir.isDirectory(), "directory");
    }

    private static byte[] read(File f, int max) throws IOException {
        long size = f.length();
        require(f.isFile() && size > 0 && size <= max, "file length " + f.getName());
        byte[] data = new byte[(int) size];
        DataInputStream in = new DataInputStream(new FileInputStream(f));
        try {
            in.readFully(data);
            require(in.read() == -1, "extra bytes");
        } finally { in.close(); }
        return data;
    }

    private static String digest(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        } finally { in.close(); }
        StringBuilder result = new StringBuilder(64);
        for (byte b : md.digest()) result.append(Integer.toHexString(256 + (b & 255)).substring(1));
        return result.toString();
    }

    private void write(File f, byte[] bytes) throws Exception {
        mkdir(f.getParentFile());
        File tmp = new File(f.getPath() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(bytes);
            out.getFD().sync();
        } finally { out.close(); }
        require(tmp.length() == bytes.length && sha256Hex(bytes).equals(digest(tmp)), "write " + f.getName());
        require(tmp.setReadable(true, false), "read permission");
        if (f.getName().endsWith(".sh")) require(tmp.setExecutable(true, false), "script permission");
        storage.move(tmp, f);
    }

    private static boolean matches(File dir, OtaManifest m, int i) throws Exception {
        File f = new File(dir, PATHS[i]);
        return f.isFile() && f.length() == m.sizes[i] && m.hashes[i].equals(digest(f));
    }

    private static void validate(File dir, byte[] manifest) throws Exception {
        OtaManifest m = verify(manifest);
        for (int i = 0; i < 3; i++) require(matches(dir, m, i), NAMES[i]);
        require(Arrays.equals(manifest, read(new File(dir, PATHS[3]), MAX_META)), "installed manifest");
    }

    private File state(String name) { return new File(journal, name); }

    boolean busy() {
        return state("installing").exists() || state("pending").exists() || state("trial").exists();
    }

    // Do not reinstall a generation that failed its trial on every automatic boot check.
    boolean failedTrial(byte[] meta) throws IOException {
        File blocked = state("failed");
        return blocked.isFile() && sha256Hex(meta).equals(new String(read(blocked, 128), UTF));
    }

    private static int limit(int i) { return i == 3 ? MAX_META : LIMITS[i]; }

    private byte[] snapshot(boolean repair) throws Exception {
        // A partial same-version installation must not replace an existing good rollback slot.
        if (repair && state("confirmed").isFile()) {
            byte[] index = read(state("confirmed"), 1024);
            verifyBackup(index);
            return index;
        }
        StringBuilder hashes = new StringBuilder();
        for (int i = 0; i < PATHS.length; i++) {
            File source = new File(root, PATHS[i]);
            if (repair && (i == 1 || i == 2) && source.length() == 0)
                source = new File(next, PATHS[i]);
            byte[] bytes = read(source, limit(i));
            write(new File(previous, PATHS[i]), bytes);
            hashes.append(sha256Hex(bytes)).append('\n');
        }
        return hashes.toString().getBytes(UTF);
    }

    private void stage(Source source, OtaManifest m, byte[] meta, boolean force) throws Exception {
        for (int i = 0; i < 3; ++i) {
            source.check();
            byte[] data;
            if (!force && matches(root, m, i)) {
                data = read(new File(root, PATHS[i]), limit(i));
            } else {
                int size = i == 0 ? m.wireSize : m.sizes[i];
                data = source.get(NAMES[i], size);
                require(data != null && data.length == size, "download " + NAMES[i]);
                if (i == 0) data = decodeBase64(new String(data, UTF));
            }
            require(data.length == m.sizes[i] && m.hashes[i].equals(sha256Hex(data)), NAMES[i]);
            write(new File(next, PATHS[i]), data);
        }
        write(new File(next, PATHS[3]), meta);
        validate(next, meta);
    }

    // Legacy clients could write the new version and JAR while silently skipping a script.
    // The two small scripts in that same JAR allow an offline repair on the first startup.
    int repairLegacyScripts(String running, Source embedded) throws Exception {
        if (busy()) return CURRENT;
        byte[] meta = read(new File(root, PATHS[3]), MAX_META);
        OtaManifest m = verify(meta);
        require(m.version.equals(running), "local version");
        if (failedTrial(meta)) return CURRENT;
        if (matches(root, m, 1) && matches(root, m, 2)) return CURRENT;
        require(matches(root, m, 0), "local JAR");
        return update(embedded, meta, running, true, false);
    }

    int update(Source source, byte[] meta, String running, boolean apply, boolean force) throws Exception {
        OtaManifest m = verify(meta);
        require(compare(m.version, running) >= 0, "downgrade");
        mkdir(journal);
        RandomAccessFile lockFile = new RandomAccessFile(state("lock"), "rw");
        try {
            FileLock lock = lockFile.getChannel().tryLock();
            require(lock != null && !busy(), "transaction in progress");
            byte[] local = read(new File(root, PATHS[3]), MAX_META);
            String installed = parseJsonFlatMap(new String(local, UTF)).get("version");
            require(compare(m.version, installed) >= 0, "installed version");
            boolean same = Arrays.equals(local, meta);
            boolean intact = same && matches(root, m, 0) && matches(root, m, 1) && matches(root, m, 2);
            if (intact && !force) return CURRENT;
            if (!apply) return AVAILABLE;
            stage(source, m, meta, force);
            source.check();
            byte[] before = snapshot(same && !intact);
            write(state("target"), sha256Hex(meta).getBytes(UTF));
            storage.sync();
            source.check();
            write(state("installing"), before);
            try {
                storage.sync();
                // Keep the daemon executable across power loss. Replace the manifest last.
                for (String path : PATHS) {
                    source.check();
                    storage.move(new File(next, path), new File(root, path));
                }
                validate(root, meta);
                storage.sync();
                source.check();
                storage.move(state("installing"), state("pending"));
            } catch (Exception failure) {
                restore();
                throw failure;
            }
            return PENDING;
        } finally { lockFile.close(); }
    }

    private String[] verifyBackup(byte[] index) throws Exception {
        String[] expected = new String(index, UTF).split("\n");
        require(expected.length == PATHS.length, "rollback index");
        for (int i = 0; i < PATHS.length; i++) {
            require(expected[i].equals(digest(new File(previous, PATHS[i]))), "backup " + PATHS[i]);
        }
        return expected;
    }

    // Called by the saved daemon helper, also safe to re-enter if power failed during restoration.
    void restore() throws Exception {
        File marker = state("installing").exists() ? state("installing") : state("trial");
        String[] expected = verifyBackup(read(marker, 1024));
        for (int i = 0; i < PATHS.length; i++) {
            File f = new File(root, PATHS[i]);
            write(f, read(new File(previous, PATHS[i]), limit(i)));
            require(expected[i].equals(digest(f)), "restore " + PATHS[i]);
        }
        if (marker.equals(state("trial")) && state("target").isFile())
            storage.move(state("target"), state("failed"));
        storage.sync();
        storage.move(marker, state("confirmed"));
    }

    void confirm(String running) throws Exception {
        File trial = state("trial");
        if (!trial.isFile()) return;
        byte[] local = read(new File(root, PATHS[3]), MAX_META);
        require(verify(local).version.equals(running), "running version");
        validate(root, local);
        if (failedTrial(local)) storage.move(state("failed"), state("retried"));
        storage.move(trial, state("confirmed"));
    }

    // A later missing or corrupted JAR should not be paired with newer scripts.
    // Only roll back an already confirmed install if its contents actually changed.
    boolean recoverIfDamaged() throws Exception {
        if (busy() || !state("confirmed").isFile() || !state("target").isFile()) return false;
        try {
            validate(root, read(new File(root, PATHS[3]), MAX_META));
            return false;
        } catch (Exception damaged) {
            verifyBackup(read(state("confirmed"), 1024));
            storage.move(state("confirmed"), state("trial"));
            restore();
            return true;
        }
    }

    /** Entry point for app_process using the saved, last working JAR, not the failing candidate. */
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IOException("Invalid recovery request");
        OtaBundle bundle = new OtaBundle(new File(args[1]), new Storage());
        if ("restore".equals(args[0])) bundle.restore();
        else if ("check".equals(args[0])) {
            if (bundle.recoverIfDamaged()) System.exit(10);
        } else throw new IOException("Invalid recovery request");
    }
}
