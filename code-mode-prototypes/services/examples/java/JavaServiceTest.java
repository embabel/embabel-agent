package com.embabel.agent.codemode.prototype.services.examples;

import com.embabel.agent.api.annotation.CodeModeParam;
import com.embabel.agent.api.annotation.CodeModeRead;
import com.embabel.agent.api.annotation.CodeModeService;
import com.embabel.agent.api.codemode.Status;
import com.embabel.agent.codemode.prototype.sandbox.api.Draft;
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider;
import com.embabel.agent.codemode.prototype.services.api.*;
import com.embabel.agent.codemode.prototype.services.languages.ParsedJavaScript;
import com.embabel.agent.codemode.prototype.services.spi.NativeLanguageServer;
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
    void inspectAndRepairFromJava() {
        Directory directory = term -> List.of();
        var env = new ServiceEnvironment<>(ServiceCatalog.of(new ProxyFactory(directory).getProxy()), Request.class, Selection.class);
        var server = new NativeLanguageServer(ParsedJavaScript.INSTANCE);
        LanguageServices services = env.languageServices(server);
        assertEquals("places.search(term)", services.complete("places.s").getFirst().getCall());
        assertInstanceOf(Preparation.Invalid.class, services.prepare("function main("));

        var context = FakeOperationContext.create();
        context.expectResponse(new Draft("function main("));
        String fixed = "function main(input) { return {places: places.search(input.term)}; }";
        context.expectResponse(new Draft(fixed));
        var program = new ServicePrograms(context).write(env, "Find places", new DraftChecks(server, 1));
        assertEquals(fixed, program.getSource());
        assertEquals(2, context.getLlmInvocations().size());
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
