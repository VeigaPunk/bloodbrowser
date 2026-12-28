package app.bloodbrowser.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

final class Io {
    private Io() {}

    static byte[] readAll(InputStream in, long limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[65536];
        for (int n; (n = in.read(buffer)) > 0; ) {
            if (out.size() + (long) n > limit) throw new IOException("Larger than " + limit / 1048576 + " MB");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    static byte[] read(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in, Integer.MAX_VALUE - 16);
        }
    }

    static String text(File f) throws IOException {
        return new String(read(f), StandardCharsets.UTF_8);
    }

    /** Writes beside the target and renames, so a crash leaves the old file or the new one. */
    static void write(File f, byte[] bytes) throws IOException {
        File dir = f.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("Cannot create " + dir);
        File part = new File(dir, f.getName() + ".part");
        try (FileOutputStream out = new FileOutputStream(part)) {
            out.write(bytes);
        }
        if (!part.renameTo(f)) throw new IOException("Cannot write " + f);
    }

    static void delete(File f) {
        File[] inside = f.listFiles();
        if (inside != null) for (File x : inside) delete(x);
        f.delete();
    }

    static String resource(String name) {
        try (InputStream in = Io.class.getResourceAsStream("/blood/" + name)) {
            return new String(readAll(in, 1 << 24), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Everything a stream has left. */
    static byte[] all(java.io.InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[16384];
        for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
        return out.toByteArray();
    }

    static <T> java.util.concurrent.CompletableFuture<T> failed(Throwable x) {
        java.util.concurrent.CompletableFuture<T> f = new java.util.concurrent.CompletableFuture<>();
        f.completeExceptionally(x);
        return f;
    }
}
