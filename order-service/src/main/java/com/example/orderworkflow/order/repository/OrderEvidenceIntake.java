package com.example.orderworkflow.order.repository;

import com.example.orderworkflow.order.repository.SagaPersistenceRepository.ClosureJournal;
import com.example.orderworkflow.order.repository.SagaPersistenceRepository.Evidence;
import com.example.orderworkflow.order.service.OrderException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Validates owner evidence before recording it under the Order/Saga lock. */
@Service
public class OrderEvidenceIntake {
    private static final Logger log = LoggerFactory.getLogger(OrderEvidenceIntake.class);
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern AMOUNT = Pattern.compile("[0-9]{1,17}(\\.[0-9]{1,2})?");
    private static final Set<String> FIELDS = Set.of("evidenceId", "sourceService", "orderId", "intentId", "operation",
            "commandId", "attemptId", "resourceId", "status", "reasonCode", "amount", "currency",
            "resourceVersion", "observedAt", "commandPayloadHash", "evidenceHash");
    private static final Map<String, Set<String>> STATUSES = Map.of(
            "RESERVE", Set.of("RESERVED", "REJECTED"),
            "COMMIT", Set.of("COMMITTED"),
            "RELEASE", Set.of("RELEASED"),
            "CANCEL", Set.of("CANCELLATION_RECORDED"),
            "UNDO_COMMIT", Set.of("RELEASED"),
            "CAPTURE", Set.of("IN_PROGRESS", "UNKNOWN", "FAILED", "SUCCEEDED"),
            "REFUND", Set.of("IN_PROGRESS", "UNKNOWN", "FAILED", "SUCCEEDED"));
    private static final Set<String> CLOSURE_STATUSES = Set.of("NO_EFFECT", "EFFECT_FOUND", "EFFECT_UNRESOLVED");
    private static final Set<String> NON_FINAL = Set.of("UNKNOWN", "IN_PROGRESS", "EFFECT_UNRESOLVED", "EFFECT_FOUND");

    @org.springframework.beans.factory.annotation.Value("${order.closure.enabled:false}")
    private boolean closureEnabled;
    private final JdbcTemplate jdbc;
    private final SagaPersistenceRepository persistence;
    private final ObjectMapper json;
    private final TransactionTemplate write;

    public OrderEvidenceIntake(JdbcTemplate jdbc, SagaPersistenceRepository persistence, ObjectMapper json,
            PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.persistence = persistence;
        this.json = json;
        this.write = new TransactionTemplate(transactions);
    }

    public record Facts(String sourceService, String orderId, UUID intentId, String operation, UUID commandId,
            UUID attemptId, String resourceId, String status, String reasonCode, BigDecimal amount, String currency,
            BigInteger resourceVersion, String commandPayloadHash) {}

    /** Only a matching destination NO_EFFECT tombstone may be represented as this proof. */
    public record Tombstone(UUID intentId, UUID commandId, UUID attemptId, String resourceId,
            String commandPayloadHash, long generation) {}

    public record JournalSnapshot(Facts facts, String commandKey, ObjectNode result,
            ClosureJournal closure, Tombstone tombstone, String closureHash) {
        public JournalSnapshot(Facts facts, String key, ObjectNode result, ClosureJournal closure, Tombstone tombstone) {
            this(facts,key,result,closure,tombstone,null);
        }
    }

    @FunctionalInterface
    public interface OwnerJournal {
        /** Read the authenticated owner journal. No result (including 404/timeout) provides no proof. */
        Optional<JournalSnapshot> read(Facts expected);
    }

    public enum Disposition { ACCEPTED, DUPLICATE, STALE }
    public record Receipt(String evidenceId, Disposition disposition, Instant receivedAt) {}
    public record Stored(ObjectNode envelope, Instant receivedAt) {}

    private record Request(String evidenceId, Facts facts, Instant observedAt,
            String evidenceHash, ObjectNode envelope) {}

    private record Prior(String source, UUID intentId, String entity, String version, String status,
            String evidenceHash, Instant receivedAt, String envelope, String paymentId) {}

    private record Binding(String operation, UUID commandId, UUID attemptId, String hash, String hashVersion,
            String commandKey, Long dispatchGeneration, String reservationId, String orderOwner, String attemptOwner,
            BigDecimal amount, String currency, String paymentId, String attemptStatus, String debitEvidence,
            boolean successfulAttempt, boolean verifiedCapture, String intentPayload) {}

