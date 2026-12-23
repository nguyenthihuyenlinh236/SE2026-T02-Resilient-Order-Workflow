package h08;

import com.example.orderworkflow.notification.NotificationApplication;
import com.example.orderworkflow.notification.NotificationDeliveryHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Delivery;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Test loader only. Observe real calls and commits without changing the production consumer. */
public final class Hp2Probe implements BeanPostProcessor {
    private final Map<String, Object> trace = new LinkedHashMap<>();
    private final CompletableFuture<Void> observed = new CompletableFuture<>();
    private final JdbcTemplate db;
    private final String phase;
    private String session;
    private final ObjectMapper json = new ObjectMapper();

    private Hp2Probe(String phase) {
        this.phase = phase;
        var env = System.getenv();
        db = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + Integer.parseInt(env.get("POSTGRES_PORT"))
                        + "/notification_db?connectTimeout=3&socketTimeout=5",
                "notification_app", env.get("NOTIFICATION_DB_PASSWORD")));
    }

    public static void main(String[] args) throws Exception {
        var probe = new Hp2Probe(args[0]);
        if (!"test".equals(System.getenv("SPRING_PROFILES_ACTIVE"))) throw new IllegalStateException();
        try (var app = new SpringApplicationBuilder(NotificationApplication.class)
                .initializers(ctx -> ctx.getBeanFactory().registerSingleton("hp2Probe", probe))
                .run()) {
            probe.observed.get(45, TimeUnit.SECONDS);
            if (probe.phase.equals("intake")) {
                Files.writeString(Path.of("session"), probe.session);
                Files.move(Path.of("session"), Path.of("ready"));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(70);
                while (!Files.exists(Path.of("release"))) {
                    if (System.nanoTime() >= deadline) throw new IllegalStateException("Broker observation");
                    Thread.sleep(100);
                }
            } else {
                var expected = probe.phase.equals("loss") ? "UNKNOWN" : "SENT";
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!expected.equals(probe.db.queryForObject(
                        "SELECT status FROM notification.notification_tasks", String.class))) {
                    if (System.nanoTime() >= deadline) throw new IllegalStateException("Worker completion");
                    Thread.sleep(50);
                }
            }
        }
        Files.writeString(Path.of("observed.json"), probe.json.writeValueAsString(probe.trace));
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
        boolean handler = bean instanceof NotificationDeliveryHandler;
        if (!handler && !name.equals("workerProvider")) return bean;
        var proxy = new ProxyFactory(bean);
        proxy.setProxyTargetClass(handler);
        proxy.addAdvice((MethodInterceptor) call -> {
            String method = call.getMethod().getName();
            if (handler && method.equals("handle")) {
                var args = call.getArguments();
                args[0] = instrument((Channel) args[0], (Delivery) args[1]);
                var result = (NotificationDeliveryHandler.Result) call.proceed();
                if (result.outcome() != NotificationDeliveryHandler.Outcome.ACK_NEW || !trace.containsKey("ack")) {
                    throw new IllegalStateException("Unexpected intake");
                }
                observed.complete(null);
                return result;
            }
            if (!handler && (method.equals("send") || method.equals("query"))) {
                var claim = db.queryForMap("""
                        SELECT notification_id,attempt_count,claim_token IS NOT NULL AND
                        lease_until>clock_timestamp() AS live FROM notification.notification_tasks
                        WHERE status='SENDING' AND notification_id=? AND payload_snapshot::text=?
                        """, call.getArguments());
                if (!Boolean.TRUE.equals(claim.get("live")) || trace.putIfAbsent("claim", claim) != null) {
                    throw new IllegalStateException("Unexpected provider invocation");
                }
                trace.put("method", method);
                Object reply = call.proceed();
                observed.complete(null);
                // Only the test caller loses the reply, after the real REQUIRES_NEW receipt committed.
                if (phase.equals("loss")) throw new IllegalStateException("H08 lost provider response");
                return reply;
            }
            return call.proceed();
        });
        return proxy.getProxy();
    }

    private Channel instrument(Channel channel, Delivery delivery) throws Exception {
        var p = delivery.getProperties();
        var wire = delivery.getEnvelope();
        session = channel.getConnection().getClientProvidedName() + "/" + ((com.rabbitmq.client.impl.NetworkConnection) channel.getConnection()).getLocalPort() + "/" + channel.getChannelNumber();
        long tag = wire.getDeliveryTag();
        String id = p.getMessageId();
        var point = new LinkedHashMap<String, Object>();
        point.put("channel_session", session);
        point.put("event_id", id);
        point.put("tag", tag);
        var received = new LinkedHashMap<>(point);
        received.put("seq", System.nanoTime());
        received.put("exchange", wire.getExchange());
        received.put("routing_key", wire.getRoutingKey());
        received.put("type", p.getType());
        received.put("message_id", id);
        received.put("correlation_id", p.getCorrelationId());
        received.put("delivery_mode", p.getDeliveryMode());
        received.put("redelivered", wire.isRedeliver());
        var timeline = new java.util.ArrayList<String>();
        trace.put("timeline", timeline);
        timeline.add("consume");
        trace.put("delivery", received);
        trace.put("consumed", json.readTree(delivery.getBody()));
        return (Channel) Proxy.newProxyInstance(Channel.class.getClassLoader(), new Class<?>[]{Channel.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("basicAck")) return method.invoke(channel, args);
                    if (!Long.valueOf(tag).equals(args[0]) || !Boolean.FALSE.equals(args[1])) {
                        throw new IllegalStateException("Wrong ACK");
                    }
                    // Independent connection can only see committed rows. The worker is still off.
                    String xid = db.queryForObject("""
                            SELECT i.xmin::text FROM notification.inbox_messages i
                            JOIN notification.notification_tasks t USING(inbox_id)
                            WHERE i.event_id=? AND i.xmin=t.xmin AND t.status='PENDING'
                              AND i.disposition='ACCEPTED' AND i.consumer_name=?
                            """, String.class, id, NotificationDeliveryHandler.CONSUMER_NAME);
                    var commit = new LinkedHashMap<>(point);
                    commit.put("write_xid", xid);
                    commit.put("seq", System.nanoTime());
                    trace.put("intake_commit", commit);
                    timeline.add("inbox_task_commit");
                    channel.basicAck((long) args[0], (boolean) args[1]);
                    var ack = new LinkedHashMap<>(point);
                    ack.put("multiple", args[1]);
                    ack.put("seq", System.nanoTime());
                    trace.put("ack", ack);
                    return null;
                });
    }
}
