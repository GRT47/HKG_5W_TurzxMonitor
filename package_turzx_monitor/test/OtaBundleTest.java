package com.hkg.turzxmonitor;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static com.hkg.turzxmonitor.OtaBundle.*;
import static com.hkg.turzxmonitor.OtaManifest.UTF;

/**
 * Host-only OTA test. Arguments are the candidate ota/ and an older ota/ directory.
 * The test never executes the captured files, contacts a device or needs signing keys.
 */
public final class OtaBundleTest {
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
    private static class PowerLoss extends Error {}
    private static final class Disk extends Storage {
        int writes, failAt;
        boolean powerLoss;
        @Override void sync() {}
        @Override void move(File src, File dst) throws IOException {
            if (src.getPath().contains(File.separator + "next" + File.separator)
                    && !src.getName().endsWith(".tmp") && ++writes == failAt) {
                if (powerLoss) throw new PowerLoss();
                throw new IOException("Injected commit failure");
            }
            // Android rename(2) replaces an existing file atomically. File.renameTo on Windows does not.
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static class Remote implements Source {
        final Path ota;
        int calls;
        String corrupt, cut;
        Remote(Path path) { ota = path; }
        @Override public void check() {}
        @Override public byte[] get(String name, int limit) throws IOException {
            calls++;
            byte[] bytes = Files.readAllBytes(ota.resolve(name));
            OtaBundleTest.check(bytes.length <= limit, "download cap");
            if (name.equals(cut)) return Arrays.copyOf(bytes, bytes.length / 2);
            if (name.equals(corrupt)) bytes[64] = (byte) (bytes[64] == 'a' ? 'b' : 'a');
            return bytes;
        }
    }

    private final Path root;
    private final Disk disk = new Disk();
    private final OtaBundle bundle;
    private final Remote remote;
    private final byte[] meta;
    private final String from, to;

    private static byte[] fixture(Path dir, int i) throws IOException {
        if (i == 0) return Base64.getMimeDecoder().decode(Files.readAllBytes(dir.resolve(NAMES[0])));
        return Files.readAllBytes(dir.resolve(i == 3 ? "version.json" : NAMES[i]));
    }

    private OtaBundleTest(Path release, Path old) throws Exception {
        root = Files.createTempDirectory("turzx-ota-");
        remote = new Remote(release);
        bundle = new OtaBundle(root.toFile(), disk);
        meta = fixture(release, 3);
        to = OtaManifest.verify(meta).version;
        from = TurzxMonitorMain.parseJsonFlatMap(new String(fixture(old, 3), UTF)).get("version");
        for (int i = 0; i < PATHS.length; i++) {
            Path dest = root.resolve(PATHS[i]);
            Files.createDirectories(dest.getParent());
            Files.write(dest, fixture(old, i));
        }
        System.out.println("Fixtures " + root + " " + from + " -> " + to);
    }

    private static void same(Path dir, Path expected) throws Exception {
        for (int i = 0; i < PATHS.length; i++)
            check(Arrays.equals(Files.readAllBytes(dir.resolve(PATHS[i])), fixture(expected, i)), PATHS[i]);
    }

    private void reject(byte[] bytes, String running) throws Exception {
        try {
            bundle.update(remote, bytes, running, true, true);
            throw new AssertionError("Accepted invalid release");
        } catch (IOException expected) {
            check(!bundle.busy(), "unfinished rollback");
        }
    }

    private void trial() throws IOException {
        disk.move(new File(bundle.journal, "pending"), new File(bundle.journal, "trial"));
    }

    private void run(Path old) throws Exception {
        check(OtaManifest.compare("1.5.10","1.5.9") > 0, "numeric order");
        check(bundle.update(remote, meta, from, false, false) == AVAILABLE && remote.calls == 0, "probe");
        reject(meta, "99.0.0");
        reject(fixture(old, 3), to); // an unsigned legacy manifest must not replace the running generation
        String raw = new String(meta, UTF);
        for (String field : new String[]{"version","package","channel","repo","certificate","signature",
                "sha256_jar","sha256_daemon","sha256_launch","size_jar","size_b64","size_launch","size_daemon"}) {
            String prefix = "\"" + field + "\": \"";
            int pos = raw.indexOf(prefix) + prefix.length();
            String changed = raw.substring(0, pos) + (raw.charAt(pos) == '1' ? '2' : '1') + raw.substring(pos + 1);
            reject(changed.getBytes(UTF), from);
        }
        reject(raw.replace("{", "{\"version\":\"0.0.0\",").getBytes(UTF), from);
        reject(Arrays.copyOf(meta, meta.length / 2), from);
        check(remote.calls == 0, "metadata must be verified before payloads");
        for (String file : NAMES) {
            remote.corrupt = file;
            reject(meta, from);
            remote.corrupt = null;
            remote.cut = file;
            reject(meta, from);
            remote.cut = null;
            same(root, old);
        }
        for (int i = 1; i <= 4; ++i) {
            disk.writes = 0;
            disk.failAt = i;
            reject(meta, from);
            same(root, old);
            disk.writes = 0;
            disk.powerLoss = true;
            try {
                bundle.update(remote, meta, from, true, true);
                throw new AssertionError("missing simulated power loss");
            } catch (PowerLoss expected) {
                check(bundle.busy(), "durable installing marker");
                new OtaBundle(root.toFile(), disk).restore();
                same(root, old);
            }
            disk.powerLoss = false;
        }
        disk.failAt = 0;
        check(bundle.update(remote, meta, from, true, false) == PENDING, "retry");
        same(root, remote.ota);
        same(bundle.previous.toPath(), old);
        trial();
        try {
            bundle.confirm(from);
            throw new AssertionError("wrong version confirmed");
        } catch (IOException expected) { check(bundle.busy(), "must still be on trial"); }
        // Simulate a watchdog restart before the new generation signals healthy telemetry.
        bundle.restore();
        same(root, old);
        check(bundle.failedTrial(meta), "prevent automatic crash loop");
        check(bundle.update(remote, meta, from, true, false) == PENDING, "retry after crash");
        trial();
        bundle.confirm(to);
        check(!bundle.busy() && !bundle.failedTrial(meta), "confirmation");
        same(root, remote.ota);
        same(bundle.previous.toPath(), old);
        int calls = remote.calls;
        check(bundle.update(remote, meta, to, true, false) == CURRENT && calls == remote.calls, "same");
        Files.write(root.resolve(PATHS[1]), "broken script".getBytes(UTF));
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(
                new ByteArrayInputStream(fixture(remote.ota, 0)))) {
            final Map<String,byte[]> embedded = new HashMap<String,byte[]>();
            java.util.zip.ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (!entry.getName().endsWith(".sh")) continue;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int n;
                while ((n = zip.read(buffer)) != -1) out.write(buffer, 0, n);
                embedded.put(entry.getName(), out.toByteArray());
            }
            check(Arrays.equals(embedded.get("assets/launch.sh"), fixture(remote.ota, 2)), "launcher copy");
            Remote offline = new Remote(remote.ota) {
                @Override public byte[] get(String name, int limit) {
                    return embedded.get("assets/" + name);
                }
            };
            check(bundle.repairLegacyScripts(to, offline) == PENDING && remote.calls == calls, "offline repair");
            same(bundle.previous.toPath(), old);
        }
        trial();
        bundle.confirm(to);
        same(root, remote.ota);
        check(bundle.update(remote, meta, to, true, true) == PENDING, "forced reinstall");
        trial();
        bundle.confirm(to);
        same(root, remote.ota);
        check(!bundle.recoverIfDamaged(), "healthy generation must not be rolled back");
        Files.write(root.resolve(PATHS[0]), "corrupt non-empty JAR".getBytes(UTF));
        check(bundle.recoverIfDamaged(), "full recovery after later damage");
        same(root, remote.ota);
        System.out.println("PASS signed OTA, integrity, interruption, rollback, retry, repair, version floor");
    }

    public static void main(String[] args) throws Exception {
        Path old = Paths.get(args[1]);
        new OtaBundleTest(Paths.get(args[0]), old).run(old);
    }
}
