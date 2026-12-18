package org.example.codemode.javascript;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.SandboxPolicy;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

/** One untrusted JavaScript function over JSON data. Only a checked integer can leave the isolate. */
public final class JavaScriptIsolate {
    // Per-context limits alone leave parallel allocations unbounded.
    private static final Semaphore SLOT = new Semaphore(1);

    private JavaScriptIsolate() {}

    public static int evaluate(String source, String inputJson) {
        requireSize(source, 4096);
        requireSize(inputJson, 8192);
        if (!SLOT.tryAcquire()) {
            throw new RejectedExecutionException("Isolate busy");
        }
        try (Context context = builder().build()) {
            // Parse before the guest can replace built-ins. Data never becomes source text.
            Value input = context.eval("js", "text => JSON.parse(text)").execute(inputJson);
            Value function = context.eval("js", source);
            if (!function.canExecute()) {
                throw new IllegalArgumentException("Expected a function");
            }
            Value result = function.execute(input);
            if (!result.isNumber() || !result.fitsInInt()) {
                throw new IllegalArgumentException("Expected a signed 32-bit integer");
            }
            return result.asInt();
        } catch (PolyglotException failure) {
            // Never expose a guest-controlled exception, message or stack to the caller.
            if (failure.isResourceExhausted()) {
                throw new RejectedExecutionException("Guest resource limit exceeded");
            }
            throw new IllegalStateException("JavaScript evaluation failed");
        } finally {
            SLOT.release();
        }
    }

    private static void requireSize(String text, int bytes) {
        if (text == null || text.length() > bytes || text.isBlank()
                || !StandardCharsets.UTF_8.newEncoder().canEncode(text)
                || text.getBytes(StandardCharsets.UTF_8).length > bytes) {
            throw new IllegalArgumentException("Invalid or oversized source or input");
        }
    }

    static Context.Builder builder() {
        return Context.newBuilder("js")
                .sandbox(SandboxPolicy.UNTRUSTED)
                .spawnIsolate(true)
                .allowHostAccess(HostAccess.UNTRUSTED)
                .allowHostClassLookup(null)
                .allowIO(IOAccess.NONE)
                .in(InputStream.nullInputStream())
                .out(OutputStream.nullOutputStream())
                .err(OutputStream.nullOutputStream())
                .option("engine.IsolateMode", "internal")
                .option("engine.MaxIsolateMemory", "256MB")
                .option("sandbox.MaxHeapMemory", "32MB")
                .option("sandbox.MaxCPUTime", "2s")
                .option("sandbox.MaxStatements", "10000")
                .option("sandbox.MaxThreads", "1")
                .option("sandbox.MaxASTDepth", "64")
                .option("sandbox.MaxStackFrames", "64")
                .option("sandbox.MaxOutputStreamSize", "0B")
                .option("sandbox.MaxErrorStreamSize", "0B");
    }
}
