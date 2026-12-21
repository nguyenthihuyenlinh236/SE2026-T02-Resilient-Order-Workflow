package com.example.orderworkflow.order.repository;

import java.io.IOException;

/** No live adapter. A response (including 200) carries no verified Evidence authority. */
@FunctionalInterface
public interface ReleaseOwnerTransport {
    int invoke(ReleaseCompensationCaller.CommittedReleaseSend send) throws IOException;
}
