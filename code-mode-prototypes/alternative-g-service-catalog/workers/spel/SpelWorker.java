import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.springframework.expression.spel.SpelCompilerMode;
import org.springframework.expression.spel.SpelEvaluationException;
import org.springframework.expression.spel.SpelParseException;
import org.springframework.expression.spel.SpelParserConfiguration;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** One expression in one disposable worker. Only the host owns the service receivers. */
public final class SpelWorker {
    private static final int MAX_FRAME = 262144;
    private static final int MAX_CALLS = 64;
    private final DataInputStream input = new DataInputStream(System.in);
    private final DataOutputStream output = new DataOutputStream(System.out);
    private final JsonMapper json = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private int calls;
    private int locals;

    public static void main(String[] args) throws Exception {
        if (args.length > 1 || args.length == 1 && !args[0].equals("--locals")) {
            throw new IllegalArgumentException("Usage: SpelWorker [--locals]");
        }
        new SpelWorker().run(args.length == 1);
    }

    private void run(boolean enableLocals) throws Exception {
        JsonNode start = receive();
        JsonNode timeout = start.path("timeoutMs");
        if (!"start".equals(start.path("type").asString("")) || !start.path("run").isString()
                || !start.path("source").isString() || !start.has("input")
                || !timeout.isIntegralNumber() || !timeout.canConvertToInt() || timeout.asInt() < 1) {
            throw new IOException("Invalid start");
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout.asInt());
        String source = start.get("source").asString();
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(source.getBytes(StandardCharsets.UTF_8)));
        send(Map.of("type", "ready", "run", start.get("run"), "sha256", hash,
                "worker", System.getenv().getOrDefault("HOSTNAME", "local"),
                "platform", System.getProperty("os.name").toLowerCase(Locale.ROOT),
                "arch", System.getProperty("os.arch"),
                "runtime", "SpEL " + SpelExpressionParser.class.getPackage().getImplementationVersion()
                        + (enableLocals ? " +locals" : "")));

        // A blocking read or evaluator must not keep the worker alive after the client's deadline.
        Thread.ofPlatform().daemon().start(() -> {
            while (deadline - System.nanoTime() > 0) {
                java.util.concurrent.locks.LockSupport.parkNanos(deadline - System.nanoTime());
            }
            Runtime.getRuntime().halt(124);
        });
        try {
            var config = new SpelParserConfiguration(SpelCompilerMode.OFF, null, false, false, 0, 10000, 10000);
            var expression = new SpelExpressionParser(config).parseExpression(source);
            Object value = expression.getValue(context(enableLocals));
            if (!(value instanceof Collection<?> ids) || !ids.stream().allMatch(String.class::isInstance)) {
                send(Map.of("type", "failed", "code", "EXPECTED_STRING_COLLECTION"));
                return;
            }
            send(Map.of("type", "result", "calls", calls, "value", Map.of("customerIds", ids)));
        } catch (SpelParseException ex) {
            send(Map.of("type", "failed", "code", ex.getMessageCode().name(), "position", ex.getPosition()));
        } catch (SpelEvaluationException ex) {
            send(Map.of("type", "failed", "code", ex.getMessageCode().name(), "position", ex.getPosition()));
        } catch (RuntimeException ex) {
            // Guest source, input values and nested provider exception messages stay out of diagnostics.
            send(Map.of("type", "failed", "code", "EVALUATION_FAILED"));
        }
    }

    private SimpleEvaluationContext context(boolean enableLocals) throws ReflectiveOperationException {
        var context = SimpleEvaluationContext.forReadOnlyDataBinding().withAssignmentDisabled().build();
        bind(context, "renewing", List.class);
        bind(context, "completed", int.class, String.class);
        bind(context, "eligible", boolean.class, int.class);
        bind(context, "sort", List.class, List.class);
        bind(context, "size", int.class, List.class);
        bind(context, "floor", int.class, Number.class);
        if (enableLocals) {
            var type = MethodType.methodType(Object.class, SimpleEvaluationContext.class, String.class, Object.class);
            context.setVariable("bind", MethodHandles.lookup().findVirtual(SpelWorker.class, "bindLocal", type)
                    .bindTo(this).bindTo(context));
        }
        return context;
    }

    /** Only this worker can install named values. SpEL assignment stays disabled. */
    private Object bindLocal(SimpleEvaluationContext context, String name, Object value) {
        if (locals >= 16 || name == null || !name.matches("[A-Za-z][A-Za-z0-9_]{0,31}")
                || name.equals("this") || name.equals("root") || context.lookupVariable(name) != null
                || value == null || value instanceof java.lang.invoke.MethodHandle || value instanceof java.lang.reflect.Method) {
            throw new IllegalArgumentException("Invalid local binding");
        }
        context.setVariable(name, value);
        locals++;
        return value;
    }

    private void bind(SimpleEvaluationContext context, String name, Class<?> result, Class<?>... parameters)
            throws ReflectiveOperationException {
        var type = MethodType.methodType(result, parameters);
        context.setVariable(name, MethodHandles.lookup().findVirtual(SpelWorker.class, name, type).bindTo(this));
    }

    private List<String> renewing() throws IOException {
        JsonNode ids = call("customerService.renewing", Map.of());
        if (!ids.isArray()) throw new IOException("Expected IDs");
        var values = new ArrayList<String>();
        for (JsonNode id : ids) {
            if (!id.isString()) throw new IOException("Expected ID");
            values.add(id.asString());
        }
        return List.copyOf(values);
    }

    private int completed(String id) throws IOException {
        JsonNode count = call("orderService.completed", Map.of("customerId", id));
        if (!count.isIntegralNumber() || !count.canConvertToInt()) throw new IOException("Expected count");
        return count.asInt();
    }

    private boolean eligible(int count) throws IOException {
        JsonNode allowed = call("pricingService.eligible", Map.of("completedOrders", count));
        if (!allowed.isBoolean()) throw new IOException("Expected eligibility");
        return allowed.asBoolean();
    }

    private List<Number> sort(List<Number> values) {
        return values.stream().sorted(Comparator.comparingDouble(Number::doubleValue)).toList();
    }

    private int size(List<?> values) {
        return values.size();
    }

    private int floor(Number value) {
        return (int) Math.floor(value.doubleValue());
    }

    private JsonNode call(String operation, Map<String, ?> args) throws IOException {
        if (++calls > MAX_CALLS) throw new IOException("Call budget exceeded");
        send(Map.of("type", "call", "seq", calls, "operation", operation, "args", args));
        JsonNode frame = receive();
        JsonNode reply = frame.path("reply");
        JsonNode seq = frame.path("seq");
        if (!"reply".equals(frame.path("type").asString("")) || !seq.isIntegralNumber()
                || !seq.canConvertToInt() || seq.asInt() != calls
                || !"ok".equals(reply.path("kind").asString("")) || !reply.has("value")) {
            throw new IOException("Invalid or refused reply");
        }
        return reply.get("value");
    }

    private JsonNode receive() throws IOException {
        int size = input.readInt();
        if (size < 1 || size > MAX_FRAME) throw new IOException("Invalid frame size");
        byte[] bytes = new byte[size];
        input.readFully(bytes);
        JsonNode data = json.readTree(bytes);
        if (!data.isObject()) throw new IOException("Invalid frame");
        return data;
    }

    private void send(Map<String, ?> frame) throws IOException {
        byte[] bytes = json.writeValueAsBytes(frame);
        if (bytes.length > MAX_FRAME) throw new IOException("Frame too large");
        output.writeInt(bytes.length);
        output.write(bytes);
        output.flush();
    }
}
