import com.embabel.agent.api.codemode.Assessment;
import com.embabel.agent.api.codemode.Status;
import com.embabel.agent.codemode.prototype.sandbox.api.Draft;
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider;
import com.embabel.agent.codemode.prototype.services.aop.*;
import com.embabel.agent.codemode.prototype.services.api.ServicePrograms;
import com.embabel.agent.codemode.prototype.services.environment.TestContexts;
import com.embabel.agent.codemode.prototype.services.spring.SpringServiceSandbox;
import org.slf4j.MDC;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.method.MethodToolCallback;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;
import java.util.function.Supplier;

public class ProxyComparison {
    static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    public static void main(String[] args) throws Exception {
        try (var app = new AnnotationConfigApplicationContext(PricingConfig.class)) {
            var service = app.getBean(SecuredPricing.class);
            var trace = app.getBean(CallTrace.class);
            var jdbc = app.getBean(JdbcTemplate.class);
            var manager = app.getBean(JdbcTransactionManager.class);
            check(AopUtils.isCglibProxy(service), "Expected a proxied receiver");
            var definition = ToolDefinition.builder().name("applyDiscount")
                    .description("Apply one renewal discount")
                    .inputSchema("""
                        {"type":"object","properties":{"customerId":{"type":"string"}},"required":["customerId"]}
                        """).build();
            var callback = MethodToolCallback.builder().toolDefinition(definition)
                    .toolMethod(SecuredPricing.class.getMethod("applyDiscount", String.class))
                    .toolObject(service).build();
            var options = ToolCallingChatOptions.builder().toolCallbacks(callback).build();
            var tools = DefaultToolCallingManager.builder().build();
            var prompt = new Prompt("Apply the discount to C41", options);
            var call = new AssistantMessage.ToolCall("call1","function","applyDiscount","{\"customerId\":\"C41\"}");
            var response = new ChatResponse(List.of(new Generation(
                    AssistantMessage.builder().content("").toolCalls(List.of(call)).build())));
            Supplier<String> spring = () -> {
                var history = tools.executeToolCalls(prompt, response).conversationHistory();
                return ((ToolResponseMessage) history.getLast()).getResponses().getFirst().responseData();
            };
            Supplier<String> codeMode = () -> {
                var context = TestContexts.registered();
                context.expectResponse(new Draft("function main(input){ return securedPricing.applyDiscount('C41'); }"));
                var outcome = ServicePrograms.using(context, new SpringServiceSandbox(new RhinoProvider(), manager))
                        .withServices(service)
                        .allowWrite("securedPricing.applyDiscount", a -> a.path("customerId").asString().equals("C41"))
                        .run("Apply the discount to C41", Integer.class,
                                (cents, calls) -> new Assessment.Supported<>(cents));
                return outcome.getStatus() == Status.ACCEPTED ? outcome.getValue().toString() : outcome.getStatus().name();
            };
            record Entry(String name, Supplier<String> call) {}
            for (var entry : List.of(new Entry("Direct", () -> String.valueOf(service.applyDiscount("C41"))),
                                     new Entry("SpringAI", spring), new Entry("CodeMode", codeMode))) {
                for (var scenario : List.of("permitted", "denied", "rollback")) {
                    trace.getEvents().clear();
                    jdbc.update("delete from discount");
                    var caller = Thread.currentThread();
                    var identity = UsernamePasswordAuthenticationToken.authenticated("alex", null,
                            List.of(new SimpleGrantedAuthority(scenario.equals("denied") ? "renewal:view" : "renewal:apply")));
                    SecurityContextHolder.getContext().setAuthentication(identity);
                    MDC.put("testTenant", "blue");
                    Object[] resource = new Object[1];
                    String result;
                    try {
                        if (scenario.equals("rollback")) {
                            var outer = new TransactionTemplate(manager);
                            outer.setName("host");
                            result = outer.execute(tx -> {
                                resource[0] = TransactionSynchronizationManager.getResource(jdbc.getDataSource());
                                var value = entry.call().get();
                                check(jdbc.queryForObject("select count(*) from discount", Integer.class) == 1, "no insert");
                                tx.setRollbackOnly();
                                return value;
                            });
                        } else result = entry.call().get();
                    } catch (RuntimeException failure) {
                        if (!scenario.equals("denied")) throw failure;
                        result = failure.getClass().getSimpleName();
                    } finally {
                        SecurityContextHolder.clearContext();
                        MDC.clear();
                    }
                    var events = trace.getEvents();
                    var phases = events.stream().map(CallTrace.Event::getPhase).toList();
                    var rows = jdbc.queryForObject("select count(*) from discount", Integer.class);
                    String observed = entry.name()+" "+scenario+" result="+result+" phases="+phases+" finalRows="+rows;
                    check(!events.isEmpty() && events.getFirst().getProxy() == service, observed);
                    check(events.stream().allMatch(e -> e.getThread() == caller && e.getAuthentication() == identity
                            && "blue".equals(e.getTenant())), observed);
                    if (scenario.equals("denied")) {
                        check(!phases.contains("body") && rows == 0 && events.stream().anyMatch(e ->
                                e.getError() instanceof AccessDeniedException), observed);
                    } else {
                        var body = events.stream().filter(e -> e.getPhase().equals("body")).findFirst().orElseThrow();
                        check("1000".equals(result) && body.getResource() != null && body.getTransaction() != null, observed);
                        if (scenario.equals("rollback")) {
                            check(body.getResource() == resource[0] && rows == 0 && phases.contains("rollback"), observed);
                        } else check(rows == 1 && phases.contains("commit"), observed);
                    }
                    System.out.println("RESULT "+observed);
                }
            }
        }
    }
}
