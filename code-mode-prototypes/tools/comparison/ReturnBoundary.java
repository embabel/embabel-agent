import com.embabel.agent.api.annotation.support.AgentMetadataReader;
import com.embabel.agent.api.codemode.Status;
import com.embabel.agent.codemode.prototype.sandbox.api.Draft;
import com.embabel.agent.codemode.prototype.sandbox.spi.*;
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider;
import com.embabel.agent.codemode.prototype.services.aop.Renewal;
import com.embabel.agent.codemode.prototype.services.api.*;
import com.embabel.agent.codemode.prototype.services.examples.JavaInvocationTest.*;
import com.embabel.agent.test.unit.FakeOperationContext;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;
import java.util.List;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

public class ReturnBoundary {
    static final class Capture implements SandboxProvider {
        final SandboxProvider delegate = new RhinoProvider();
        volatile String json;
        public Profile getProfile() { return delegate.getProfile(); }
        public AttemptHandle start(Attempt a, HostPort p) {
            var handle = delegate.start(a, p);
            return new AttemptHandle() {
                public AttemptEnd await() {
                    var end = handle.await();
                    if (end instanceof AttemptEnd.Returned r) json = r.getJson();
                    return end;
                }
                public void requestStop() { handle.requestStop(); }
                public void close() { handle.close(); }
            };
        }
    }
    public record Batch(List<Renewal> renewals) {}
    public record Display(int available) {
        public String getInfo() { return "host-only"; }
    }
    @RestController
    public static class Example {
        final Capture capture = new Capture();
        final FakeOperationContext context;
        Example() {
            var agent = (com.embabel.agent.core.Agent) new AgentMetadataReader().createAgentMetadata(new StockAgent());
            var provider = new ProgrammingEnvironment(new ServiceSandbox(capture),
                    ignored -> ServiceCatalog.of(new InventoryService()));
            context = FakeOperationContext.withCodeMode(agent, agent.getActions().getFirst(), provider);
        }
        @GetMapping("/stock")
        public StockReport stock() { return context.codeMode().createObject("Stock", StockReport.class); }
        @GetMapping("/renewal")
        public Renewal renewal() { return context.codeMode().createObject("Renewal", Renewal.class); }
        @GetMapping("/batch")
        public Batch batch() { return context.codeMode().createObject("Batch", Batch.class); }
        @GetMapping("/display")
        public Display display() { return context.codeMode().createObject("Display", Display.class); }
        // The test application chooses this error policy.
        @ExceptionHandler(CodeModeException.class)
        public ResponseEntity<Void> rejected(CodeModeException ex) {
            if (ex.getOutcome().getStatus() != Status.REJECTED) throw ex;
            return ResponseEntity.status(422).build();
        }
    }
    public static void main(String[] args) throws Exception {
        var controller = new Example();
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var mapper = new ObjectMapper();
        record Case(String name, String route, String json, String expected) {}
        String stock = "{\"available\":12}";
        String renewal = "{\"customerId\":\"C41\"}";
        String embedded = "{\"customerId\":\"C41|synthetic-note\"}";
        for (var c : List.of(
                new Case("Java", "/stock", stock, stock),
                new Case("Java-extra", "/stock", "{\"available\":12,\"debug\":\"synthetic\"}", null),
                new Case("Kotlin", "/renewal", renewal, renewal),
                new Case("Kotlin-extra", "/renewal", "{\"customerId\":\"C41\",\"debug\":\"synthetic\"}", null),
                new Case("nested-extra", "/batch", "{\"renewals\":[{\"customerId\":\"C41\",\"debug\":\"synthetic\"}]}", null),
                new Case("permitted-field", "/renewal", embedded, embedded),
                new Case("host-getter", "/display", stock, "{\"available\":12,\"info\":\"host-only\"}"))) {
            controller.capture.json = null;
            controller.context.expectResponse(new Draft("function main(input) { return " + c.json() + "; }"));
            var response = mvc.perform(get(c.route()).accept("application/json")).andReturn().getResponse();
            String body = response.getContentAsString();
            System.out.printf("RESULT %s worker=%s http=%s body=%s%n", c.name(), controller.capture.json, response.getStatus(), body);
            if (!mapper.readTree(c.json()).equals(mapper.readTree(controller.capture.json))) throw new AssertionError("capture");
            if (c.expected() == null) {
                if (response.getStatus() != 422 || !body.isEmpty()) throw new AssertionError(c.name());
            } else if (response.getStatus() != 200 || !mapper.readTree(c.expected()).equals(mapper.readTree(body))) {
                throw new AssertionError(c.name());
            }
        }
    }
}
