package tricatch.oehostsapp.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CaTest {

    /** A PKCS#12 file with a self-signed CA, made by the JDK's keytool. */
    private static Path ca(Path dir, String algorithm) throws Exception {
        Path store = dir.resolve(algorithm + ".p12");
        Process made = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-keyalg", algorithm,
                "-alias", "ca", "-dname", "CN=Test CA", "-ext", "bc=ca:true", "-storetype", "PKCS12", "-storepass", "secret", "-keystore", store.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertEquals(0, made.waitFor());
        return store;
    }

    @Test
    void onlyAnRsaCa_canBeImported(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("root-ca");
        for (String algorithm : new String[]{"EC", "Ed25519"}) {
            Path store = ca(dir, algorithm);
            Ca.ImportException e = assertThrows(Ca.ImportException.class, () -> Ca.importInto(target, null, store, "secret"));
            assertEquals("app.settings.ca.import.error.algorithm", e.code);
            assertFalse(Files.exists(target));
        }
        Ca.importInto(target, null, ca(dir, "RSA"), "secret");
        assertTrue(Files.exists(target.resolve("ca.cer")));
    }
}
