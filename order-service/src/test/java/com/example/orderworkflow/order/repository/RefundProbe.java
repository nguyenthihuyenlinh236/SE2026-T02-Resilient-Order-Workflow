package com.example.orderworkflow.order.repository;

import java.util.UUID;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import static org.assertj.core.api.Assertions.assertThat;

public class RefundProbe {
    private final RefundCaller caller;
    private final RefundTransport transport;
    private final String order;
    private RefundCaller.Work work;

    public RefundProbe(AutowireCapableBeanFactory beans, String order) {
        caller=beans.createBean(RefundCaller.class);
        transport=beans.createBean(RefundTransport.class);
        this.order=order;
    }

    public void admit(SagaPersistenceRepository.Claim owner) {
        UUID cursor=null;
        var fence=caller.fence();
        do {
            var page=caller.page(cursor,fence);
            for (var c:page) {
                cursor=c.saga();
                if (order.equals(c.order())) {
                    if (c.lateProof()!=null) {
                        assertThat(caller.admit(c,null,null)).isNull();
                        return;
                    }
                    work=caller.admit(c,new DurableRetryRepository.Owner(owner.token(),owner.generation()),work==null ? null : work.waiting());
                    assertThat(work).isNotNull();
                    return;
                }
            }
            if (page.size()<32) break;
        } while (true);
        throw new AssertionError("Missing refund candidate");
    }

    public org.springframework.context.SmartLifecycle worker() {
        return new RefundWorker(caller,transport);
    }

    public void send() {
        assertThat(work.started().action().name()).isEqualTo("SEND");
        caller.execute(work,transport);
    }
}
