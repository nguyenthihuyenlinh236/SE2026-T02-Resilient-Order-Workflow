package com.example.orderworkflow.order.recovery;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

import static com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig.FAST_QUERY_LIMIT;
import static com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig.MAIN_SEND_LIMIT;
import static com.example.orderworkflow.order.recovery.OrderRetryPolicyConfig.SLOW_QUERY_LIMIT;

/** Calculates scheduling advice for one business intent. Each call uses a supplied time and snapshot. */
public final class OrderRetryPolicy {
    public enum Operation {
        RESERVE, CAPTURE, RELEASE, REFUND, CANCEL, COMMIT, UNDO_COMMIT, CLOSURE;

        boolean payment() {
            return this == CAPTURE || this == REFUND;
        }

        boolean requiresJournalBeforeResend() {
            return switch (this) {
                case CANCEL, COMMIT, UNDO_COMMIT, CLOSURE -> true;
                default -> false;
            };
        }
    }

    /** VERIFIED_RESEND_ELIGIBLE requires positively verified, identity-matched owner evidence. */
    public enum Observation {
        INITIAL, TRANSIENT_RESEND_ELIGIBLE, VERIFIED_RESEND_ELIGIBLE, UNKNOWN, IN_PROGRESS, QUERY_TIMEOUT,
        SUCCEEDED, FAILED, VALIDATION_ERROR, IDEMPOTENCY_CONFLICT, GATE_DENIED, STALE_GENERATION
    }

    public enum Action {
        SEND, QUERY_BEFORE_RESEND, QUERY_EFFECT, PAYMENT_FAST_QUERY, PAYMENT_SLOW_QUERY,
        BACKGROUND_QUERY, BACKGROUND_SEND
    }

    public enum Reason {
        INITIAL, ELIGIBLE_RESEND, EFFECT_UNRESOLVED, MAIN_SEND_EXHAUSTED, RECONCILIATION_REQUIRED,
        FINAL_OUTCOME, MANUAL_INTERVENTION, VALIDATION_ERROR, IDEMPOTENCY_CONFLICT, GATE_DENIED, STALE_GENERATION,
        AWAIT_VERIFIED_EVIDENCE
    }

    public record Slot(Action action, Instant dueAt) {
        public Slot {
            Objects.requireNonNull(action);
            Objects.requireNonNull(dueAt);
        }
    }

    /**
     * Counts are actual starts, including a timed-out query. Non-payment query starts are separate
     * from the D-04 phase counts. The snapshot belongs to a single intent. A started slot is
     * supplied with its original scheduled timestamp. Background starts are outside main counts.
     */
    public record State(String policyVersion, int sends, int otherQueries, int fastQueries, int slowQueries,
                        Instant unknownSince) {
        public State {
            Objects.requireNonNull(policyVersion);
            if (sends < 0 || sends > MAIN_SEND_LIMIT || otherQueries < 0
                    || fastQueries < 0 || fastQueries > FAST_QUERY_LIMIT
                    || slowQueries < 0 || slowQueries > SLOW_QUERY_LIMIT) {
                throw new IllegalArgumentException("Invalid main attempt counts");
            }
            if ((fastQueries > 0 || slowQueries > 0) && unknownSince == null) {
                throw new IllegalArgumentException("Payment query counts require unknownSince");
            }
        }
    }

    /** An absent slot means the policy has no automatic action to schedule. */
    public record Decision(Reason reason, Slot slot, Instant unknownSince) {
        public boolean dueAt(Instant now) {
            return slot != null && !now.isBefore(slot.dueAt());
        }

        public boolean alert() {
            return switch (reason) {
                case MAIN_SEND_EXHAUSTED, RECONCILIATION_REQUIRED, MANUAL_INTERVENTION,
                        AWAIT_VERIFIED_EVIDENCE -> true;
                default -> false;
            };
        }
    }

    private final OrderRetryPolicyConfig config;

    public OrderRetryPolicy(OrderRetryPolicyConfig config) {
        this.config = Objects.requireNonNull(config);
    }

