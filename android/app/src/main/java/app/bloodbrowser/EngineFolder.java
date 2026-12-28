package app.bloodbrowser;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Base64;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Collections;
import java.util.Map;
import java.util.TimeZone;

/**
 * Lays out what a Linux program expects around the engine. Android runs programs only from the
 * app's library folder, which changes with every install, so the engine starts in a folder of
 * links to it; engine/port.py made it look for its loader there.
 */
final class EngineFolder {
    final File dir;
    final Map<String, String> env;
    final String zone;

    private EngineFolder(File dir, Map<String, String> env, String zone) {
        this.dir = dir;
        this.env = env;
        this.zone = zone;
    }

    static EngineFolder prepare(Context c) throws IOException {
        File dir = new File(c.getFilesDir(), "run");
        File sys = new File(dir, "sys");
        if (!sys.isDirectory() && !sys.mkdirs()) throw new IOException("Cannot create " + sys);
        String libs = c.getApplicationInfo().nativeLibraryDir;
        String[] links = {"blood", "libblood.so", "ld.so", "libld.so", "shim.so", "libshim.so", "libc.so.6", "libc6.so", "libm.so.6", "libm6.so",
                "libpthread.so.0", "libpthread0.so", "libdl.so.2", "libdl2.so"};
        for (int i = 0; i < links.length; i += 2) {
            File target = new File(libs, links[i + 1]);
            if (!target.isFile()) throw new IOException("This build has no engine for " + String.join(", ", android.os.Build.SUPPORTED_ABIS));
            link(target.getPath(), new File(dir, links[i]).getPath());
        }
        // Whole paths would change with an update of the app; these are read in the engine's folder.
        write(new File(dir, "ld.so.preload"), "./shim.so ./libc.so.6 ./libm.so.6 ./libpthread.so.0 ./libdl.so.2\n");
        write(new File(sys, "fonts.conf"), "<?xml version=\"1.0\"?><fontconfig><dir>/system/fonts</dir><dir>/product/fonts</dir></fontconfig>");
        certificates(new File(sys, "ca.pem"));
        String zone = TimeZone.getDefault().getID();
        if (!zone(zone, new File(sys, "zoneinfo/" + zone))) {
            int minutes = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000;
            zone = String.format(java.util.Locale.ROOT, "%s%02d:%02d", minutes < 0 ? "-" : "+", Math.abs(minutes) / 60, Math.abs(minutes) % 60);
        }
        return new EngineFolder(dir, Map.of("HOME", c.getFilesDir().getPath(), "TMPDIR", c.getCacheDir().getPath(), "TZ", zone, "BLOOD_BROWSER_NO_UPDATE_NOTIFIER", "1"), zone);
    }

    private static void link(String target, String path) throws IOException {
        try {
            try {
                if (Os.readlink(path).equals(target)) return;
                Os.remove(path);
            } catch (ErrnoException e) {
                // There is none yet.
            }
            Os.symlink(target, path);
        } catch (ErrnoException e) {
            throw new IOException(e);
        }
    }

    static void write(File f, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** The authorities this device trusts, with those its owner added, as one file. */
    private static void certificates(File f) throws IOException {
        try {
            KeyStore store = KeyStore.getInstance("AndroidCAStore");
            store.load(null, null);
            StringBuilder b = new StringBuilder();
            for (String alias : Collections.list(store.aliases())) {
                b.append("-----BEGIN CERTIFICATE-----\n").append(Base64.encodeToString(store.getCertificate(alias).getEncoded(), Base64.DEFAULT)).append("-----END CERTIFICATE-----\n");
            }
            write(f, b.toString());
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException("The device's certificates can't be read", e);
        }
    }

    /** Copies one zone out of Android's file of all of them. */
    private static boolean zone(String id, File to) {
        for (String path : new String[] {"/apex/com.android.tzdata/etc/tz/tzdata", "/system/usr/share/zoneinfo/tzdata"}) {
            try (RandomAccessFile f = new RandomAccessFile(path, "r")) {
                f.seek(12);
                int index = f.readInt(), data = f.readInt();
                byte[] name = new byte[40];
                for (int at = index; at < data; at += 52) {
                    f.seek(at);
                    f.readFully(name);
                    if (!new String(name, StandardCharsets.US_ASCII).trim().equals(id)) continue;
                    int start = f.readInt(), length = f.readInt();
                    byte[] b = new byte[length];
                    f.seek((long) data + start);
                    f.readFully(b);
                    File parent = to.getParentFile();
                    if (!parent.isDirectory() && !parent.mkdirs()) return false;
                    try (FileOutputStream out = new FileOutputStream(to)) {
                        out.write(b);
                    }
                    return true;
                }
            } catch (IOException e) {
                // The other place, or an offset instead.
            }
        }
        return false;
    }
}
