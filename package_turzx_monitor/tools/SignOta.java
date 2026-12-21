package com.hkg.turzxmonitor;

import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;

/** Host only. Sign exactly the vehicle manifest with the existing production identity. */
public final class SignOta {
    public static void main(String[] args) throws Exception {
        char[] pass = System.getenv("HKG_SHORTCUT_PASSWORD").toCharArray();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[0])) {
            store.load(in, pass);
        }
        byte[] cert = store.getCertificate("hkgturzx").getEncoded();
        OtaManifest.require(OtaManifest.CERT_SHA.equals(TurzxMonitorMain.sha256Hex(cert)), "signing identity");
        String doc = new String(Files.readAllBytes(Paths.get(args[1])), OtaManifest.UTF);
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign((PrivateKey) store.getKey("hkgturzx", pass));
        signer.update(OtaManifest.signedBytes(doc));
        Base64.Encoder enc = Base64.getEncoder();
        String signed = doc.substring(0, doc.length() - 3)
                + ",\n  \"certificate\": \"" + enc.encodeToString(cert)
                + "\",\n  \"signature\": \"" + enc.encodeToString(signer.sign()) + "\"\n}\n";
        byte[] result = signed.getBytes(OtaManifest.UTF);
        OtaManifest.verify(result);
        Files.write(Paths.get(args[2]), result);
    }
}