    /**
     * Plans after an observation. Pass the consumed slot for a query response or timeout.
     * The caller persists the returned slot and accounts for starts at its execution boundary.
     */
    public Decision after(Operation operation, State state, Observation observation,
                          Slot started, Instant now, Duration journalJitter) {
        validate(operation, state, now);
        validateStarted(operation, started, now);
        if (observation == Observation.QUERY_TIMEOUT && !isQuery(started)) {
            throw new IllegalArgumentException("A query timeout requires a started query slot");
        }
        Objects.requireNonNull(journalJitter);
        if (journalJitter.isNegative() || journalJitter.compareTo(config.maxJournalJitter()) > 0) {
            throw new IllegalArgumentException("Jitter exceeds its configured bound");
        }

        return switch (observation) {
            case SUCCEEDED -> stop(Reason.FINAL_OUTCOME, state);
            case FAILED -> stop(operation == Operation.REFUND ? Reason.MANUAL_INTERVENTION : Reason.FINAL_OUTCOME, state);
            case VALIDATION_ERROR -> stop(Reason.VALIDATION_ERROR, state);
            case IDEMPOTENCY_CONFLICT -> stop(Reason.IDEMPOTENCY_CONFLICT, state);
            case GATE_DENIED -> stop(Reason.GATE_DENIED, state);
            case STALE_GENERATION -> stop(Reason.STALE_GENERATION, state);
            case INITIAL -> state.sends() == 0 && state.otherQueries() == 0 && state.unknownSince() == null && started == null
                    ? schedule(Reason.INITIAL, Action.SEND, now, null)
                    : stop(Reason.AWAIT_VERIFIED_EVIDENCE, state);
            case TRANSIENT_RESEND_ELIGIBLE -> state.unknownSince() != null || isQuery(started)
                    ? unresolved(operation, state, started, now)
                    : retry(operation, state, started, now, journalJitter);
            case VERIFIED_RESEND_ELIGIBLE -> verifiedResend(operation, state, started, now);
            case UNKNOWN, IN_PROGRESS, QUERY_TIMEOUT -> unresolved(operation, state, started, now);
        };
    }

    /**
     * Resumes a persisted decision. Ordinary slots retain the stored due time. Payment slots are
     * checked against their phase, the current window and the budget. Missed payment main slots
     * advance to the next eligible grid position without consuming an attempt.
     */
    public Decision resume(Operation operation, State state, Decision persisted, Instant now) {
        validate(operation, state, now);
        if (!Objects.equals(state.unknownSince(), persisted.unknownSince())) {
            throw new IllegalArgumentException("Persisted decision does not match the reconciliation anchor");
        }
        Slot slot = persisted.slot();
        if (slot == null || !isPaymentMain(slot.action())) {
            return persisted;
        }
        if (!operation.payment() || state.unknownSince() == null) {
            throw new IllegalArgumentException("Payment main slot requires a payment reconciliation state");
        }

        Instant anchor = state.unknownSince();
        Instant phaseEnd = fastEnd(anchor);
        Instant windowEnd = windowEnd(anchor);
        if (now.isAfter(windowEnd) || (now.equals(windowEnd) && !slot.dueAt().equals(windowEnd))) {
            return paymentBackground(anchor, null, now);
        }
        boolean fast = slot.action() == Action.PAYMENT_FAST_QUERY;
        Instant start = fast ? anchor : phaseEnd;
        Instant end = fast ? phaseEnd : windowEnd;
        Duration interval = fast ? config.paymentFastPoll() : config.paymentSlowPoll();
        int used = fast ? state.fastQueries() : state.slowQueries();
        int limit = fast ? FAST_QUERY_LIMIT : SLOW_QUERY_LIMIT;
        Duration offset = Duration.between(start, slot.dueAt());
        if (!slot.dueAt().isAfter(start) || slot.dueAt().isAfter(end)
                || !offset.equals(interval.multipliedBy(offset.dividedBy(interval)))) {
            throw new IllegalArgumentException("Persisted payment slot is outside its configured phase grid");
        }
        if (used < limit && !now.isAfter(slot.dueAt())) {
            return persisted;
        }
        return nextPayment(state, anchor, null, now);
    }

