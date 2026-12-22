package com.embabel.agent.codemode.prototype.services.examples;

import com.embabel.agent.api.annotation.CodeModeParam;
import com.embabel.agent.api.annotation.CodeModeRead;
import com.embabel.agent.api.annotation.CodeModeService;
import com.embabel.agent.api.codemode.Status;
import com.embabel.agent.codemode.prototype.sandbox.api.Draft;
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider;
import com.embabel.agent.codemode.prototype.services.api.*;
import com.embabel.agent.codemode.prototype.services.languages.ParsedJavaScript;
import com.embabel.agent.codemode.prototype.services.languages.ReportPolicy;
import com.embabel.agent.test.unit.FakeOperationContext;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class JavaServiceTest {
    public record Request(String term) {}
    public record Match(String name, int metres) {}
    public record Selection(List<Match> places) {}

    @CodeModeService(name = "places", description = "Search nearby places")
    public interface Directory {
        @CodeModeRead(description = "Matches in walking order", maxCalls = 1)
        List<Match> search(@CodeModeParam(name = "term", description = "Requested category") String term);
    }

    @Test
    void nullAssessmentDoesNotApproveTheResult() {
        var context = FakeOperationContext.create();
        context.expectResponse(new Draft("function main(input) { return 42; }"));
        var outcome = ServicePrograms.using(context, new ServiceSandbox(new RhinoProvider()))
                .run("Check stock", Integer.class, (candidate, calls) -> null);
        assertEquals(Status.FAILED, outcome.getStatus());
        assertNull(outcome.getValue());
    }

    @Test
    void inspectAndRepairFromJava() {
        Directory directory = term -> List.of();
        var env = new ServiceEnvironment<>(ServiceCatalog.of(new ProxyFactory(directory).getProxy()), Request.class, Selection.class)
                .withLanguage(ParsedJavaScript.INSTANCE);
        LanguageServices services = env.getLanguageServices();
        assertEquals("places.search(term)", services.complete("places.s").getFirst().getCall());
        assertInstanceOf(SourceCheck.Rejected.class, services.check("function main("));

        var context = FakeOperationContext.create();
        context.expectResponse(new Draft("function main("));
        String fixed = "function main(input) { return {places: places.search(input.term)}; }";
        context.expectResponse(new Draft(fixed));
        var program = new ServicePrograms(context).write(env, "Find places", new DraftChecks(1));
        assertEquals(fixed, program.getSource());
        assertEquals(2, context.getLlmInvocations().size());
    }

    @Test
    void aJavaClientCanChooseRulesOrAReusablePolicy() {
        var rules = new CodeModePipeline()
                .preprocess(String::strip)
                .requireTask("Empty request", task -> !task.isBlank())
                .sanitize(Selection.class, JavaServiceTest::limitToOne)
                .validate(Selection.class, "No matches", result -> !result.places().isEmpty());
        var policy = new ReportPolicy<Selection>(Selection.class) {
            @Override public String prepare(String task) { return task.strip(); }
            @Override public boolean acceptsTask(String task) { return !task.isBlank(); }
            @Override public Selection sanitize(Selection value) { return limitToOne(value); }
            @Override public boolean valid(Selection value) { return !value.places().isEmpty(); }
        };
        for (var pipeline : List.of(rules, policy.asPipeline())) {
            var context = FakeOperationContext.create();
            context.expectResponse(new Draft("""
                function main(input) {
                    return {places: [{name: 'First', metres: 50}, {name: 'Second', metres: 70}]};
                }
                """));
            var result = ServicePrograms.using(context, new ServiceSandbox(new RhinoProvider()),
                            new DraftChecks(), pipeline)
                    .withLanguage(ParsedJavaScript.INSTANCE)
                    .createObject("  Find a place  ", Selection.class);
            assertEquals(new Selection(List.of(new Match("First", 50))), result);
            assertTrue(context.getLlmInvocations().getFirst().getPrompt().contains("Task: Find a place"));
        }
    }

    private static Selection limitToOne(Selection result) {
        return new Selection(result.places().stream().limit(1).toList());
    }

    @Test
    void aDraftAndAnApplicationScriptShareTheSamePublicView() {
        Directory directory = term -> List.of(new Match(term + " house", 250));
        var proxy = (Directory) new ProxyFactory(directory).getProxy();
        var env = new ServiceEnvironment<>(ServiceCatalog.of(proxy), Request.class, Selection.class);
        var context = FakeOperationContext.create();
        var body = "function main(input) { return {places: places.search(input.term)}; }";
        context.expectResponse(new Draft(body));
        var generated = new ServicePrograms(context).write(env, "Find the nearest places.");
        var sandbox = new ServiceSandbox(new RhinoProvider());
        var outcome = sandbox.run(env, generated, new Request("tea"));
        assertEquals(Status.ACCEPTED, outcome.getStatus(), outcome.getGaps().toString());
        assertEquals(new Selection(List.of(new Match("tea house", 250))), outcome.getValue());
        var supplied = env.program(body);
        assertEquals(generated.getDigest(), supplied.getDigest());
        assertEquals(new Selection(List.of(new Match("coffee house", 250))),
                sandbox.run(env, supplied, new Request("coffee")).getValue());
        assertEquals(1, context.getLlmInvocations().size());
        var prompt = context.getLlmInvocations().getFirst().getPrompt();
        assertTrue(prompt.contains("Search nearby places"));
        assertTrue(prompt.contains("Matches in walking order"));
        assertTrue(prompt.contains("term: Requested category"));
    }
}
