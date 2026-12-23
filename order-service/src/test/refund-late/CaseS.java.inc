    @Autowired org.springframework.transaction.PlatformTransactionManager manager;

    private void count(int expected, String from, Object... args) {
        assertEquals(expected,jdbc.queryForObject("SELECT count(*) FROM " + from,Integer.class,args),from);
    }

    private void checkCase(String order, UUID saga, UUID attempt, Owner owner,
            JdbcTemplate inventory, JdbcTemplate payment) throws Exception {
        var capture = proof(payment,"CAPTURE");
        assertEquals("SUCCEEDED",capture.required("status").asText());
        assertEquals(1,capture.required("resourceVersion").asInt());
        assertNotNull(journalId(payment,"CAPTURE",attempt,capture));
        assertEquals(1,payment.queryForObject("""
                SELECT count(*) FROM payment_ledger WHERE direction='DEBIT' AND status='POSTED'
                    AND amount=100 AND currency='VND' AND attempt_id=?
                """,Integer.class,attempt));
        assertEquals(400,payment.queryForObject("SELECT balance FROM mock_accounts",Integer.class));
        count(1,"payment_obligations WHERE current_attempt_id=? AND successful_attempt_id IS NULL",attempt);
        count(0,"verified_evidence WHERE operation='CAPTURE'");
        count(1,"gate_invocations WHERE intent_id=? AND decision='ACCEPTED'",
                UUID.fromString(capture.required("intentId").asText()));
        assertEquals(1,jdbc.update("UPDATE orders SET expire_at=clock_timestamp() WHERE order_id=?",order));
        var tx = new org.springframework.transaction.support.TransactionTemplate(manager);
        tx.executeWithoutResult(t -> {
            var locked = persistence.lock(order).orElseThrow();
            assertTrue(locked.owns(owner.token(),owner.generation()));
            assertEquals("SUCCESS",locked.branch());
            assertTrue(locked.claimable());
            count(1,"orders WHERE status='PENDING' AND expire_at<=?",locked.now());
            assertEquals(SagaPersistenceRepository.CaptureResolution.UNKNOWN,persistence.captureResolution(saga));
        });
        if (Boolean.getBoolean("case.guard")) {
            guard(order,saga,owner,inventory);
        } else {
            recover(order,saga,attempt,inventory,payment,capture);
        }
    }

    private void guard(String order, UUID saga, Owner owner, JdbcTemplate inventory) throws Exception {
        assertNull(machine.claimExpired(order,owner.token(),owner.generation()));
        count(1,"orders WHERE status='PENDING'");
        signal("SEND");
        waitEvidence(order,"CAPTURE");
        var evidence = jdbc.queryForObject("SELECT evidence_id FROM verified_evidence WHERE operation='CAPTURE'",UUID.class);
        assertTrue(persistence.applyCaptureEvidence(order,owner.token(),owner.generation(),evidence));
        var expiry = machine.claimExpired(order,owner.token(),owner.generation());
        assertNotNull(expiry);
        var coordinator = beans.getBean(com.example.orderworkflow.order.service.CompensationIntentCoordinator.class);
        var intent = coordinator.materialize(order,expiry.token(),expiry.generation()).createdIntent();
        if ("REFUND".equals(intent.operation())) {
            intent = coordinator.materialize(order,expiry.token(),expiry.generation()).createdIntent();
        }
        assertEquals("RELEASE",intent.operation());
        UUID step = jdbc.queryForObject("SELECT step_id FROM saga_steps WHERE intent_id=?",UUID.class,intent.id());
        var scope = new ReleaseCompensationCaller.ReleaseScope(order,saga,step,intent.id(),intent.commandId(),
                intent.key(),intent.hash(),OrderStateRepository.ContinuationBranch.EXPIRY,
                new Owner(expiry.token(),expiry.generation()));
        var transport = new InventoryReleaseTransport(
                beans.getBean(com.example.orderworkflow.order.service.OwnerJournalProofProperties.class),
                HTTP.sslContext(),json);
        var caller = new ReleaseCompensationCaller(beans.getBean(DurableRetryRepository.class),send -> {
            assertEquals(200,transport.invoke(send));
            return 200;
        });
        caller.execute(caller.prepare(scope).orElseThrow());
        var version = inventory.queryForObject(
                "SELECT resource_version FROM inventory_journal_proof_history WHERE intent_id=?",Integer.class,intent.id());
        accept(call(request(INVENTORY_PORT,"/internal/v1/journal-proofs/"+intent.id()+"/versions/"+version
                +"?operation=RELEASE&commandId="+intent.commandId(),TO_INVENTORY).GET().build(),200),FROM_INVENTORY);
        var release = jdbc.queryForObject("SELECT evidence_id FROM verified_evidence WHERE operation='RELEASE'",UUID.class);
        assertTrue(beans.getBean(com.example.orderworkflow.order.service.InventoryCompensationProgress.class)
                .advance(order,expiry.token(),expiry.generation(),release));
        assertEquals(0,inventory.queryForObject("SELECT reserved_quantity FROM inventory",Integer.class));
        count(1,"saga_obligations WHERE status='OPEN'");
        count(1,"saga_obligations WHERE status='OPEN' AND type='PAYMENT_REFUND'");
        assertEquals(com.example.orderworkflow.order.service.OrderStateMachine.Transition.REJECTED,
                machine.expire(order,expiry.token(),expiry.generation()));
        count(1,"sagas WHERE claim_token=? AND lease_until>clock_timestamp()",expiry.token());
        count(1,"orders WHERE status='EXPIRING'");
        count(0,"outbox_events");
        System.out.println("AC07.3 guard UNKNOWN rejected; RELEASE verified; unrefunded Capture rejected");
    }

    // Historical GIVEN only. No production transition, Inventory closure or synthetic owner proof.
    private void historicalExpiry(String order, UUID saga) {
        new org.springframework.transaction.support.TransactionTemplate(manager).executeWithoutResult(t -> {
            var at = persistence.lock(order).orElseThrow().now();
            var version = jdbc.queryForObject("""
                    UPDATE orders SET status='EXPIRED',expired_at=?,terminal_at=?,updated_at=?,version=version+1
                    WHERE order_id=? AND status='PENDING' AND expire_at<=? RETURNING version
                    """,Long.class,at,at,at,order,at);
            assertEquals(1,jdbc.update("""
                    UPDATE sagas SET status='COMPLETED',branch='EXPIRY',current_operation=NULL,
                        forward_dispatch_open=false,claim_token=NULL,claimed_at=NULL,lease_until=NULL,
                        completed_at=?,updated_at=?,version=version+1 WHERE saga_id=? AND order_id=?
                    """,at,at,saga,order));
            // Reuse the v1 serializer solely to populate the historical Outbox row.
            var event = new OrderStateRepository.EventData("trace",null,at.toInstant(),null,version);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(machine,"terminalOutbox",order,
                    java.util.Optional.of(event),"EXPIRED","OrderExpired","expiredAt","order.expired.v1");
        });
        count(1,"orders WHERE status='EXPIRED'");
        count(1,"sagas WHERE status='COMPLETED' AND branch='EXPIRY' AND NOT forward_dispatch_open AND claim_token IS NULL");
        count(1,"outbox_events");
        count(1,"outbox_events WHERE event_type='OrderExpired' AND aggregate_id=?",order);
        count(0,"saga_steps WHERE operation='REFUND'");
        count(0,"saga_obligations WHERE type='PAYMENT_REFUND'");
    }

    private String digest(JdbcTemplate db, String... tables) throws Exception {
        var hash = java.security.MessageDigest.getInstance("SHA-256");
        for (String table : tables) {
            String rows = db.queryForObject("SELECT coalesce(jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)),"
                    + "'[]')::text FROM " + table + " x",String.class);
            hash.update(rows.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return java.util.HexFormat.of().formatHex(hash.digest());
    }

    private List<String> snapshot(JdbcTemplate inventory, JdbcTemplate payment) throws Exception {
        return List.of(digest(jdbc,"orders"),digest(jdbc,"outbox_events"),
                digest(inventory,"inventory","reservations","reservation_items","inventory_operations",
                        "inventory_journal_proof_history"),
                digest(payment,"(SELECT * FROM payment_journal_proof_history WHERE operation='CAPTURE')"),
                digest(payment,"(SELECT * FROM payment_ledger WHERE direction='DEBIT')"),
                digest(jdbc,"(SELECT intent_id,command_id,idempotency_key,payload_hash FROM saga_intents "
                        + "WHERE operation IN ('RESERVE','CAPTURE'))",
                        "(SELECT a.attempt_id,a.step_id FROM saga_attempts a JOIN saga_steps s USING(step_id) "
                        + "WHERE a.kind='SEND' AND s.operation IN ('RESERVE','CAPTURE'))"));
    }

    private void recover(String order, UUID saga, UUID attempt, JdbcTemplate inventory,
            JdbcTemplate payment, JsonNode capture) throws Exception {
        historicalExpiry(order,saga);
        count(1,"payment_obligations WHERE current_attempt_id=? AND successful_attempt_id IS NULL",attempt);
        count(0,"verified_evidence WHERE operation='CAPTURE'");
        count(2,"saga_attempts WHERE kind='SEND'");
        for (String op : List.of("RESERVE","CAPTURE")) {
            count(1,"saga_attempts JOIN saga_steps USING(step_id) WHERE kind='SEND' AND operation=?",op);
        }
        count(1,"saga_intents WHERE operation='CAPTURE' AND payment_attempt_id=? AND intent_id=? AND command_id=?",
                attempt,UUID.fromString(capture.required("intentId").asText()),
                UUID.fromString(capture.required("commandId").asText()));
        var baseline = snapshot(inventory,payment);
        var first = call(evidenceRequest(capture,TO_ORDER),202);
        assertEquals("ACCEPTED",first.required("disposition").asText());
        assertEquals(capture.required("evidenceId"),first.required("evidenceId"));
        var probe = new RefundProbe(beans,order);
        probe.admit(null);
        count(1,"sagas WHERE branch='LATE_REFUND' AND status='COMPENSATING'");
        var paymentId = capture.required("resourceId").asText();
        var key = "payment:refund:"+order+":"+paymentId+":v1";
        var obligation = jdbc.queryForObject("""
                SELECT obligation_id FROM saga_obligations WHERE type='PAYMENT_REFUND'
                    AND status='OPEN' AND related_entity_id=? AND saga_id=?
                """,UUID.class,paymentId,saga);
        var intent = jdbc.queryForObject("""
                SELECT intent_id FROM saga_intents WHERE operation='REFUND' AND idempotency_key=?
                    AND request_payload->>'reason'='LATE_CAPTURE' AND request_payload->>'paymentId'=?
                """,UUID.class,key,paymentId);
        // Second authenticated POST by the real sender after reopening, bound to the same journal.
        var journal = journalId(payment,"CAPTURE",attempt,capture);
        signal("SEND");
        delivered(payment,journal,"DUPLICATE");
        assertEquals(java.time.Instant.parse(first.required("receivedAt").asText()),payment.queryForObject(
                "SELECT receipt_received_at FROM payment_evidence_delivery WHERE journal_id=?",
                java.sql.Timestamp.class,journal).toInstant());
        assertEquals(first.required("evidenceId").asText(),payment.queryForObject(
                "SELECT evidence_id FROM payment_journal_proof_history WHERE journal_id=?",String.class,journal));
        count(1,"verified_evidence WHERE operation='CAPTURE' AND payload->'_envelope'->>'evidenceId'=?",
                first.required("evidenceId").asText());
        count(1,"payment_obligations WHERE current_attempt_id=? AND successful_attempt_id=?",attempt,attempt);
        var claim = persistence.initialClaim(order,Duration.ofSeconds(30)).orElseThrow();
        probe.admit(claim);
        probe.send();
        var refund = proof(payment,"REFUND");
        assertEquals("SUCCEEDED",refund.required("status").asText());
        assertEquals(2,refund.required("resourceVersion").asInt());
        assertEquals(key,refund.required("commandKey").asText());
        assertEquals(paymentId,refund.required("resourceId").asText());
        assertEquals(intent.toString(),refund.required("intentId").asText());
        count(1,"gate_invocations WHERE intent_id=? AND decision='ACCEPTED'",intent);
        count(1,"saga_obligations WHERE obligation_id=? AND status='OPEN'",obligation);
        count(0,"verified_evidence WHERE operation='REFUND'");
        signal("SEND");
        delivered(payment,journalId(payment,"REFUND",attempt,refund),"ACCEPTED");
        count(1,"verified_evidence WHERE operation='REFUND' AND payload->'_envelope'->>'evidenceId'=?",
                refund.required("evidenceId").asText());
        probe.admit(claim);
        count(1,"sagas WHERE branch='LATE_REFUND' AND status='COMPLETED'");
        count(1,"saga_obligations WHERE type='PAYMENT_REFUND'");
        count(1,"saga_obligations WHERE obligation_id=? AND status='CLOSED'",obligation);
        count(1,"saga_intents WHERE operation='REFUND'");
        count(1,"saga_steps WHERE intent_id=? AND status='SUCCEEDED' AND retry_reason='FINAL_OUTCOME' "
                + "AND retry_waiter IS NULL AND retry_in_flight IS NULL AND next_attempt_at IS NULL AND next_query_at IS NULL",intent);
        count(1,"payment_attempts");
        count(1,"payment_attempts WHERE attempt_id=?",attempt);
        count(1,"saga_attempts JOIN saga_steps USING(step_id) WHERE kind='SEND' AND intent_id=?",intent);
        assertEquals(1,payment.queryForObject("SELECT count(*) FROM payment_attempts",Integer.class));
        count(3,"saga_attempts WHERE kind='SEND'");
        assertEquals(2,payment.queryForObject("SELECT count(*) FROM payment_ledger",Integer.class));
        assertEquals(1,payment.queryForObject("""
                SELECT count(*) FROM payment_ledger WHERE direction='CREDIT' AND status='POSTED'
                    AND amount=100 AND currency='VND' AND refund_id=?
                """,Integer.class,refund.at("/result/refundId").asText()));
        assertEquals(500,payment.queryForObject("SELECT balance FROM mock_accounts",Integer.class));
        assertEquals(capture,proof(payment,"CAPTURE"));
        var after = snapshot(inventory,payment);
        assertEquals(baseline,after);
        System.out.println("AC07.3 before=after Order Outbox Inventory Capture debit forward="+after);
        System.out.println("AC07.3 ACCEPTED DUPLICATE LATE_REFUND CLOSED COMPLETED debit=100 credit=100 balance=500");
    }

    private void delivered(JdbcTemplate payment, UUID journal, String disposition) {
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(15)).until(() ->
                payment.queryForObject("""
                        SELECT count(*) FROM payment_evidence_delivery WHERE journal_id=? AND state='DELIVERED'
                            AND confirmation_source='POST' AND receipt_disposition=? AND attempt_count=1
                        """,Integer.class,journal,disposition)==1);
    }
