import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class ApkIdentityCanary {
    static final byte[] CANARY = "WEARTAK_SYNTHETIC_IDENTITY_CANARY_364".getBytes(StandardCharsets.US_ASCII);

    static void verify(Path path) throws Exception {
        try (ZipFile apk = new ZipFile(path.toFile())) {
            if (apk.getEntry("classes.dex") == null) {
                throw new IllegalArgumentException("APK is missing classes.dex");
            }
            var entries = apk.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                try (InputStream input = apk.getInputStream(entry)) {
                    byte[] buffer = new byte[65536 + CANARY.length - 1];
                    int remaining = 0;
                    int count;
                    while ((count = input.read(buffer, remaining, buffer.length - remaining)) != -1) {
                        int length = remaining + count;
                        for (int i = 0; i <= length - CANARY.length; i++) {
                            if (Arrays.equals(buffer, i, i + CANARY.length, CANARY, 0, CANARY.length)) {
                                throw new IllegalArgumentException("Synthetic identity found in APK entry: " + entry.getName());
                            }
                        }
                        remaining = Math.min(length, CANARY.length - 1);
                        System.arraycopy(buffer, length - remaining, buffer, 0, remaining);
                    }
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected APK path");
        verify(Path.of(args[0]));
        System.out.println("Synthetic identity absent from APK entries");
    }
}