    private Decision retry(Operation operation, State state, Slot started, Instant now, Duration jitter) {
        if (state.sends() == 0) {
            return stop(Reason.AWAIT_VERIFIED_EVIDENCE, state);
        }
        if (state.sends() == MAIN_SEND_LIMIT) {
            return switch (operation) {
                case RESERVE, CAPTURE -> schedule(Reason.MAIN_SEND_EXHAUSTED, Action.QUERY_EFFECT, now, null);
                case RELEASE, REFUND -> backgroundSend(started, now);
                case CANCEL, COMMIT, UNDO_COMMIT, CLOSURE -> schedule(Reason.MAIN_SEND_EXHAUSTED,
                        Action.BACKGROUND_QUERY, now.plus(config.journalPoll()), null);
            };
        }
        Instant due = now.plus(config.sendBackoff().get(state.sends() - 1));
        if (operation.requiresJournalBeforeResend()) {
            return schedule(Reason.ELIGIBLE_RESEND, Action.QUERY_BEFORE_RESEND, due.plus(jitter), null);
        }
        return schedule(Reason.ELIGIBLE_RESEND, Action.SEND, due, null);
    }

    private Decision backgroundSend(Slot started, Instant now) {
        Instant position = started != null && started.action() == Action.BACKGROUND_SEND ? started.dueAt() : now;
        return schedule(Reason.MAIN_SEND_EXHAUSTED, Action.BACKGROUND_SEND,
                nextSlot(position, config.compensationRetry(), now), null);
    }

    private Decision verifiedResend(Operation operation, State state, Slot started, Instant now) {
        if (!isQuery(started) || state.sends() == 0) {
            return stop(Reason.AWAIT_VERIFIED_EVIDENCE, state);
        }
        if (operation.payment() && state.unknownSince() != null) {
            return unresolved(operation, state, started, now);
        }
        if (state.sends() == MAIN_SEND_LIMIT) {
            return switch (operation) {
                case RELEASE, REFUND -> backgroundSend(started, now);
                case CAPTURE -> stop(Reason.AWAIT_VERIFIED_EVIDENCE, state);
                default -> unresolved(operation, state, started, now);
            };
        }
        // The journal preflight for a known transient error already waited for backoff.
        Instant due = started.action() == Action.QUERY_BEFORE_RESEND ? now
                : now.plus(config.sendBackoff().get(state.sends() - 1));
        return schedule(Reason.ELIGIBLE_RESEND, Action.SEND, due, null);
    }

    private Decision unresolved(Operation operation, State state, Slot started, Instant now) {
        Instant anchor = state.unknownSince() == null ? now : state.unknownSince();
        if (operation.payment()) {
            if (started != null && started.action() == Action.BACKGROUND_QUERY) {
                return paymentBackground(anchor, started, now);
            }
            return nextPayment(state, anchor, started, now);
        }
        if (!isQuery(started)) {
            return schedule(Reason.EFFECT_UNRESOLVED, Action.QUERY_EFFECT, now, anchor);
        }
        if (operation == Operation.RESERVE || operation.requiresJournalBeforeResend()) {
            Duration interval = operation == Operation.RESERVE ? config.reservePoll() : config.journalPoll();
            return schedule(state.sends() == MAIN_SEND_LIMIT ? Reason.MAIN_SEND_EXHAUSTED : Reason.EFFECT_UNRESOLVED,
                    Action.BACKGROUND_QUERY, nextSlot(started.dueAt(), interval, now), anchor);
        }
        return new Decision(Reason.AWAIT_VERIFIED_EVIDENCE, null, anchor);
    }

