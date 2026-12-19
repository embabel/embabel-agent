import com.embabel.agent.api.annotation.support.AgentMetadataReader;
import com.embabel.agent.api.common.OperationContext;
import com.embabel.agent.codemode.prototype.sandbox.api.Draft;
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider;
import com.embabel.agent.codemode.prototype.services.api.ProgrammingEnvironment;
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog;
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox;
import com.embabel.agent.codemode.prototype.services.languages.RenewalReview;
import com.embabel.agent.codemode.prototype.services.live.*;
import com.embabel.agent.codemode.prototype.services.writes.DiscountStore;
import com.embabel.agent.core.Agent;
import com.embabel.agent.core.ProcessOptions;
import com.embabel.agent.domain.io.UserInput;
import com.embabel.agent.test.integration.IntegrationTestUtils;
import com.embabel.agent.test.integration.ScriptedLlmOperations;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.embabel.agent.api.tool.Tool;
import com.embabel.agent.api.tool.ToolCallContext;
import com.embabel.agent.api.tool.config.ToolLoopConfiguration.ParallelModeProperties;
import com.embabel.agent.spi.loop.*;
import com.embabel.agent.spi.loop.support.DefaultToolLoop;
import com.embabel.agent.spi.loop.support.ParallelToolLoop;
import com.embabel.agent.spi.support.ExecutorAsyncer;
import com.embabel.chat.*;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.kotlin.KotlinModule;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** Replay the three archived JavaScript programs through one registered Kotlin Action. */
public class RenewalComparisonProbe {
    record Case(String name, String digest, List<String> ids) {}

    static void check(boolean condition, Object detail) {
        if (!condition) throw new AssertionError(detail);
    }

    static Object proxy(String name, Object target, List<String> observed) {
        var factory = new ProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAdvice((MethodInterceptor) invocation -> {
            if (invocation.getMethod().getDeclaringClass() == target.getClass()) {
                observed.add(name + "." + invocation.getMethod().getName());
            }
            return invocation.proceed();
        });
        return factory.getProxy();
    }

