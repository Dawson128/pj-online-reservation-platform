package cn.edu.campus.reservation.g4.api.http;

import cn.edu.campus.reservation.g4.api.ResourceFactsPort;
import cn.edu.campus.reservation.g4.domain.model.SocketType;
import cn.edu.campus.reservation.g4.persistence.ResourceQueryRepository;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.RoomRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatDetailRow;
import cn.edu.campus.reservation.g4.persistence.ResourceRows.SeatRow;
import cn.edu.campus.security.CampusPrincipal;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ApplicationResourceControllerTest {
    private static final UUID ROOM=UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID OTHER=UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID SEAT=UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final UUID ACTOR=UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final Instant NOW=Instant.parse("2026-12-01T00:00:00Z");
    private ResourceQueryRepository queries;
    private MockMvc mvc;
    private HttpServer identities;

    @BeforeEach
    void setUp() throws Exception {
        queries=mock(ResourceQueryRepository.class);
        identities=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        identities.createContext("/internal/auth/introspect",exchange->{
            String body="""
                {"data":{"userId":"%s","displayName":"报修人","deptId":"%s","accountVersion":"1","permissionVersion":"1",
                 "grants":[{"action":"workorder:report","scope":{"kind":"SCHOOL"}}],"mustChangePassword":false,
                 "expiresAt":"2030-01-01T00:00:00Z"},"traceId":"00000000-0000-4000-8000-000000000099"}
                """.formatted(ACTOR,ROOM);
            byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,bytes.length);
            exchange.getResponseBody().write(bytes);exchange.close();
        });
        identities.start();
        var env=new MockEnvironment().withProperty("G5_AUTH_BASE_URL","http://127.0.0.1:"+identities.getAddress().getPort())
                .withProperty("G5_AUTH_ALLOW_HTTP","true").withProperty("G5_SERVICE_G4_TOKEN","t".repeat(32));
        mvc=MockMvcBuilders.standaloneSetup(new ApplicationResourceController(mock(ResourceFactsPort.class),queries,env))
                .setControllerAdvice(new G4ExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(reporter(),null,List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        identities.stop(0);
    }

    @Test
    void reportableSeatsKeepOccupiedEnabledSeatsAndHideDisabledOnes() throws Exception {
        when(queries.findRoom(ROOM)).thenReturn(Optional.of(room(true)));
        when(queries.findSeats(ROOM)).thenReturn(List.of(
                new SeatRow(SEAT,ROOM,"A01",SocketType.NONE,true,null),
                new SeatRow(UUID.randomUUID(),ROOM,"A02",SocketType.NONE,false,null)));
        when(queries.findSeatDetail(SEAT)).thenReturn(Optional.of(detail(SEAT,ROOM,true)));
        mvc.perform(get("/api/m1/rooms/{id}/reportable-seats",ROOM).with(asReporter()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].code").value("A01"))
                .andExpect(jsonPath("$.data.items[0].reasons").isEmpty())
                .andExpect(jsonPath("$.data.items[0].allowedActions").isEmpty());
    }

    @Test
    void disabledRoomCannotBeReported() throws Exception {
        when(queries.findRoom(ROOM)).thenReturn(Optional.of(room(false)));
        mvc.perform(get("/api/m1/rooms/{id}/reportable-seats",ROOM).with(asReporter()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATE_CONFLICT"));
    }

    @Test
    void reportingMetadataRejectsSeatFromAnotherRoomWithoutLeakingIt() throws Exception {
        when(queries.findRoom(ROOM)).thenReturn(Optional.of(room(true)));
        when(queries.findSeatDetail(SEAT)).thenReturn(Optional.of(detail(SEAT,OTHER,true)));
        mvc.perform(get("/internal/seats/{id}/reporting-metadata",SEAT)
                        .header("X-Actor-Session","s".repeat(32))
                        .param("actorUserId",ACTOR.toString())
                        .param("expectedRoomId",ROOM.toString())
                        .param("purpose","REPORT"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SEAT_ROOM_MISMATCH"));
    }

    @Test
    void reportingMetadataReturnsRegistrationFacts() throws Exception {
        when(queries.findRoom(ROOM)).thenReturn(Optional.of(room(true)));
        when(queries.findSeatDetail(SEAT)).thenReturn(Optional.of(detail(SEAT,ROOM,true)));
        mvc.perform(get("/internal/seats/{id}/reporting-metadata",SEAT)
                        .header("X-Actor-Session","s".repeat(32))
                        .param("actorUserId",ACTOR.toString())
                        .param("expectedRoomId",ROOM.toString())
                        .param("purpose","REPORT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.seatId").value(SEAT.toString()))
                .andExpect(jsonPath("$.data.roomId").value(ROOM.toString()))
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.seatVersion").value("1"))
                .andExpect(jsonPath("$.data.roomVersion").value("3"));
    }

    private static RoomRow room(boolean enabled) {
        return new RoomRow(ROOM,3L,"R302","302 自习室","三教","东区","CLASSROOM",40,true,null,enabled,NOW,NOW);
    }
    private static SeatDetailRow detail(UUID seat,UUID room,boolean enabled) {
        return new SeatDetailRow(seat,1L,room,3L,"A01",SocketType.NONE,enabled,NOW,NOW);
    }
    private static CampusPrincipal reporter() {
        return new CampusPrincipal(ACTOR,"报修人",null,"1","1",
                List.of(new CampusPrincipal.Grant("workorder:report",Map.of("kind","SCHOOL"))),false,"2030-01-01T00:00:00Z");
    }
    private static RequestPostProcessor asReporter() {
        return authentication(new UsernamePasswordAuthenticationToken(reporter(),null,List.of()));
    }
}
