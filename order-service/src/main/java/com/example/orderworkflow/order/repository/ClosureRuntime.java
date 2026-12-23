package com.example.orderworkflow.order.repository;

import com.example.orderworkflow.order.repository.ClosureBindingLookup.Target;
import com.example.orderworkflow.order.repository.DurableRetryRepository.Owner;
import com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig;
import com.example.orderworkflow.order.service.OwnerJournalProofProperties;
import org.springframework.boot.ssl.SslBundles;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(name="order.closure.enabled", havingValue="true")
public class ClosureRuntime {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final SagaPersistenceRepository persistence;
    private final OrderStateRepository orders;
    private final DurableRetryRepository retries;
    private final ClosureTransport client;

    public ClosureRuntime(JdbcTemplate jdbc, ObjectMapper json, SagaPersistenceRepository persistence,
            OrderStateRepository orders, DurableRetryRepository retries, OwnerJournalProofProperties settings, SslBundles ssl) {
        this.jdbc=jdbc;
        this.json=json;
        this.persistence=persistence;
        this.orders=orders;
        this.retries=retries;
        this.client=new ClosureTransport(settings,ssl);
    }

    @Transactional(timeoutString="${order.dispatch.transaction-timeout-seconds:5}")
    public UUID prepare(String orderId, UUID original, Owner owner) {
        jdbc.queryForObject("SELECT set_config('lock_timeout','1000ms',true)",String.class);
        var saga=persistence.lock(orderId).filter(s -> s.claimable() && s.owns(owner.token(),owner.generation()))
                .orElseThrow(() -> new IllegalStateException("Stale Closure owner"));
        var prior=jdbc.queryForList("""
                SELECT st.step_id FROM closure_dispatch_bindings b JOIN saga_steps st ON st.intent_id=b.c_intent_id
                WHERE b.saga_id=? AND b.o_intent_id=?
                """,UUID.class,saga.id(),original);
        var history=new ClosureHistory(jdbc,json);
        if (!prior.isEmpty()) {
            history.load(original,true,true);
            return prior.get(0);
        }
        Target t=jdbc.queryForObject("""
                SELECT i.*,o.reservation_id,p.obligation_id,p.owner_principal_id FROM saga_intents i
                JOIN sagas s USING(saga_id) JOIN orders o USING(order_id)
                LEFT JOIN payment_attempts a ON a.intent_id=i.intent_id
                LEFT JOIN payment_obligations p ON p.obligation_id=a.obligation_id AND p.order_id=o.order_id
                WHERE i.intent_id=? AND i.saga_id=? AND i.dispatch_generation<=?
                  AND i.operation IN ('RESERVE','COMMIT','CANCEL','CAPTURE')
                """,(r,n)->new Target(UUID.randomUUID().toString(),orderId,original,r.getString("operation"),
                    r.getObject("command_id",UUID.class),r.getObject("payment_attempt_id",UUID.class),
                    r.getObject("obligation_id",UUID.class),switch(r.getString("operation")) {
                        case "CAPTURE" -> null;
                        case "CANCEL" -> orderId;
                        default -> r.getString("reservation_id");
                    },r.getString("owner_principal_id"),r.getString("payload_hash")),original,saga.id(),owner.generation());
        UUID c=UUID.randomUUID(), command=UUID.randomUUID();
        String destination=t.attemptId()==null ? "inventory-service" : "payment-service";
        String key="closure:"+destination+":"+t.operation()+":"+t.commandId()+":"
                +(t.attemptId()==null?t.resourceId():t.attemptId())+":v1";
        String originalKey=switch(t.operation()) {
            case "RESERVE" -> "reserve:"+orderId+":v1";
            case "COMMIT" -> "inventory:commit:"+orderId+":"+t.resourceId()+":v1";
            case "CANCEL" -> "inventory:cancel:"+orderId+":v1";
            case "CAPTURE" -> "payment:capture:"+t.obligationId()+":"+t.attemptId()+":v1";
            default -> throw ClosureHistory.invalid();
        };
        ObjectNode body=json.valueToTree(t);
        persistence.insertIntent(saga,new SagaPersistenceRepository.Intent(c,"CLOSURE",command,key,
                CanonicalJson.encode(body),t.payloadHash(),"canonical-v1"));
        jdbc.update("""
                INSERT INTO closure_dispatch_bindings(c_intent_id,c_command_id,o_intent_id,o_command_id,saga_id,
                 order_id,closure_id,closure_key,original_key,original_operation,destination_service,original_payload_hash,
                 closure_request_hash,attempt_id,obligation_id,owner_principal_id,resource_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,c,command,original,t.commandId(),saga.id(),orderId,t.closureId(),key,originalKey,t.operation(),
                destination,t.payloadHash(),CanonicalJson.sha256(body),t.attemptId(),t.obligationId(),t.ownerPrincipalId(),t.resourceId());
        history.load(c,false,true);
        if (!orders.permitsDispatch(orderId,saga,"CLOSURE",c,null,body)) throw ClosureHistory.invalid();
        UUID step=jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?",UUID.class,c);
        if (!history.canSend(c,owner.generation()) || !retries.enroll(step,owner,OrderRetryPolicyConfig.demo()))
            throw new IllegalStateException("Closure enrollment denied");
        return step;
    }

    /** HTTP status 0 means no confirmed response. HTTP 200 alone never resolves an intent. */
    public record Observation(UUID attemptId, int httpStatus) {}

    /** Consume exactly one already scheduled slot. A response is never evidence. */
    @Transactional(propagation=Propagation.NEVER)
    public Optional<Observation> execute(DurableRetryRepository.Awaited slot, Owner owner) {
        var ids=jdbc.queryForList("""
                SELECT b.c_intent_id FROM closure_dispatch_bindings b JOIN saga_steps st ON st.intent_id=b.c_intent_id
                WHERE st.step_id=?
                """,UUID.class,slot.stepId());
        if (ids.size()!=1) return Optional.empty();
        return retries.consume(slot,owner).map(start -> transmit(ids.get(0), owner, start));
    }

    @Transactional(propagation=Propagation.NEVER)
    Observation transmit(UUID closure, Owner owner, DurableRetryRepository.Started start) {
        if (!closure.equals(start.intentId())) throw ClosureHistory.invalid();
        var b=new ClosureHistory(jdbc,json).load(closure,false,false);
        ObjectNode wire=json.valueToTree(b.original());
        wire.put("claimToken",owner.token().toString()).put("generation",owner.generation());
        String correlation=jdbc.queryForObject("SELECT correlation_id FROM orders WHERE order_id=?",
                String.class,b.original().orderId());
        int status=client.closure(b.destination(),correlation,b.closureIntentId(),b.closureCommandId(),
                b.closureRequestHash(),b.closureKey(),wire,start.action().name().equals("SEND"));
        return new Observation(start.attemptId(),status);
    }
}
