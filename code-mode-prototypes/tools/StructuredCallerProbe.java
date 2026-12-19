import com.embabel.agent.codemode.prototype.services.aop.CallTrace;
import com.embabel.agent.codemode.prototype.services.aop.PricingConfig;
import com.embabel.agent.codemode.prototype.services.aop.SecuredPricing;
import org.slf4j.MDC;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.TimeUnit;

/** Local Spring control only. Compile and run with JDK 25 preview and the prototype test classpath. */
public class StructuredCallerProbe {
    static final ScopedValue<String> REQUEST = ScopedValue.newInstance();
    record Discount(String customerId, CompletableFuture<Integer> reply) {}

    public static void main(String[] args) throws Exception {
        try (var app = new AnnotationConfigApplicationContext(PricingConfig.class)) {
            run(app);
            var virtual = new FutureTask<Void>(() -> { run(app); return null; });
            Thread.ofVirtual().name("virtual-owner").start(virtual);
            virtual.get(20, TimeUnit.SECONDS);
        }
    }

    static void run(AnnotationConfigApplicationContext app) {
        var service = app.getBean(SecuredPricing.class);
        var trace = app.getBean(CallTrace.class);
        var jdbc = app.getBean(JdbcTemplate.class);
        var outer = new TransactionTemplate(app.getBean(JdbcTransactionManager.class));
        outer.setName("caller");
        check(AopUtils.isCglibProxy(service));
        trace.getEvents().clear();
        var token = UsernamePasswordAuthenticationToken.authenticated(
                "agent-alex", null, List.of(new SimpleGrantedAuthority("renewal:apply")));
        var owner = Thread.currentThread();
        var security = SecurityContextHolder.createEmptyContext();
        security.setAuthentication(token);
        SecurityContextHolder.setContext(security);
        MDC.put("testTenant", "tenant-blue");
        try {
            System.out.println("owner virtual=" + owner.isVirtual());
            ScopedValue.where(REQUEST, "renewal-41").run(() -> outer.executeWithoutResult(tx -> {
                jdbc.update("insert into caller_marker(id) values (1)");
                var holder = TransactionSynchronizationManager.getResource(jdbc.getDataSource());
                check(holder != null && service.applyDiscount("C40") == 1000);
                var mailbox = new ArrayBlockingQueue<Discount>(1);
                try (var scope = StructuredTaskScope.open()) {
                    var child = scope.fork(() -> {
                        check(Thread.currentThread().isVirtual() && owner != Thread.currentThread());
                        check(REQUEST.get().equals("renewal-41"));
                        check(SecurityContextHolder.getContext().getAuthentication() == null);
                        check(MDC.get("testTenant") == null);
                        check(TransactionSynchronizationManager.getResource(jdbc.getDataSource()) == null);
                        check(count(jdbc, "caller_marker") == 0);
                        try {
                            service.applyDiscount("C41");
                            throw new AssertionError("Child unexpectedly authorized");
                        } catch (AuthenticationCredentialsNotFoundException expected) {
                            System.out.printf("child virtual=true scoped=%s marker=0 denied=%s%n",
                                    REQUEST.get(), expected.getClass().getSimpleName());
                        }
                        var request = new Discount("C41", new CompletableFuture<>());
                        mailbox.put(request);
                        return request.reply().get(5, TimeUnit.SECONDS);
                    });
                    // Joining before servicing this request would leave the child waiting on the owner.
                    var request = mailbox.poll(5, TimeUnit.SECONDS);
                    check(request != null);
                    request.reply().complete(service.applyDiscount(request.customerId()));
                    scope.join();
                    check(child.get() == 1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                check(SecurityContextHolder.getContext().getAuthentication() == token);
                var entries = trace.getEvents().stream().filter(e -> e.getPhase().equals("aspect-in")).toList();
                check(entries.size() == 3 && entries.stream().allMatch(e -> e.getProxy() == service));
                var calls = trace.getEvents().stream().filter(e -> e.getPhase().equals("body")).toList();
                check(calls.size() == 2 && trace.getEvents().stream().filter(e -> e.getPhase().equals("aspect-error")).count() == 1);
                int i = 0;
                for (var e : entries) {
                    boolean same = e.getThread() == owner;
                    check(same == (i != 1) && (e.getResource() == holder) == same);
                    System.out.printf("%s sameOwner=%s principal=%s mdc=%s tx=%s sameJdbc=%s%n",
                            List.of("direct", "fork", "queued").get(i++), same,
                            e.getPrincipal(), e.getTenant(), e.getTransaction(), e.getResource() == holder);
                }
                for (var e : calls) {
                    check(e.getThread() == owner && e.getResource() == holder && "caller".equals(e.getTransaction()));
                    check("agent-alex".equals(e.getPrincipal()) && "tenant-blue".equals(e.getTenant()));
                }
                check(count(jdbc, "caller_marker") == 1 && count(jdbc, "discount") == 2);
                tx.setRollbackOnly();
            }));
            check(!REQUEST.isBound());
            check(count(jdbc, "discount") == 0 && count(jdbc, "caller_marker") == 0);
            check(trace.getEvents().stream().filter(e -> e.getPhase().equals("rollback")).count() == 2);
            System.out.println("rollback marker=1->0 discounts=2->0 rollbackCallbacks=2");
        } finally {
            SecurityContextHolder.clearContext();
            MDC.remove("testTenant");
        }
    }

    static int count(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }
}
