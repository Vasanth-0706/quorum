package com.quorum.attendanceservice.config;

import com.quorum.attendanceservice.service.CorrectionPublisher;
import com.quorum.attendanceservice.service.WriteLock;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** At startup, publishes the corrections that were saved before correction-events existed. */
@Component
public class CorrectionBackfill implements ApplicationRunner {

    private final CorrectionPublisher publisher;
    private final WriteLock lock;

    public CorrectionBackfill(CorrectionPublisher publisher, WriteLock lock) {
        this.publisher = publisher;
        this.lock = lock;
    }

    @Override
    public void run(ApplicationArguments args) {
        lock.call(publisher::publishMissing);
    }
}
