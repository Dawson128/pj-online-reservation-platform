package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.application.WholeClaimCoordinator;
import cn.edu.campus.reservation.g4.domain.model.ClaimState;
import cn.edu.campus.reservation.g4.domain.model.SourceType;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.ClaimRecord;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.OperationResultRow;
import cn.edu.campus.reservation.g4.persistence.ResourceWriteRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ClaimOperationControllerTest {
    private static final UUID OPERATION=UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID SOURCE=UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID ROOM=UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID CLAIM=UUID.fromString("44444444-4444-4444-8444-444444444444");
    private ResourceWriteRepository writes;
    private WholeClaimCoordinator coordinator;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        writes=mock(ResourceWriteRepository.class);
        coordinator=mock(WholeClaimCoordinator.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<WholeClaimCoordinator> wholes=mock(ObjectProvider.class);
        when(wholes.getIfAvailable()).thenReturn(coordinator);
        var reads=mock(cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository.class);
        var history=new cn.edu.campus.reservation.g4.persistence.ResourceRows.HistoryRow(UUID.randomUUID(),ClaimState.ACTIVE,
                Instant.parse("2026-12-01T00:00:00Z"),Instant.parse("2026-12-01T00:00:00Z"),"原开始原因",OPERATION,UUID.randomUUID(),2L);
        when(reads.readRecentHistory(java.util.List.of(CLAIM),100)).thenReturn(Map.of(CLAIM,java.util.List.of(history)));
        mvc=MockMvcBuilders.standaloneSetup(new ClaimOperationController(writes,wholes,JsonMapper.builder().build(),reads))
                .setControllerAdvice(new G4ExceptionHandler())
                .build();
    }

    @Test
    void g3ReadsOriginalRepairAdjudication() throws Exception {
        Instant at=Instant.parse("2026-12-01T00:00:00Z");
        when(writes.findOperationResult(OPERATION)).thenReturn(Optional.of(new OperationResultRow(
                OPERATION,SourceType.REPAIR,SOURCE,ROOM,"digest","APPLIED",ClaimState.ACTIVE,2L,at,null,null,null)));
        var claim=new ClaimRecord(CLAIM,2L,ROOM,null,SourceType.REPAIR,SOURCE,at,null,ClaimState.ACTIVE,at,null,"开始维修",null,2L,OPERATION);
        when(writes.findClaim(SourceType.REPAIR,SOURCE)).thenReturn(Optional.of(claim));
        when(coordinator.result(claim)).thenReturn(Map.of("state","ACTIVE","claimId",CLAIM.toString(),"effectiveAt","2026-12-01T08:00:00.000+08:00"));
        mvc.perform(get("/internal/operations/{id}",OPERATION).requestAttr("g4.caller","G3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("APPLIED"))
                .andExpect(jsonPath("$.data.result.state").value("ACTIVE"));
    }

    @Test
    void laterReleaseDoesNotRewriteTheOriginalStartResult() throws Exception {
        Instant started=Instant.parse("2026-12-01T00:00:00Z");
        Instant released=Instant.parse("2026-12-01T01:00:00Z");
        when(writes.findOperationResult(OPERATION)).thenReturn(Optional.of(new OperationResultRow(
                OPERATION,SourceType.REPAIR,SOURCE,ROOM,"digest","APPLIED",ClaimState.ACTIVE,1L,started,null,null,null)));
        var claim=new ClaimRecord(CLAIM,3L,ROOM,null,SourceType.REPAIR,SOURCE,started,released,ClaimState.RELEASED,released,released,"开始维修","验收释放",3L,UUID.randomUUID());
        when(writes.findClaim(SourceType.REPAIR,SOURCE)).thenReturn(Optional.of(claim));
        mvc.perform(get("/internal/operations/{id}",OPERATION).requestAttr("g4.caller","G3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.kind").value("APPLIED"))
                .andExpect(jsonPath("$.data.result.state").value("ACTIVE"))
                .andExpect(jsonPath("$.data.result.resultVersion").value("2"))
                .andExpect(jsonPath("$.data.result.reason").value("原开始原因"));
    }

    @Test
    void g2CannotReadRepairOperations() throws Exception {
        when(writes.findOperationResult(OPERATION)).thenReturn(Optional.of(new OperationResultRow(
                OPERATION,SourceType.REPAIR,SOURCE,ROOM,"digest","APPLIED",ClaimState.ACTIVE,2L,Instant.parse("2026-12-01T00:00:00Z"),null,null,null)));
        mvc.perform(get("/internal/operations/{id}",OPERATION).requestAttr("g4.caller","G2"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void unknownOperationIsNotReleaseEvidence() throws Exception {
        when(writes.findOperationResult(OPERATION)).thenReturn(Optional.empty());
        mvc.perform(get("/internal/operations/{id}",OPERATION).requestAttr("g4.caller","G3"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }
}
