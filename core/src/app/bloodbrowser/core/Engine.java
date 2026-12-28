package app.bloodbrowser.core;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Starts the engine's process. */
public final class Engine {
    private Engine() {}

    /**
     * The engine takes its protocol on descriptors 3 and 4. Java can only wire up 0 and 1, so a
     * shell moves them before it becomes the engine.
     */
    public static Process pipe(File dir, String program, List<String> args, Map<String, String> env, File log) throws IOException {
        return start(dir, "exec \"$0\" \"$@\" 3<&0 4>&1 </dev/null >/dev/null", program, args, env, log);
    }

    /** Runs a server of the engine; its standard input closes with this process. */
    public static Process server(File dir, String program, List<String> args, Map<String, String> env, File log) throws IOException {
        return start(dir, "exec \"$0\" \"$@\"", program, args, env, log);
    }

    /** Runs one command of the engine to its end and gives what it printed. */
    static String run(File dir, String program, List<String> args, Map<String, String> env, File log) throws IOException {
        Process p = start(dir, "exec \"$0\" \"$@\" </dev/null", program, args, env, log);
        try (java.io.InputStream in = p.getInputStream()) {
            String text = new String(Io.all(in), java.nio.charset.StandardCharsets.UTF_8);
            if (p.waitFor() != 0) throw new IOException("The engine couldn't do that");
            return text;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            p.destroy();
        }
    }

    private static Process start(File dir, String script, String program, List<String> args, Map<String, String> env, File log) throws IOException {
        List<String> command = new ArrayList<>(List.of("sh", "-c", script, program));
        command.addAll(args);
        ProcessBuilder b = new ProcessBuilder(command).directory(dir).redirectError(log);
        b.environment().putAll(env);
        return b.start();
    }
}
