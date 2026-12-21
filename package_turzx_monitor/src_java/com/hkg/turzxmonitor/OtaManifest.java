package com.hkg.turzxmonitor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.regex.Pattern;

import static com.hkg.turzxmonitor.TurzxMonitorMain.*;

/** A canonical, flat JSON envelope. The first six fields remain readable by legacy clients. */
final class OtaManifest {
    static final Charset UTF = Charset.forName("UTF-8");
    // SHA-256 of the v1.5.25 production shortcut signing certificate, not a GitHub TLS leaf.
    static final String CERT_SHA = "9948946e3debec5730a4ad61616252bf67b1d81003c705c4348437fa55615eb3";
    static final String REPO = "GRT47/HKG_5W_TurzxMonitor";
    static final String CHANNEL = "main/ota";
    static final int MAX_META = 32768;
    static final int[] LIMITS = {OTA_JAR_B64_MAX_BYTES, 262144, 262144};
    private static final String[] TYPES = {"jar", "daemon", "launch"};
    private static final Pattern VERSION = Pattern.compile("(?:0|[1-9][0-9]{0,5})(?:\\.(?:0|[1-9][0-9]{0,5})){2}");
    final String version;
    final String[] hashes = new String[3];
    final int[] sizes = new int[3];
    final int wireSize;

    private OtaManifest(Map<String, String> fields) throws IOException {
        version = fields.get("version");
        require(validVersion(version), "version");
        for (int i = 0; i < 3; i++) {
            hashes[i] = fields.get("sha256_" + TYPES[i]);
            require(hashes[i] != null && hashes[i].matches("[0-9a-f]{64}"), "SHA-256");
            sizes[i] = size(fields.get("size_" + TYPES[i]), LIMITS[i]);
        }
        wireSize = size(fields.get("size_b64"), LIMITS[0]);
        require(wireSize >= ((sizes[0] + 2) / 3) * 4, "Base64 size");
    }

    private static int size(String value, int limit) throws IOException {
        require(value != null && value.matches("[1-9][0-9]{0,7}"), "size");
        int n = Integer.parseInt(value);
        require(n <= limit, "size limit");
        return n;
    }

    static void require(boolean ok, String what) throws IOException {
        if (!ok) throw new IOException("Invalid OTA " + what);
    }

    static boolean validVersion(String value) {
        return value != null && VERSION.matcher(value).matches();
    }

    static int compare(String a, String b) throws IOException {
        require(validVersion(a) && validVersion(b), "version comparison");
        String[] l = a.split("\\."), r = b.split("\\.");
        for (int i = 0; i < 3; ++i) {
            int d = Integer.parseInt(l[i]) - Integer.parseInt(r[i]);
            if (d != 0) return d;
        }
        return 0;
    }

    static byte[] signedBytes(String json) {
        return ("HKG-TURZX-OTA-v1\n" + json).getBytes(UTF);
    }

    static OtaManifest verify(byte[] bytes) throws Exception {
        require(bytes != null && bytes.length > 0 && bytes.length <= MAX_META, "metadata");
        String raw = new String(bytes, UTF);
        Map<String, String> f = parseJsonFlatMap(raw);
        OtaManifest m = new OtaManifest(f);
        String cert = f.get("certificate"), proof = f.get("signature");
        require(cert != null && proof != null && cert.matches("[A-Za-z0-9+/]+={0,2}")
                && proof.matches("[A-Za-z0-9+/]+={0,2}"), "signature fields");
        // Regenerate the exact wire representation to reject duplicates, extra fields, alternate
        // destinations and ambiguous parses even on API 19 where a JSON library is not bundled.
        String unsigned = "{\n  \"package\": \"hkg.turzxmonitor\",\n  \"version\": \"" + m.version + "\"";
        for (int i = 0; i < 3; ++i) unsigned += ",\n  \"sha256_" + TYPES[i] + "\": \"" + m.hashes[i] + "\"";
        unsigned += ",\n  \"repo\": \"" + REPO + "\",\n  \"channel\": \"" + CHANNEL + "\"";
        for (int i = 0; i < 3; ++i) unsigned += ",\n  \"size_" + TYPES[i] + "\": \"" + m.sizes[i] + "\"";
        unsigned += ",\n  \"size_b64\": \"" + m.wireSize + "\"";
        require(raw.equals(unsigned + ",\n  \"certificate\": \"" + cert + "\",\n  \"signature\": \"" + proof + "\"\n}\n"), "envelope");
        byte[] der = decodeBase64(cert);
        require(CERT_SHA.equals(sha256Hex(der)) && cert.equals(encodeBase64(der)), "publisher");
        X509Certificate c = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(c.getPublicKey());
        verifier.update(signedBytes(unsigned + "\n}\n"));
        byte[] signature = decodeBase64(proof);
        require(proof.equals(encodeBase64(signature)) && verifier.verify(signature), "signature");
        return m;
    }
}
