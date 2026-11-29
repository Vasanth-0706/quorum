package com.quorum.attendanceservice.event;

/**
 * correction-events, key = sessionId: one per correction. source is always CORRECTION. markVersion
 * counts every mark of the student in the session as attendance-service stored them; afterMarkId is
 * the last check-in mark stored before the correction, null when there was none. The reason stays here.
 */
public record AttendanceCorrectedEvent(
        String eventId,
        String eventType,
        int schemaVersion,
        String occurredAt,
        long sessionId,
        long roundId,
        String studentId,
        boolean present,
        String source,
        String markedBy,
        String markedAt,
        String markId,
        int markVersion,
        String afterMarkId) {
}