    @Transactional(propagation = Propagation.NEVER)
    public Receipt intake(String caller, String key, byte[] wire, OwnerJournal owner) {
        return intake(parse(caller, key, wire, null), request -> owner.read(request.facts()).orElseThrow(
                () -> unavailable("Authoritative journal is unavailable")), false);
    }

    @Transactional(propagation = Propagation.NEVER)
    public Receipt intakeHttp(String caller, String key, String commandHeader, byte[] wire,
            java.util.function.Function<Facts, byte[]> owner) {
        var request = parse(caller, key, wire, commandHeader);
        return intake(request, pending -> {
            return EvidenceProofVerifier.verify(json, pending.facts(), pending.envelope(), owner.apply(pending.facts()));
        }, true);
    }

    private Receipt intake(Request request, java.util.function.Function<Request, JournalSnapshot> owner, boolean http) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Evidence journal lookup must run outside an Order transaction");
        }
        if (http && !closureEnabled && CLOSURE_STATUSES.contains(request.facts().status()))
            throw unavailable("Closure intake disabled");
        var prior = readIdentity(request.facts().sourceService(), request.evidenceId());
        if (prior.isPresent()) return replay(request, prior.get());
        var journal = owner.apply(request);
        try {
            return write.execute(status -> persist(request, journal, http));
        } catch (SagaPersistenceRepository.WireEvidenceRace collision) {
            return readIdentity(request.facts().sourceService(), request.evidenceId())
                    .map(row -> replay(request, row)).orElseThrow(OrderEvidenceIntake::conflict);
        } catch (DuplicateKeyException independentConstraint) {
            throw conflict();
        }
    }

    @Transactional(readOnly = true)
    public Optional<Stored> query(String caller, String evidenceId) {
        checkCaller(caller);
        if (!identifier(evidenceId)) throw invalid("Invalid evidence identity");
        return readIdentity(caller, evidenceId)
                .map(row -> new Stored(readEnvelope(row, evidenceId), row.receivedAt()))
                .filter(row -> row.envelope() != null);
    }

    private Receipt persist(Request request, JournalSnapshot journal, boolean http) {
        Facts f = request.facts();
        var saga = persistence.lock(f.orderId()).orElseThrow(OrderEvidenceIntake::notFound);
        var binding = loadBinding(f, saga.id());
        validateJournal(f, journal);
        validateBinding(f, journal, binding);
        if (http && "UNDO_COMMIT".equals(f.operation())
                && !journal.result().path("undoId").equals(readStored(binding.intentPayload()).path("undoId"))) {
            throw invalid("Inventory journal Undo ID does not match the intent");
        }
        var existing = readIdentity(f.sourceService(), request.evidenceId());
        if (existing.isPresent()) return replay(request, existing.get());

        String entity = entity(f, journal);
        var stream = readStream(f, entity);
        boolean newerVersionExists = false;
        boolean finalExists = false;
        boolean noEffectExists = false;
        boolean effectFoundExists = false;
        for (var previous : stream) {
            BigInteger version;
            try {
                version = new BigInteger(previous.version());
            } catch (NumberFormatException malformedPrior) {
                throw conflict();
            }
            int order = version.compareTo(f.resourceVersion());
            if (!f.intentId().equals(previous.intentId()) || !entity.equals(previous.entity()) || order == 0) {
                throw journalConflict(f, "IDENTITY_OR_VERSION_REUSED");
            }
            if ("CAPTURE".equals(f.operation()) && journal.closure() == null && previous.paymentId() != null
                    && !previous.paymentId().equals(journal.result().path("paymentId").asText())) throw conflict();
            newerVersionExists |= order > 0;
            finalExists |= !NON_FINAL.contains(previous.status());
            noEffectExists |= "NO_EFFECT".equals(previous.status());
            effectFoundExists |= "EFFECT_FOUND".equals(previous.status());
        }
        boolean finalIncoming = !NON_FINAL.contains(f.status());
        boolean effectFound = "EFFECT_FOUND".equals(f.status());
        boolean noEffect = "NO_EFFECT".equals(f.status());
        if ((finalIncoming && finalExists) || (effectFound && noEffectExists)
                || (noEffect && (effectFoundExists || newerVersionExists))) {
            throw journalConflict(f, "INCONSISTENT_JOURNAL_OUTCOME");
        }
        // A newer observation cannot erase the first authoritative final result
        // or a historical EFFECT_FOUND. Such facts are appended for reconciliation.
        if (!finalIncoming && !effectFound && (newerVersionExists || finalExists)) {
            return new Receipt(request.evidenceId(), Disposition.STALE, saga.now().toInstant());
        }
        var payload = resultPayload(request, journal);
        var evidence = new Evidence(UUID.randomUUID(), f.intentId(), f.commandId(), f.attemptId(), f.resourceId(),
                f.sourceService(), f.operation(), entity, f.resourceVersion().toString(), f.status(), payload.toString(),
                f.commandPayloadHash(), request.evidenceHash(), binding.hashVersion(), f.reasonCode(), f.amount(),
                f.currency(), request.observedAt());
        try {
            boolean inserted = journal.closure() == null
                    ? persistence.recordIntakeEvidenceLocked(f.orderId(), evidence, null, saga)
                    : persistence.recordIntakeEvidenceLocked(f.orderId(), evidence, journal.closure(), saga);
            if (!inserted) throw conflict();
            if (journal.closure()!=null && (http || closureEnabled)) {
                var history=new ClosureHistory(jdbc,json);
                var pair=history.load(f.intentId(),true,false);
                var c=journal.closure();
                if (!pair.closureRequestHash().equals(journal.closureHash())) throw badHash();
                if (!pair.original().closureId().equals(c.id()) || !pair.closureKey().equals(c.key())) throw conflict();
                if (!history.accepted(pair.closureIntentId(),c.generation())) throw unavailable("No accepted Closure history");
                jdbc.update("""
                        INSERT INTO closure_evidence_bindings(evidence_id,c_intent_id,closure_generation,
                            resource_version,closure_request_hash,closed_generation) VALUES (?,?,?,?,?,?)
                        """,evidence.id(),pair.closureIntentId(),c.generation(),f.resourceVersion().toString(),
                        journal.closureHash(),journal.tombstone()==null ? null : journal.tombstone().generation());
            }
        } catch (SagaPersistenceRepository.EvidenceConflictException racedVersion) {
            throw conflict();
        } catch (IllegalArgumentException invalidClosure) {
            throw invalid("Closure journal does not match persisted dispatch authority");
        }
        if (newerVersionExists) {
            jdbc.update("""
                    INSERT INTO saga_audit(audit_id,saga_id,order_id,actor_type,actor_id,action,new_state,reason_code,
                        correlation_id,happened_at)
                    SELECT gen_random_uuid(),?,o.order_id,'SYSTEM',?,'EVIDENCE_OUT_OF_SEQUENCE',
                        jsonb_build_object('intentId',?::text,'evidenceId',?::text,'version',?::text,'status',?::text),
                        'NEWER_JOURNAL_VERSION_PRESENT',o.correlation_id,?
                    FROM orders o WHERE o.order_id=?
                    """, saga.id(), f.sourceService(), f.intentId(), request.evidenceId(),
                    f.resourceVersion().toString(), f.status(), saga.now(), f.orderId());
        }
        return new Receipt(request.evidenceId(), Disposition.ACCEPTED, saga.now().toInstant());
    }

    private static OrderException journalConflict(Facts f, String reason) {
        log.warn("Evidence journal conflict reason={} source={} orderId={} intentId={} operation={} version={}",
                reason, f.sourceService(), f.orderId(), f.intentId(), f.operation(), f.resourceVersion());
        return conflict();
    }

    private void validateBinding(Facts f, JournalSnapshot journal, Binding b) {
        if (!f.operation().equals(b.operation()) || !f.commandId().equals(b.commandId())
                || !Objects.equals(f.attemptId(), b.attemptId()) || !"canonical-v1".equals(b.hashVersion())
                || b.dispatchGeneration() == null || !b.commandKey().equals(journal.commandKey())) throw notFound();
        if (!f.commandPayloadHash().equals(b.hash())) throw badHash();

        var request = readStored(b.intentPayload());
        if ("CAPTURE".equals(f.operation())) {
            if (b.orderOwner() == null || !b.orderOwner().equals(b.attemptOwner())) throw notFound();
            String journalPayment = journal.result() == null ? null : journal.result().path("paymentId").asText(null);
            if (f.resourceId() != null && !f.resourceId().equals(journalPayment)) throw notFound();
            if (!CLOSURE_STATUSES.contains(f.status()) && (!sameMoney(f.amount(), b.amount())
                    || !Objects.equals(f.currency(), b.currency())
                    || (b.paymentId() != null && !b.paymentId().equals(journal.result().path("paymentId").asText())))) {
                throw invalid("Capture journal does not match the granted Attempt");
            }
        } else if ("REFUND".equals(f.operation())) {
            if (b.orderOwner() == null || !b.orderOwner().equals(b.attemptOwner()) || !b.successfulAttempt()
                    || !b.verifiedCapture() || !"SUCCEEDED".equals(b.attemptStatus())
                    || !"POSTED".equals(b.debitEvidence())
                    || !Objects.equals(f.resourceId(), b.paymentId())
                    || !Objects.equals(f.resourceId(), request.path("paymentId").asText(null))
                    || !Objects.equals(f.resourceId(), journal.result().path("paymentId").asText(null))
                    || !sameMoney(f.amount(), b.amount()) || !Objects.equals(f.currency(), b.currency())) {
                throw invalid("Refund journal does not match the granted command");
            }
        } else {
            String resource = "CANCEL".equals(f.operation()) ? f.orderId() : b.reservationId();
            if (!Objects.equals(resource, f.resourceId()) || !f.orderId().equals(request.path("orderId").asText())
                    || (!"CANCEL".equals(f.operation()) && !resource.equals(request.path("reservationId").asText()))) {
                throw notFound();
            }
            if (Set.of("COMMIT", "UNDO_COMMIT").contains(f.operation()) && !CLOSURE_STATUSES.contains(f.status())
                    && !journal.result().path("commitId").asText().equals(request.path("commitId").asText())) {
                throw invalid("Inventory journal Commit ID does not match the intent");
            }
        }
        if ("NO_EFFECT".equals(f.status()) && journal.closure().generation() < b.dispatchGeneration()) {
            throw invalid("Closure does not cover latest dispatch generation");
        }
    }

    private static void validateJournal(Facts expected, JournalSnapshot journal) {
        Facts actual = journal.facts();
        if (actual == null || !expected.equals(withAmountScale(actual, expected.amount()))) {
            throw invalid("Authoritative journal identity, version or result does not match evidence");
        }
        if (CLOSURE_STATUSES.contains(expected.status())) {
            validateClosure(expected, journal);
            return;
        }
        if (journal.closure() != null || journal.tombstone() != null || journal.result() == null) {
            throw invalid("Missing or unexpected journal proof");
        }
        if ("CAPTURE".equals(expected.operation())) {
            var result = journal.result();
            if (!identifier(result.path("paymentId").asText(null)) || !result.path("retryable").isBoolean()
                    || !result.has("debitEvidence")) throw invalid("Incomplete Capture journal");
            var debit = result.get("debitEvidence");
            boolean validDebit = switch (expected.status()) {
                case "SUCCEEDED" -> "POSTED".equals(debit.textValue()) && !result.path("retryable").booleanValue();
                case "FAILED" -> "NO_DEBIT".equals(debit.textValue());
                default -> debit.isNull() && !result.path("retryable").booleanValue();
            };
            if (!validDebit) throw invalid("Capture journal debit result does not match status");
        } else if (Set.of("COMMIT", "UNDO_COMMIT").contains(expected.operation())
                && !identifier(journal.result().path("commitId").asText(null))) throw invalid("Missing Commit identity");
        else if ("REFUND".equals(expected.operation()) && !identifier(journal.result().path("refundId").asText(null))) {
            throw invalid("Missing Refund identity");
        } else if ("CANCEL".equals(expected.operation())
                && !Set.of("RELEASED", "REJECTED", "NOT_CREATED").contains(journal.result().path("reservationStatus").asText())) {
            throw invalid("Missing Cancel reservation outcome");
        }
    }

    private static Facts withAmountScale(Facts actual, BigDecimal amount) {
        if (actual.amount() == null || amount == null || !sameMoney(actual.amount(), amount)) return actual;
        return new Facts(actual.sourceService(), actual.orderId(), actual.intentId(), actual.operation(), actual.commandId(),
                actual.attemptId(), actual.resourceId(), actual.status(), actual.reasonCode(), amount, actual.currency(),
                actual.resourceVersion(), actual.commandPayloadHash());
    }

    private static void validateClosure(Facts f, JournalSnapshot journal) {
        if (journal.closure() == null) throw invalid("Missing authoritative closure journal");
        if ("NO_EFFECT".equals(f.status())) {
            var proof = journal.tombstone();
            if (proof == null || !f.intentId().equals(proof.intentId()) || !f.commandId().equals(proof.commandId())
                    || !Objects.equals(f.attemptId(), proof.attemptId()) || !Objects.equals(f.resourceId(), proof.resourceId())
                    || !f.commandPayloadHash().equals(proof.commandPayloadHash())
                    || journal.closure().generation() != proof.generation()) throw invalid("Missing matching NO_EFFECT tombstone");
        } else if (journal.tombstone() != null) throw invalid("Unexpected closure tombstone");
    }

    private ObjectNode resultPayload(Request r, JournalSnapshot journal) {
        ObjectNode payload = json.createObjectNode();
        // Copy only fields consumed by existing persistence. Preserve the exact public envelope separately.
        var result = journal.result();
        if (result != null && journal.closure() == null) {
            for (String field : List.of("paymentId", "debitEvidence", "retryable", "commitId", "refundId", "reservationStatus")) {
                if (result.has(field)) payload.set(field, result.get(field));
            }
        }
        return payload.set("_envelope", r.envelope());
    }

    private Request parse(String caller, String key, byte[] wire, String commandHeader) {
        checkCaller(caller);
        try {
            var body = CanonicalJson.object(json, wire);
            if (body.size() != FIELDS.size() || FIELDS.stream().anyMatch(field -> !body.has(field))) {
                throw invalid("Evidence fields do not match API §13.4");
            }
            if (commandHeader != null && (!body.get("commandId").isTextual()
                    || !commandHeader.equals(body.get("commandId").textValue()))) {
                throw new OrderException(400, "HEADER_BODY_MISMATCH", "Tracing headers do not match the body");
            }
            UUID command = uuid(body, "commandId", false);
            String source = id(body, "sourceService", false);
            String operation = id(body, "operation", false);
            String status = id(body, "status", false);
            String evidenceId = id(body, "evidenceId", false);
            String expected = Set.of("CAPTURE", "REFUND").contains(operation) ? "payment-service" : "inventory-service";
            if (!caller.equals(source) || !caller.equals(expected)) {
                throw new OrderException(403, "FORBIDDEN", "Evidence caller does not own this operation");
            }
            boolean closure = CLOSURE_STATUSES.contains(status);
            if (!STATUSES.containsKey(operation) || !(closure
                    ? Set.of("CAPTURE", "RESERVE", "COMMIT", "CANCEL").contains(operation)
                    : STATUSES.get(operation).contains(status))) throw invalid("Invalid operation or evidence status");
            if (!("evidence:" + source + ":" + operation + ":" + evidenceId + ":v1").equals(key)) throw conflict();

            var version = body.get("resourceVersion");
            if (!version.isIntegralNumber() || version.bigIntegerValue().signum() < 0
                    || version.bigIntegerValue().toString().length() > 64) throw invalid("Invalid journal resourceVersion");
            String amount = text(body, "amount", true);
            String currency = id(body, "currency", true);
            boolean financial = !closure && Set.of("CAPTURE", "REFUND").contains(operation);
            if (financial ? amount == null || !AMOUNT.matcher(amount).matches() || !"VND".equals(currency)
                    || new BigDecimal(amount).signum() <= 0 : amount != null || currency != null) {
                throw invalid("Invalid evidence amount or currency");
            }
            String resource = id(body, "resourceId", true);
            UUID attempt = uuid(body, "attemptId", true);
            boolean capture = "CAPTURE".equals(operation);
            boolean refund = "REFUND".equals(operation);
            // The Capture stream is keyed by Attempt; non-closure results may also name paymentId.
            if (capture ? attempt == null || (closure && resource != null)
                    : refund ? attempt == null || resource == null : attempt != null || resource == null) {
                throw invalid("Invalid evidence resource or Attempt");
            }
            String observedAt = text(body, "observedAt", false);
            if (!observedAt.endsWith("Z")) throw invalid("Evidence observedAt must be UTC");
            String hash = shaField(body, "evidenceHash");
            var preimage = body.deepCopy();
            preimage.remove("evidenceHash");
            if (!hash.equals(CanonicalJson.sha256(preimage))) throw badHash();
            var facts = new Facts(source, id(body, "orderId", false), uuid(body, "intentId", false), operation,
                    command, attempt, resource, status, id(body, "reasonCode", true),
                    amount == null ? null : new BigDecimal(amount), currency, version.bigIntegerValue(),
                    shaField(body, "commandPayloadHash"));
            return new Request(evidenceId, facts, Instant.parse(observedAt), hash, body);
        } catch (IOException | IllegalArgumentException | DateTimeParseException malformed) {
            throw invalid("Malformed evidence JSON or field value");
        }
    }

    private Binding loadBinding(Facts f, UUID sagaId) {
        return jdbc.query("""
                SELECT i.operation,i.command_id,i.payment_attempt_id,i.payload_hash,i.hash_schema_version,
                    i.idempotency_key,i.dispatch_generation,o.reservation_id,o.owner_principal_id,
                    p.owner_principal_id AS attempt_owner,COALESCE(a.amount,o.total_amount) AS granted_amount,
                    COALESCE(a.currency,o.currency) AS granted_currency,a.payment_id,a.status AS attempt_status,
                    a.debit_evidence,p.successful_attempt_id=a.attempt_id AS successful_attempt,
                    EXISTS (SELECT 1 FROM verified_evidence capture
                      WHERE capture.order_id=o.order_id AND capture.intent_id=a.intent_id
                        AND capture.payment_attempt_id=a.attempt_id AND capture.command_id=a.command_id
                        AND capture.command_payload_hash=a.payload_hash AND capture.operation='CAPTURE'
                        AND capture.source_service='payment-service' AND capture.status='SUCCEEDED'
                        AND capture.entity_id=a.attempt_id::text
                        AND (capture.resource_id IS NULL OR capture.resource_id=a.payment_id)
                        AND capture.amount=a.amount AND capture.currency=a.currency
                        AND capture.payload->>'paymentId'=a.payment_id
                        AND capture.payload->>'debitEvidence'='POSTED' AND capture.evidence_hash IS NOT NULL)
                      AS verified_capture,i.request_payload
                FROM saga_intents i JOIN sagas s USING(saga_id) JOIN orders o USING(order_id)
                LEFT JOIN payment_attempts a ON a.attempt_id=i.payment_attempt_id
                LEFT JOIN payment_obligations p ON p.obligation_id=a.obligation_id AND p.order_id=o.order_id
                WHERE i.intent_id=? AND i.saga_id=?
                  AND (i.operation<>'CAPTURE' OR a.intent_id=i.intent_id)
                """, (rs, row) -> new Binding(rs.getString("operation"), rs.getObject("command_id", UUID.class),
                rs.getObject("payment_attempt_id", UUID.class), rs.getString("payload_hash"), rs.getString("hash_schema_version"),
                rs.getString("idempotency_key"), rs.getObject("dispatch_generation", Long.class), rs.getString("reservation_id"),
                rs.getString("owner_principal_id"), rs.getString("attempt_owner"), rs.getBigDecimal("granted_amount"),
                rs.getString("granted_currency"), rs.getString("payment_id"), rs.getString("attempt_status"),
                rs.getString("debit_evidence"), rs.getBoolean("successful_attempt"),
                rs.getBoolean("verified_capture"), rs.getString("request_payload")),
                f.intentId(), sagaId).stream().findFirst().orElseThrow(OrderEvidenceIntake::notFound);
    }

    private List<Prior> readStream(Facts f, String entity) {
        return jdbc.query("""
                SELECT source_service,intent_id,entity_id,evidence_version,status,evidence_hash,
                    COALESCE(received_at,verified_at) AS received_at,payload->'_envelope' AS envelope,
                    payload->>'paymentId' AS payment_id
                FROM verified_evidence WHERE source_service=? AND operation=? AND (entity_id=? OR intent_id=?)
                """, this::mapPrior, f.sourceService(), f.operation(), entity, f.intentId());
    }

    private Optional<Prior> readIdentity(String source, String evidenceId) {
        return jdbc.query("""
                SELECT source_service,intent_id,entity_id,evidence_version,status,evidence_hash,
                    COALESCE(received_at,verified_at) AS received_at,payload->'_envelope' AS envelope,
                    payload->>'paymentId' AS payment_id
                FROM verified_evidence
                WHERE source_service COLLATE "C" = ?
                  AND (payload -> '_envelope' ->> 'evidenceId') COLLATE "C" = ?
                  AND jsonb_typeof(payload -> '_envelope' -> 'evidenceId') = 'string'
                """, this::mapPrior, source, evidenceId).stream().findFirst();
    }

    private Prior mapPrior(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Prior(rs.getString("source_service"),
                rs.getObject("intent_id", UUID.class), rs.getString("entity_id"), rs.getString("evidence_version"),
                rs.getString("status"), rs.getString("evidence_hash"), rs.getTimestamp("received_at").toInstant(),
                rs.getString("envelope"), rs.getString("payment_id"));
    }

    private Receipt replay(Request r, Prior prior) {
        if (!r.facts().sourceService().equals(prior.source()) || !r.evidenceHash().equals(prior.evidenceHash())
                || !CanonicalJson.encode(r.envelope()).equals(
                        CanonicalJson.encode(readEnvelope(prior, r.evidenceId())))) throw conflict();
        return new Receipt(r.evidenceId(), Disposition.DUPLICATE, prior.receivedAt());
    }

    private ObjectNode readEnvelope(Prior prior, String evidenceId) {
        if (prior.envelope() == null) return null;
        var envelope = readStored(prior.envelope());
        return evidenceId.equals(envelope.path("evidenceId").textValue()) ? envelope : null;
    }

    private ObjectNode readStored(String body) {
        try {
            var value = json.readTree(body);
            if (value instanceof ObjectNode object) return object;
            throw new IllegalStateException("Stored evidence payload is not an object");
        } catch (IOException malformed) {
            throw new IllegalStateException("Invalid stored evidence payload", malformed);
        }
    }

    private static String entity(Facts f, JournalSnapshot journal) {
        return switch (f.operation()) {
            case "CAPTURE" -> f.attemptId().toString();
            case "REFUND" -> journal.result().path("refundId").asText();
            default -> f.resourceId();
        };
    }

    private static UUID uuid(ObjectNode body, String field, boolean nullable) {
        String value = id(body, field, nullable);
        if (value == null) return null;
        UUID parsed = UUID.fromString(value);
        if (!parsed.toString().equals(value)) throw invalid("Invalid persisted UUID identity");
        return parsed;
    }

    private static String id(ObjectNode body, String field, boolean nullable) {
        String value = text(body, field, nullable);
        if (value != null && !identifier(value)) throw invalid("Invalid evidence identifier");
        return value;
    }

    private static String text(ObjectNode body, String field, boolean nullable) {
        JsonNode value = body.get(field);
        if (value.isNull() && nullable) return null;
        if (value.isTextual()) return value.textValue();
        throw invalid("Invalid evidence field type");
    }

    private static String shaField(ObjectNode body, String field) {
        var value = text(body, field, false);
        if (!SHA256.matcher(value).matches()) throw badHash();
        return value;
    }

    private static boolean sameMoney(BigDecimal a, BigDecimal b) {
        return a != null && b != null && a.compareTo(b) == 0;
    }

    private static boolean identifier(String value) {
        return value != null && ID.matcher(value).matches();
    }

    private static void checkCaller(String caller) {
        if (!"inventory-service".equals(caller) && !"payment-service".equals(caller)) {
            throw new OrderException(403, "FORBIDDEN", "Service cannot access evidence");
        }
    }

    private static OrderException unavailable(String message) { return new OrderException(503, "SERVICE_UNAVAILABLE", message); }
    private static OrderException invalid(String message) { return new OrderException(400, "VALIDATION_ERROR", message); }
    private static OrderException badHash() { return new OrderException(400, "INVALID_PAYLOAD_HASH", "Evidence hash does not match"); }
    private static OrderException conflict() { return new OrderException(409, "IDEMPOTENCY_KEY_CONFLICT", "Evidence identity, version or final result conflicts"); }
    private static OrderException notFound() { return new OrderException(404, "INTENT_OR_RESOURCE_NOT_FOUND", "Evidence does not match a dispatched intent"); }
}
