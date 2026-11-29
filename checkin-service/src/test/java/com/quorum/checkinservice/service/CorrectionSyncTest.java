package com.quorum.checkinservice.service;

import com.quorum.checkinservice.MutableClock;
import com.quorum.checkinservice.TestDatabase;
import com.quorum.checkinservice.config.Topics;
import com.quorum.checkinservice.entity.Mark;
import com.quorum.checkinservice.entity.Mark.Source;
import com.quorum.checkinservice.event.InvalidEventException;
import com.quorum.checkinservice.repository.MarkRepository;
import com.quorum.checkinservice.repository.OutboxEventRepository;
import com.quorum.checkinservice.service.InboundEventHandler.Outcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * correction-events → the attendance sheet always shows the latest version of a mark. markVersion is
 * attendance-service's number and afterMarkId the last check-in mark it had seen, so both services
 * agree on which is latest even when a correction and a check-in mark cross in flight.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(MutableClock.Config.class)
class CorrectionSyncTest {

    static final String A = "9900000301";
    static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    MockMvc mvc;
    @Autowired
    InboundEventHandler handler;
    @Autowired
    MutableClock clock;
    @Autowired
    MarkRepository marks;
    @Autowired
    OutboxEventRepository outbox;
    @Autowired
    DeviceService devices;
    @Autowired
    CardService cards;

    @BeforeEach
    void setUp(@Autowired JdbcTemplate jdbc) {
        TestDatabase.wipe(jdbc);
        clock.setLocal(LocalDateTime.parse("2026-12-07T09:45"));
        session("SESSION_SCHEDULED", "SCHEDULED");
    }

    private Outcome send(String topic, String json) {
        return handler.handle(topic, JSON.readTree(json));
    }

    private void session(String type, String status) {
        send(Topics.DRIVE_EVENTS, """
                {"eventId":"%s","eventType":"%s","driveId":3,"roundId":7,"sessionId":41,"date":"2026-12-07",
                 "startTime":"09:30:00","endTime":"10:15:00","room":"Hall A","status":"%s"}"""
                .formatted(UUID.randomUUID(), type, status));
    }

    private void upload(String uploadId) {
        send(Topics.IMPORT_EVENTS, """
                {"eventId":"%s","eventType":"ATTENDANCE_UPLOADED","uploadId":"%s","sessionId":41,
                 "studentIds":["%s"],"uploadedAt":"2026-12-07T11:48:00"}""".formatted(UUID.randomUUID(), uploadId, A));
    }

    private Outcome correction(String eventId, int version, boolean present, String afterMarkId) {
        return send(Topics.CORRECTION_EVENTS, """
                {"eventId":"%s","eventType":"ATTENDANCE_CORRECTED","schemaVersion":1,
                 "occurredAt":"2026-12-07T04:20:00.000Z","sessionId":41,"roundId":7,"studentId":"%s","present":%s,
                 "source":"CORRECTION","markedBy":"coord-1","markedAt":"2026-12-07T04:20:%02d.000Z",
                 "markId":"CORRECTION-%s","markVersion":%d,"afterMarkId":%s}""".formatted(eventId, A, present, version,
                UUID.randomUUID(), version, afterMarkId == null ? "null" : "\"" + afterMarkId + "\""));
    }

    private Outcome correction(int version, boolean present, String afterMarkId) {
        return correction(UUID.randomUUID().toString(), version, present, afterMarkId);
    }

