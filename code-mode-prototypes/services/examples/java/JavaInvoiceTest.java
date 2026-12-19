package com.embabel.agent.codemode.prototype.services.examples;

import com.embabel.agent.api.annotation.CodeModeParam;
import com.embabel.agent.api.annotation.CodeModeRead;
import com.embabel.agent.api.annotation.CodeModeService;
import com.embabel.agent.api.codemode.Status;
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider;
import com.embabel.agent.codemode.prototype.services.api.*;
import org.aopalliance.intercept.MethodInterceptor;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class JavaInvoiceTest {
    public record Line(int units, int unitCents) {}
    public record Invoice(List<Line> lines) {}
    public record Total(int cents) {}

    @CodeModeService(name = "billing", description = "Invoice amounts in cents")
    public interface Billing {
        @CodeModeRead(maxCalls = 1)
        Total subtotal(@CodeModeParam(name = "lines") List<Line> items);
    }

    @Test
    void aBatchOfRecordArgumentsReachesTheAdvisedBillingServiceOnce() {
        Billing service = items -> new Total(items.stream()
                .mapToInt(item -> Math.multiplyExact(item.units(), item.unitCents()))
                .reduce(0, Math::addExact));
        var calls = new ArrayList<String>();
        var factory = new ProxyFactory(service);
        factory.addAdvice((MethodInterceptor) invocation -> {
            calls.add(invocation.getMethod().getName());
            return invocation.proceed();
        });
        var env = new ServiceEnvironment<>(ServiceCatalog.of(factory.getProxy()), Invoice.class, Total.class);
        assertTrue(env.describe().contains("billing.subtotal(lines: {units: integer, unitCents: integer}[])"));
        var program = env.program("function main(input) { return billing.subtotal(input.lines); }");
        var invoice = new Invoice(List.of(new Line(2, 199), new Line(3, 50)));
        var outcome = new ServiceSandbox(new RhinoProvider()).run(env, program, invoice);
        assertEquals(Status.ACCEPTED, outcome.getStatus());
        assertEquals(new Total(548), outcome.getValue());
        assertEquals(List.of("subtotal"), calls);
    }

    public interface OptionalLines {
        @CodeModeRead int sum(@CodeModeParam(name = "items") List<@Nullable Line> items);
    }

    public interface OptionalBatches {
        @CodeModeRead List<List<@Nullable Line>> pending();
    }

    public record OptionalTotal(@Nullable Integer cents) {}
    public record OptionalItems(List<@Nullable Line> lines) {}
    public record DecimalTotal(BigDecimal amount) {}

    @Test
    void nullableTypeArgumentsOnJavaMethodsCannotBeAdvertisedAsRequiredValues() {
        OptionalLines totals = items -> 0;
        OptionalBatches batches = List::of;
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> ServiceCatalog.of(totals)),
                () -> assertThrows(IllegalArgumentException.class, () -> ServiceCatalog.of(batches)));
    }

    @Test
    void invoiceRecordsRequireNonNullFieldsAndSupportedAmounts() {
        for (var type : List.of(DecimalTotal.class, OptionalTotal.class, OptionalItems.class)) {
            assertThrows(IllegalArgumentException.class,
                    () -> new ServiceEnvironment<>(ServiceCatalog.of(), Invoice.class, type), type.getName());
        }
    }
}
