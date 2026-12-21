package org.example.codemode.javascript;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.proxy.ProxyExecutable;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;

/** Child process for one service-js/1 attempt. The application owns every authorization decision. */
public final class ServiceWorker {
    private ServiceWorker() {}

    // Capture the codecs before evaluating user code. Only the closure receives the transport.
    private static final String INVOKE = """
            (input, exchange) => {
              const {parse, stringify} = JSON;
              const data = parse(input);
              let active = false;
              const host = Object.freeze({
                call(operation, args) {
                  if (!active || typeof operation !== 'string' || !operation.length || operation.length > 256)
                    throw new TypeError();
                  const json = stringify(args);
                  if (typeof json !== 'string' || json.length > 65534) throw new TypeError();
                  return parse(exchange(operation, json));
                }
              });
              return main => {
                let result;
                active = true;
                try { result = main(data, host); }
                finally { active = false; }
                if (result != null && typeof result.then === 'function') throw new TypeError();
                if (result === undefined) return 'null';
                const json = stringify(result);
                if (typeof json !== 'string' || json.length > 65534) throw new TypeError();
                return json;
              };
            }
            """;

    public static void main(String[] args) throws IOException {
        var in = new DataInputStream(System.in);
        var out = new DataOutputStream(System.out);
        String source = in.readUTF();
        String input = in.readUTF();
        ProxyExecutable exchange = values -> {
            try {
                // writeUTF bounds each frame in modified UTF-8 before writing it.
                out.writeUTF("C" + values[1].asString());
                out.writeUTF(values[0].asString());
                out.flush();
                return in.readUTF();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        };

        String frame;
        try (Context context = JavaScriptIsolate.builder().option("js.load", "false").build()) {
            var invoke = context.eval("js", INVOKE).execute(input, exchange);
            var main = context.eval("js", source + "\n;main");
            frame = "R" + invoke.execute(main).asString();
        } catch (PolyglotException failure) {
            frame = failure.isResourceExhausted() ? "EGuest resource limit exceeded" : "EJavaScript evaluation failed";
        } catch (RuntimeException failure) {
            frame = "EWorker unavailable";
        }
        try {
            out.writeUTF(frame);
        } catch (java.io.UTFDataFormatException oversized) {
            out.writeUTF("EMessage exceeds frame limit");
        }
        out.flush();
    }
}
