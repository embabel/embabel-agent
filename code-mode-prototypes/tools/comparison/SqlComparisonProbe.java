import com.embabel.agent.api.codemode.Status;
import com.embabel.agent.api.tool.Tool;
import com.embabel.agent.api.tool.ToolCallContext;
import com.embabel.agent.spi.loop.*;
import com.embabel.agent.spi.loop.support.DefaultToolLoop;
import com.embabel.chat.*;
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider;
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog;
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment;
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox;
import com.embabel.agent.codemode.prototype.services.scenarios.Filter;
import com.embabel.agent.codemode.prototype.services.scenarios.Report;
import com.embabel.agent.codemode.prototype.services.scenarios.SalesReports;
import com.embabel.agent.codemode.prototype.services.scenarios.Score;
import kotlin.Unit;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.kotlin.KotlinModule;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Compare dispatch and typed results for fixed queries. Neither path asks a model to choose the query. */
public class SqlComparisonProbe {
    public record Query(String statement, String region, int minimum) {}
    record Example(Filter input, List<Score> leaders, List<Score> totals) {}

    private static final JsonMapper JSON = JsonMapper.builder().addModule(new KotlinModule.Builder().build()).build();
    private final List<Query> observed = new CopyOnWriteArrayList<>();
    private final ServiceSandbox sandbox = new ServiceSandbox(new RhinoProvider());
    private final ServiceCatalog catalog;
    private final Tool tool;
    private final Tool directTool;

    SqlComparisonProbe() {
        var factory = new ProxyFactory(new SalesReports());
        factory.setProxyTargetClass(true);
        factory.addAdvice((MethodInterceptor) invocation -> {
            if (invocation.getMethod().getName().equals("sql")) {
                var args = invocation.getArguments();
                observed.add(new Query((String) args[0], (String) args[1], (Integer) args[2]));
            }
            return invocation.proceed();
        });
        var reports = (SalesReports) factory.getProxy();
        catalog = ServiceCatalog.of(reports);
        tool = queryTool(reports, false);
        directTool = queryTool(reports, true);
    }

    private Tool queryTool(SalesReports reports, boolean direct) {
        return Tool.create("sql", "Read a parameterized sales report", Tool.InputSchema.of(Query.class),
            Tool.Metadata.create(direct), args -> {
                var q = JSON.readValue(args, Query.class);
                return Tool.Result.text(JSON.writeValueAsString(reports.sql(q.statement(), q.region(), q.minimum())));
            });
    }

    static void check(boolean ok, Object detail) {
        if (!ok) throw new AssertionError(detail);
    }

