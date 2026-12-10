package com.example.orderworkflow.notification.worker;

import java.util.UUID;

interface NotificationProvider {
    enum State { SENT, ABSENT, UNKNOWN, RETRYABLE_FAILURE, FAILED }

    record Result(State state, UUID receipt) {
        public Result {
            if ((state == State.SENT) != (receipt != null)) {
                throw new IllegalArgumentException("Only a confirmed receipt can report SENT");
            }
        }
    }

    Result send(String notificationId, String snapshot);

    Result query(String notificationId, String snapshot);
}
