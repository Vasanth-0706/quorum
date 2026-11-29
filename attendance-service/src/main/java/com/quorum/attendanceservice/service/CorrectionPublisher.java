package com.quorum.attendanceservice.service;

import com.quorum.attendanceservice.config.Topics;
import com.quorum.attendanceservice.entity.AttendanceMark;
import com.quorum.attendanceservice.entity.AttendanceMark.Source;
import com.quorum.attendanceservice.entity.Correction;
import com.quorum.attendanceservice.event.AttendanceCorrectedEvent;
import com.quorum.attendanceservice.event.EventTypes;
import com.quorum.attendanceservice.repository.AttendanceMarkRepository;
import com.quorum.attendanceservice.repository.CorrectionRepository;
import com.quorum.attendanceservice.repository.SessionViewRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

/** Queues ATTENDANCE_CORRECTED in the outbox, so checkin-service's sheet shows corrections too. */
@Service
public class CorrectionPublisher {

    private static final Logger log = LoggerFactory.getLogger(CorrectionPublisher.class);
    private static final DateTimeFormatter ISO_UTC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")
            .withZone(ZoneOffset.UTC);

    private final AttendanceMarkRepository marks;
    private final CorrectionRepository corrections;
    private final SessionViewRepository sessions;
    private final OutboxService outbox;
    private final Clock clock;

    public CorrectionPublisher(AttendanceMarkRepository marks, CorrectionRepository corrections,
                               SessionViewRepository sessions, OutboxService outbox, Clock clock) {
        this.marks = marks;
        this.corrections = corrections;
        this.sessions = sessions;
        this.outbox = outbox;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void publish(Correction c) {
        long roundId = sessions.findById(c.getSessionId()).orElseThrow().getRoundId();
        String afterMarkId = marks
                .findFirstBySessionIdAndStudentIdAndSourceNotAndVersionLessThanOrderByVersionDesc(
                        c.getSessionId(), c.getStudentId(), Source.CORRECTION, c.getMarkVersion())
                .map(AttendanceMark::getMarkId)
                .orElse(null);
        String eventId = UUID.randomUUID().toString();
        outbox.append(Topics.CORRECTION_EVENTS, String.valueOf(c.getSessionId()), EventTypes.ATTENDANCE_CORRECTED,
                new AttendanceCorrectedEvent(eventId, EventTypes.ATTENDANCE_CORRECTED, EventTypes.SCHEMA_VERSION,
                        iso(clock.instant()), c.getSessionId(), roundId, c.getStudentId(), c.isNewPresent(),
                        Source.CORRECTION.name(), c.getActorId(), iso(c.getCorrectedAt()), c.getMarkId(),
                        c.getMarkVersion(), afterMarkId));
        c.setEventId(eventId);
    }

    /** Corrections saved before this event existed. They have no eventId yet; oldest first. */
    @Transactional
    public int publishMissing() {
        List<Correction> missing = corrections.findByEventIdIsNullOrderByIdAsc();
        missing.forEach(this::publish);
        if (!missing.isEmpty()) {
            log.info("Queued {} earlier corrections for {}", missing.size(), Topics.CORRECTION_EVENTS);
        }
        return missing.size();
    }

    private static String iso(Instant i) {
        return ISO_UTC.format(i);
    }
}
