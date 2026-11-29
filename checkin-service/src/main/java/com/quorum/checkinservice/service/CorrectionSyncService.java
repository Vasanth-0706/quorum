package com.quorum.checkinservice.service;

import com.quorum.checkinservice.entity.Mark;
import com.quorum.checkinservice.event.EventFields;
import com.quorum.checkinservice.event.InvalidEventException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Optional;

/**
 * correction-events ATTENDANCE_CORRECTED → the next mark version (source CORRECTION), so the sheet
 * shows it. It is not published on checkin-events: attendance-service made it and already has it.
 *
 * <p>The two services number versions separately, so local versions are not compared with
 * {@code markVersion}. A correction is ignored when it is
 * <ul>
 *   <li>older: a correction with the same or a higher markVersion is already stored, or</li>
 *   <li>overtaken: a check-in mark exists that is newer than {@code afterMarkId}, the last check-in
 *       mark attendance-service had when it corrected. That mark reaches attendance-service after
 *       the correction and becomes its latest version there too, so both services agree.</li>
 * </ul>
 */
@Service
public class CorrectionSyncService {

    private static final Logger log = LoggerFactory.getLogger(CorrectionSyncService.class);

    private final MarkService marks;

    public CorrectionSyncService(MarkService marks) {
        this.marks = marks;
    }

    /** @return true if the correction is now the latest mark */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean apply(JsonNode e) {
        long sessionId = EventFields.id(e, "sessionId");
        long roundId = EventFields.id(e, "roundId");
        String studentId = EventFields.studentId(e, "studentId");
        boolean present = EventFields.bool(e, "present");
        String markedBy = EventFields.text(e, "markedBy", 64);
        Instant markedAt = EventFields.instant(e, "markedAt");
        String markId = EventFields.text(e, "markId", Mark.MARK_ID_LENGTH);
        int version = EventFields.integer(e, "markVersion");
        if (version < 1) {
            throw new InvalidEventException("markVersion must be 1 or more");
        }
        String afterMarkId = EventFields.optionalText(e, "afterMarkId");

        int stored = marks.latestCorrectionVersion(sessionId, studentId);
        if (marks.exists(markId) || version <= stored) {
            log.info("Correction version {} of {} in session {} ignored: version {} is already stored",
                    version, studentId, sessionId, stored);
            return false;
        }
        if (overtaken(sessionId, studentId, afterMarkId)) {
            log.info("Correction version {} of {} in session {} ignored: a newer check-in mark exists",
                    version, studentId, sessionId);
            return false;
        }
        marks.recordCorrection(markId, sessionId, roundId, studentId, present, markedBy, markedAt, version);
        log.info("Correction version {} of {} in session {} by {}: {}", version, studentId, sessionId, markedBy,
                present ? "present" : "absent");
        return true;
    }

    private boolean overtaken(long sessionId, String studentId, String afterMarkId) {
        Optional<Mark> own = marks.latestOwn(sessionId, studentId);
        if (own.isEmpty() || own.get().getMarkId().equals(afterMarkId)) {
            return false;
        }
        if (afterMarkId == null) {
            return true;
        }
        // An id not stored here (attendance-service's TEMPORARY file bridge) cannot be ordered: apply
        return marks.find(afterMarkId).map(after -> after.getVersion() < own.get().getVersion()).orElse(false);
    }
}
