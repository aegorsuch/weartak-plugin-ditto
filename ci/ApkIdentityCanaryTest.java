import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class ApkIdentityCanaryTest {
    private static void writeEntry(Path apk, String name, byte[] bytes) throws Exception {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(apk))) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(bytes);
            zip.closeEntry();
        }
    }

    private static void rejects(Path apk) throws Exception {
        try {
            ApkIdentityCanary.verify(apk);
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected invalid APK to fail");
    }

    public static void main(String[] args) throws Exception {
        Path apk = Files.createTempFile("ditto-apk-canary-", ".apk");
        try {
            writeEntry(apk, "classes.dex", new byte[] {1, 2, 3});
            ApkIdentityCanary.verify(apk);
            byte[] crossed = new byte[65530 + ApkIdentityCanary.CANARY.length];
            System.arraycopy(ApkIdentityCanary.CANARY, 0, crossed, 65530, ApkIdentityCanary.CANARY.length);
            writeEntry(apk, "classes.dex", crossed);
            rejects(apk);
            writeEntry(apk, "assets/example", new byte[] {1});
            rejects(apk);
        } finally {
            Files.deleteIfExists(apk);
        }
        System.out.println("APK identity canary tests passed");
    }
}