    private Decision nextPayment(State state, Instant anchor, Slot started, Instant now) {
        Instant fastEnd = fastEnd(anchor);
        Instant windowEnd = windowEnd(anchor);
        if (state.fastQueries() < FAST_QUERY_LIMIT && now.isBefore(fastEnd)) {
            Instant position = phasePosition(started, Action.PAYMENT_FAST_QUERY, anchor);
            return schedule(Reason.EFFECT_UNRESOLVED, Action.PAYMENT_FAST_QUERY,
                    nextSlot(position, config.paymentFastPoll(), now), anchor);
        }
        if (state.slowQueries() < SLOW_QUERY_LIMIT && now.isBefore(windowEnd)) {
            Instant position = phasePosition(started, Action.PAYMENT_SLOW_QUERY, fastEnd);
            return schedule(Reason.EFFECT_UNRESOLVED, Action.PAYMENT_SLOW_QUERY,
                    nextSlot(position, config.paymentSlowPoll(), now), anchor);
        }
        return paymentBackground(anchor, null, now);
    }

    private static Instant phasePosition(Slot started, Action phase, Instant phaseStart) {
        return started != null && started.action() == phase ? started.dueAt() : phaseStart;
    }

    private Decision paymentBackground(Instant anchor, Slot started, Instant now) {
        Instant position = started == null ? now : started.dueAt();
        return schedule(Reason.RECONCILIATION_REQUIRED, Action.BACKGROUND_QUERY,
                nextSlot(position, config.paymentBackgroundPoll(), now), anchor);
    }

    private Instant fastEnd(Instant anchor) {
        return anchor.plus(config.paymentFastPoll().multipliedBy(FAST_QUERY_LIMIT));
    }

    private Instant windowEnd(Instant anchor) {
        return fastEnd(anchor).plus(config.paymentSlowPoll().multipliedBy(SLOW_QUERY_LIMIT));
    }

    /** First grid position strictly after now, with no replay of skipped positions. */
    private static Instant nextSlot(Instant anchor, Duration interval, Instant now) {
        if (now.isBefore(anchor)) {
            return anchor.plus(interval);
        }
        long slotsElapsed = Duration.between(anchor, now).dividedBy(interval);
        return anchor.plus(interval.multipliedBy(slotsElapsed + 1));
    }

    private void validate(Operation operation, State state, Instant now) {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(now);
        if (!config.version().equals(state.policyVersion())) {
            throw new IllegalArgumentException("Scheduling state requires its original policy version");
        }
        if ((!operation.payment() && (state.fastQueries() != 0 || state.slowQueries() != 0))
                || (state.unknownSince() != null && now.isBefore(state.unknownSince()))) {
            throw new IllegalArgumentException("Invalid reconciliation state for this operation and time");
        }
    }

    private static void validateStarted(Operation operation, Slot started, Instant now) {
        if (started == null) {
            return;
        }
        if (now.isBefore(started.dueAt())) {
            throw new IllegalArgumentException("A started slot must already have been due");
        }
        if ((isPaymentMain(started.action()) && !operation.payment())
                || (started.action() == Action.QUERY_BEFORE_RESEND && !operation.requiresJournalBeforeResend())) {
            throw new IllegalArgumentException("Started query slot does not apply to the operation");
        }
    }

    private static boolean isPaymentMain(Action action) {
        return action == Action.PAYMENT_FAST_QUERY || action == Action.PAYMENT_SLOW_QUERY;
    }

    private static boolean isQuery(Slot slot) {
        return slot != null && switch (slot.action()) {
            case QUERY_BEFORE_RESEND, QUERY_EFFECT, PAYMENT_FAST_QUERY, PAYMENT_SLOW_QUERY, BACKGROUND_QUERY -> true;
            default -> false;
        };
    }

    private static Decision schedule(Reason reason, Action action, Instant dueAt, Instant unknownSince) {
        return new Decision(reason, new Slot(action, dueAt), unknownSince);
    }

    private static Decision stop(Reason reason, State state) {
        return new Decision(reason, null, state.unknownSince());
    }
}