    public static void main(String[] args) throws Exception {
        var cases = List.of(
            new Case("eligible", "0eebc01b292f35650643d3dde24c0c4f18be4a8cd8a1ce206ba7f0e7556f8793", List.of("C41", "C73")),
            new Case("top", "6e2c2dcf6133c03dfc7183e3c484366650987f372a525bf3662398ba0a64a29a", List.of("C73")),
            new Case("median", "e711c011900f620ff30e746297e010fd9dd801c83679d6c3f25179d4c18326eb", List.of("C25"))
        );
        var calls = new CopyOnWriteArrayList<String>();
        var author = new ScriptedLlmOperations();
        try (var spring = new AnnotationConfigApplicationContext()) {
            var orders = new OrderService();
            var pricing = new PricingService(orders, new DiscountStore(Path.of(".").toAbsolutePath()));
            var factory = spring.getBeanFactory();
            factory.registerSingleton("customerService", proxy("customerService", new CustomerService(), calls));
            factory.registerSingleton("orderService", proxy("orderService", orders, calls));
            factory.registerSingleton("pricingService", proxy("pricingService", pricing, calls));
            var environment = new ProgrammingEnvironment(new ServiceSandbox(new RhinoProvider()),
                ignored -> ServiceCatalog.of(spring.getBean(CustomerService.class), spring.getBean(OrderService.class),
                                              spring.getBean(PricingService.class)));
            factory.registerSingleton("environment", environment);
            spring.register(RenewalReview.class);
            spring.refresh();

            var bean = spring.getBean(RenewalReview.class);
            var agent = (Agent) new AgentMetadataReader().createAgentMetadata(bean);
            var action = agent.getActions().getFirst();
            var method = RenewalReview.class.getMethod("review", UserInput.class, OperationContext.class);
            check(agent.getActions().size() == 1 && method.getReturnType() == RenewalReport.class, method);
            var platform = IntegrationTestUtils.dummyAgentPlatformWithContext(author, spring);
            var baseline = tools(spring);
            int i = 0;
            String previousContract = null;
            for (var sample : cases) {
                var folder = Path.of(args[0]).resolve(sample.name());
                var source = Files.readAllBytes(folder.resolve("program.js"));
                var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
                check(digest.equals(sample.digest()), "Unrecognized program " + digest);
                var trace = Files.readAllLines(folder.resolve("trace.txt"));
                var task = trace.stream().filter(s -> s.startsWith("Task: ")).findFirst().orElseThrow().substring(6);
                check(trace.contains("Draft SHA-256: " + digest), sample);
                calls.clear();
                author.returnObject(new Draft(new String(source, java.nio.charset.StandardCharsets.UTF_8)));
                var process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT, Map.of("request", new UserInput(task)));
                var report = process.run().resultOfType(RenewalReport.class);
                check(report != null && report.getClass() == RenewalReport.class && report.getCustomerIds().equals(sample.ids()), report);
                check(process.getHistory().size() == 1 && process.getHistory().getFirst().getActionName().equals(action.getName()), process.getHistory());
                check(process.getAgent().getActions().getFirst() == action && spring.getBean(RenewalReview.class) == bean, "Registration changed");
                check(author.getPromptsReceived().size() == ++i, "Unexpected number of author requests");
                var prompt = author.getPromptsReceived().getLast();
                var contract = prompt.replace(task, "<request>");
                if (previousContract != null) check(previousContract.equals(contract), prompt);
                previousContract = contract;
                // Keep the original author prompts intact. Only the JavaScript naming hint is new.
                var original = Files.readString(folder.resolve("prompt.txt")).strip();
                var guidance = "Do not declare local variables named customerService, orderService, pricingService. "
                    + "Use different names for the replies.";
                check(prompt.strip().equals(original.replace("\nTask: ", "\n" + guidance + "\nTask: ")), prompt);
                for (var expected : List.of(task, "customerService.renewing", "orderService.completed", "pricingService.eligible", "{customerIds: string[]}"))
                    check(prompt.contains(expected), prompt);
                for (var hidden : List.of("applyDiscount", "internalNotes", "C41", "C25", "C73"))
                    check(!prompt.contains(hidden), prompt);
                check(!calls.isEmpty() && trace.contains("Spring advice: " + String.join(", ", calls)), calls);
                System.out.println("RESULT CodeMode " + sample.name() + " scriptedDrafts=1" + " action=" + action.getName()
                    + " report=" + report + " callbacks=" + calls.size() + " advice=" + calls);
                for (var parallel : List.of(false, true)) {
                    calls.clear();
                    toolRun(sample, task, baseline, calls, parallel, report);
                }
            }
        }
    }

    static final JsonMapper JSON = JsonMapper.builder().addModule(new KotlinModule.Builder().build()).build();
    public record Customer(String customerId) {}
    public record Count(int completedOrders) {}

    static List<Tool> tools(AnnotationConfigApplicationContext spring) {
        var customers = spring.getBean(CustomerService.class);
        var orders = spring.getBean(OrderService.class);
        var prices = spring.getBean(PricingService.class);
        return List.of(
            Tool.create("renewing", "All customer IDs up for renewal, in report order",
                args -> Tool.Result.text(JSON.writeValueAsString(customers.renewing()))),
            Tool.create("completed", "Number of completed orders for this customer", Tool.InputSchema.of(Customer.class),
                args -> Tool.Result.text(JSON.writeValueAsString(orders.completed(JSON.readValue(args, Customer.class).customerId())))),
            Tool.create("eligible", "Whether this completed order count qualifies for a renewal discount", Tool.InputSchema.of(Count.class),
                args -> Tool.Result.text(JSON.writeValueAsString(prices.eligible(JSON.readValue(args, Count.class).completedOrders()))))
        );
    }

    // This replaces only the model. The tool loop executes real calls and returns their results.
    // A fixed plan for each request makes batching and dependency costs visible. No LLM is measured.
    static final class Script implements LlmMessageSender {
        final String plan;
        final List<Integer> batches = new ArrayList<>();
        int rounds;
        Script(String plan) { this.plan = plan; }

        LlmMessageResponse batch(List<ToolCall> calls) {
            batches.add(calls.size());
            return new LlmMessageResponse(new AssistantMessageWithToolCalls(calls), "", null, List.of());
        }

        LlmMessageResponse answer(List<String> ids) {
            var text = JSON.writeValueAsString(new RenewalReport(ids));
            return new LlmMessageResponse(new AssistantMessage(text), text, null, List.of());
        }

        public LlmMessageResponse call(List<? extends Message> history, List<? extends Tool> tools) {
            rounds++;
            var replies = new LinkedHashMap<String, String>();
            for (var message : history) {
                if (message instanceof ToolResultMessage result)
                    check(replies.put(result.getToolCallId(), result.getContent()) == null, result);
            }
            if (rounds == 1) return batch(List.of(new ToolCall("ids", "renewing", "{}")));
            var ids = Arrays.asList(JSON.readValue(replies.get("ids"), String[].class));
            if (rounds == 2) return batch(ids.stream().map(id ->
                new ToolCall("orders-" + id, "completed", JSON.writeValueAsString(new Customer(id)))).toList());
            var counts = ids.stream().map(id -> Integer.valueOf(replies.get("orders-" + id))).toList();
            if (plan.equals("median")) {
                var sorted = counts.stream().sorted().toList();
                var n = sorted.size();
                double middle = (sorted.get((n-1)/2) + sorted.get(n/2)) / 2.0;
                return answer(IntStream.range(0, n).filter(i -> counts.get(i) < middle).mapToObj(ids::get).toList());
            }
            var indices = IntStream.range(0, ids.size()).boxed().toList();
            // Ask about the best candidate first. If denied eligibility, continue in descending order.
            if (plan.equals("top")) indices = indices.stream().sorted(Comparator.comparing(counts::get).reversed()).toList();
            var pending = new ArrayList<ToolCall>();
            var accepted = new ArrayList<String>();
            for (int i : indices) {
                var key = "price-" + ids.get(i);
                if (!replies.containsKey(key)) {
                    pending.add(new ToolCall(key, "eligible", JSON.writeValueAsString(new Count(counts.get(i)))));
                    if (plan.equals("top")) break;
                } else if (JSON.readValue(replies.get(key), Boolean.class)) {
                    accepted.add(ids.get(i));
                    if (plan.equals("top")) break;
                }
            }
            return pending.isEmpty() ? answer(accepted) : batch(pending);
        }
    }

    static void toolRun(Case sample, String task, List<Tool> tools, List<String> calls, boolean parallel, RenewalReport reference) {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var script = new Script(sample.name());
            var injection = ToolInjectionStrategy.Companion.getNONE();
            var policy = new AutoCorrectionPolicy();
            var empty = ExitOnEmptyPolicy.INSTANCE;
            var loop = parallel
                ? new ParallelToolLoop(script, JSON, injection, 20, null, List.of(), List.of(), List.of(),
                    new ExecutorAsyncer(executor), new ParallelModeProperties(), ToolCallContext.EMPTY, policy, empty)
                : new DefaultToolLoop(script, JSON, injection, 20, null, List.of(), List.of(), List.of(),
                    ToolCallContext.EMPTY, policy, empty);
            var result = loop.execute(List.of(new UserMessage(task)), tools, text -> JSON.readValue(text, RenewalReport.class));
            var report = result.getResult();
            check(reference.equals(report) && report.getCustomerIds().equals(sample.ids()), report);
            var expected = switch (sample.name()) {
                case "eligible" -> List.of(1, 3, 3);
                case "top" -> List.of(1, 3, 1);
                case "median" -> List.of(1, 3);
                default -> throw new AssertionError(sample.name());
            };
            check(script.batches.equals(expected) && script.rounds == expected.size() + 1, script.batches);
            check(result.getTotalIterations() == script.rounds, result);
            check(calls.size() == expected.stream().mapToInt(i -> i).sum(), calls);
            check(calls.getFirst().equals("customerService.renewing"), calls);
            check(calls.subList(1, 4).stream().allMatch("orderService.completed"::equals), calls);
            check(calls.subList(4, calls.size()).stream().allMatch("pricingService.eligible"::equals), calls);
            var data = result.getConversationHistory().stream().filter(ToolResultMessage.class::isInstance)
                .map(ToolResultMessage.class::cast).map(t -> t.getToolCallId() + "=" + t.getContent()).toList();
            var expectedData = new ArrayList<>(List.of("ids=[\"C41\",\"C25\",\"C73\"]", "orders-C41=4", "orders-C25=1", "orders-C73=6"));
            if (sample.name().equals("eligible")) expectedData.addAll(List.of("price-C41=true", "price-C25=false"));
            if (!sample.name().equals("median")) expectedData.add("price-C73=true");
            check(data.equals(expectedData), data);
            System.out.println("RESULT " + loop.getClass().getSimpleName() + " " + sample.name()
                + " scriptedRounds=" + script.rounds + " batches=" + script.batches + " report=" + report
                + " callbacks=" + calls.size() + " data=" + data);
        }
    }
}