    static String source(Path flows, String name, String expected) throws Exception {
        var bytes = Files.readAllBytes(flows.resolve("sql-" + name + ".js"));
        var actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        check(actual.equals(expected), name + " source changed");
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    <I> void compare(String name, String source, Class<I> type, I input, Filter binds, List<Score> expected) {
        var env = new ServiceEnvironment<>(catalog, type, Report.class);
        observed.clear();
        var outcome = sandbox.run(env, env.program(source), input);
        check(outcome.getStatus() == Status.ACCEPTED && outcome.getReceipts().size() == 1, outcome);
        check(observed.size() == 1, observed);
        var q = observed.getFirst();
        check(q.region().equals(binds.getRegion()) && q.minimum() == binds.getMinimum(), q);
        check(new Report(expected).equals(outcome.getValue()), outcome);

        // The control receives the captured SQL and values, without the JavaScript envelope.
        var direct = runTool(q);
        check(observed.equals(List.of(q, q)), observed);
        check(direct.equals(outcome.getValue()), direct);
        System.out.printf("RESULT sql-%s %s/%d calls=1+1 sameArgs=true sameReport=true %s%n",
            name, q.region(), q.minimum(), direct);
    }

    private Report runTool(Query q) {
        var result = tool.call(JSON.writeValueAsString(q));
        check(result instanceof Tool.Result.Text, result);
        var rows = JSON.readValue(((Tool.Result.Text) result).getContent(), Score[].class);
        return new Report(Arrays.asList(rows));
    }

    // Use the same independently authored SQL for both loop policies. The scripted second
    // response is a perfect copy, so this measures delivery, never the model's transcription.
    Report runLoop(Query query, boolean direct) {
        var turns = new java.util.concurrent.atomic.AtomicInteger();
        LlmMessageSender sender = (history, tools) -> {
            int turn = turns.incrementAndGet();
            if (turn == 1) {
                var call = new ToolCall("report", "sql", JSON.writeValueAsString(query));
                return new LlmMessageResponse(new AssistantMessageWithToolCalls(List.of(call)), "", null, List.of());
            }
            check(!direct && turn == 2, turn);
            var reply = (ToolResultMessage) history.getLast();
            return new LlmMessageResponse(new AssistantMessage(reply.getContent()), reply.getContent(), null, List.of());
        };
        var loop = new DefaultToolLoop(sender, JSON, ToolInjectionStrategy.Companion.getNONE(), 3, null,
            List.of(), List.of(), List.of(), ToolCallContext.EMPTY, new AutoCorrectionPolicy(), ExitOnEmptyPolicy.INSTANCE);
        var result = loop.execute(List.of(new UserMessage("Customers above regional average")),
            List.of(direct ? directTool : tool),
            text -> new Report(Arrays.asList(JSON.readValue(text, Score[].class))));
        check(turns.get() == (direct ? 1 : 2), turns);
        var replies = result.getConversationHistory().stream().filter(ToolResultMessage.class::isInstance).count();
        check(replies == 1, result);
        return result.getResult();
    }

    void compareDrafts(String js, String sql, Filter input, List<Score> expected) {
        var env = new ServiceEnvironment<>(catalog, Filter.class, Report.class);
        observed.clear();
        var directArgs = new Query(sql, input.getRegion(), input.getMinimum());
        var direct = runLoop(directArgs, true);
        var ordinary = runLoop(directArgs, false);
        check(direct.equals(ordinary), ordinary);
        check(observed.equals(List.of(directArgs, directArgs)), observed);
        check(new Report(expected).equals(direct), direct);
        var outcome = sandbox.run(env, env.program(js), input);
        check(outcome.getStatus() == Status.ACCEPTED && outcome.getReceipts().size() == 1, outcome);
        check(observed.size() == 3, observed);
        var generated = observed.getLast();
        check(generated.region().equals(input.getRegion()) && generated.minimum() == input.getMinimum(), generated);
        check(!generated.statement().equals(sql), generated);
        check(direct.equals(outcome.getValue()), outcome);
        System.out.printf("RESULT above-average %s/%d calls=1+1+1 scriptedTurns=direct:1,ordinary:2 distinctSQL=true sameReport=true %s%n",
            input.getRegion(), input.getMinimum(), direct);
    }

    public static void main(String[] args) throws Exception {
        var probe = new SqlComparisonProbe();
        var flows = Path.of(args[0]);
        var refunds = source(flows, "refunds", "ab23039096a9c97937f36f3402d1c74f8276611ee394f864ca55e7311a9eb039");
        var leaders = source(flows, "leaders", "ab9b8ad4c8970b20b230c7287227992b1d550bdd1843e9750bee08397f79530a");
        var totals = source(flows, "totals", "25cf7aa55aaec5cea7d2722afb2b9805c8118401004bdfb5d7d21f93118f3d60");
        probe.compare("refunds", refunds, Unit.class, Unit.INSTANCE, new Filter("west", 100),
            List.of(new Score("C17", 150), new Score("C39", 100)));
        var west = List.of(new Score("C17", 1000), new Score("C24", 1000));
        var east = List.of(new Score("C41", 1500));
        for (var e : List.of(
                new Example(new Filter("west", 600), west, List.of(west.get(0), west.get(1), new Score("C39", 600))),
                new Example(new Filter("west", 601), west, west),
                new Example(new Filter("east", 900), east, east),
                new Example(new Filter("west", 1001), List.of(), List.of()))) {
            probe.compare("leaders", leaders, Filter.class, e.input(), e.input(), e.leaders());
            probe.compare("totals", totals, Filter.class, e.input(), e.input(), e.totals());
        }
    }
}