    private ResultActions manual(boolean present) throws Exception {
        return mvc.perform(post("/sessions/41/marks").header("X-User-Id", "coord-2").header("X-User-Role", "COORDINATOR")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"studentId\":\"%s\",\"present\":%s}".formatted(A, present)));
    }

    private ResultActions tap() throws Exception {
        String key = devices.register("R-" + UUID.randomUUID().toString().substring(0, 8), "Hall A", "dir-1").apiKey();
        cards.enrol(A, "04A31B2C", "coord-1");
        return mvc.perform(post("/checkins/tap").header("X-Device-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"cardUid\":\"04A31B2C\"}")).andExpect(status().isOk());
    }

    private List<Mark> versions() {
        return marks.findBySessionIdOrderByStudentIdAscVersionDesc(41L);
    }

    private Mark latest() {
        return versions().get(0);
    }

    private void sheetShows(String status, String source, int present, int absent) throws Exception {
        mvc.perform(get("/sessions/41/attendance-sheet"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.students[0].studentId").value(A))
                .andExpect(jsonPath("$.students[0].status").value(status))
                .andExpect(jsonPath("$.students[0].source").value(source))
                .andExpect(jsonPath("$.counts.present").value(present))
                .andExpect(jsonPath("$.counts.absent").value(absent));
    }

    @Test
    void correctionOfAFileMarkShowsOnTheSheetAndIsNotPublishedBack() throws Exception {
        upload("u-1");
        sheetShows("PRESENT", "FILE", 1, 0);
        long published = outbox.count();

        assertThat(correction(2, false, latest().getMarkId())).isEqualTo(Outcome.APPLIED);

        sheetShows("ABSENT", "CORRECTION", 0, 1);
        mvc.perform(get("/sessions/41/attendance-sheet"))
                .andExpect(jsonPath("$.students[0].markedBy").value("coord-1"))
                .andExpect(jsonPath("$.students[0].markedAt").value("2026-12-07T04:20:02Z"));
        assertThat(outbox.count()).as("attendance-service already has it").isEqualTo(published);
        assertThat(versions()).extracting(Mark::getSource).containsExactly(Source.CORRECTION, Source.FILE);
    }

    @Test
    void absentThenBackToPresent() throws Exception {
        upload("u-1");
        String file = latest().getMarkId();
        correction(2, false, file);
        correction(3, true, file);
        sheetShows("PRESENT", "CORRECTION", 1, 0);
        assertThat(versions()).hasSize(3);
    }

    @Test
    void theSameEventIdIsAppliedOnce() {
        upload("u-1");
        String file = latest().getMarkId();
        assertThat(correction("e-1", 2, false, file)).isEqualTo(Outcome.APPLIED);
        assertThat(correction("e-1", 2, false, file)).isEqualTo(Outcome.DUPLICATE);
        assertThat(versions()).hasSize(2);
    }

    @Test
    void anOlderOrEqualVersionArrivingLateIsIgnored() throws Exception {
        upload("u-1");
        String file = latest().getMarkId();
        correction(4, false, file);
        correction(3, true, file);
        correction(4, true, file);
        sheetShows("ABSENT", "CORRECTION", 0, 1);
        assertThat(versions()).hasSize(2);
    }

    @Test
    void aMarkMadeAfterTheCorrectionIsTheLatest() throws Exception {
        upload("u-1");
        correction(2, false, latest().getMarkId());
        manual(true).andExpect(status().isCreated()).andExpect(jsonPath("$.source").value("MANUAL"));
        sheetShows("PRESENT", "MANUAL", 1, 0);
        correction(4, false, latest().getMarkId());
        sheetShows("ABSENT", "CORRECTION", 0, 1);
    }

    /** The click was not yet at attendance-service when it corrected; there it becomes version 3. */
    @Test
    void aMarkThatCrossedTheCorrectionInFlightStaysLatest() throws Exception {
        upload("u-1");
        String file = latest().getMarkId();
        manual(false).andExpect(status().isCreated());
        correction(2, true, file);
        sheetShows("ABSENT", "MANUAL", 0, 1);
    }

    @Test
    void aCorrectionMadeBeforeAnyMarkArrivedDoesNotHideTheMark() throws Exception {
        upload("u-1");
        correction(1, false, null);
        sheetShows("PRESENT", "FILE", 1, 0);
    }

    @Test
    void aStudentWithNoMarkCanBeCorrected() throws Exception {
        correction(1, true, null);
        sheetShows("PRESENT", "CORRECTION", 1, 0);
    }

    @Test
    void clickingWhatTheCorrectionAlreadySaysStoresNothing() throws Exception {
        upload("u-1");
        correction(2, false, latest().getMarkId());
        manual(false).andExpect(status().isOk()).andExpect(jsonPath("$.source").value("CORRECTION"));
        assertThat(versions()).hasSize(2);
    }

    @Test
    void neitherATapNorAReuploadUndoesACorrectionOfAPresentStudent() throws Exception {
        upload("u-1");
        correction(2, false, latest().getMarkId());
        tap().andExpect(jsonPath("$.result").value("ALREADY_MARKED"));
        upload("u-2");
        sheetShows("ABSENT", "CORRECTION", 0, 1);
    }

    /** "Present if marked present at any time": someone never seen before may still tap in. */
    @Test
    void aFirstTapAfterACorrectionToAbsentCounts() throws Exception {
        correction(1, false, null);
        tap().andExpect(jsonPath("$.result").value("MARKED"));
        sheetShows("PRESENT", "RFID", 1, 0);
    }

    @Test
    void aCancelledSessionStillShowsItsCorrections() throws Exception {
        upload("u-1");
        session("SESSION_CANCELLED", "CANCELLED");
        correction(2, false, latest().getMarkId());
        sheetShows("ABSENT", "CORRECTION", 0, 1);
    }

    @Test
    void aBadCorrectionIsInvalidAndOtherTypesAreIgnored() {
        assertThatThrownBy(() -> correction(0, true, null)).isInstanceOf(InvalidEventException.class);
        assertThat(send(Topics.CORRECTION_EVENTS, "{\"eventId\":\"x\",\"eventType\":\"OTHER\"}")).isEqualTo(Outcome.IGNORED);
        assertThat(marks.count()).isZero();
    }
}
