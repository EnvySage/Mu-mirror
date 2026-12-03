package org.xianshen.mumirrorb.discipline;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.controller.DisciplineController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DisciplineControllerTest {
    private static final UUID OWNER = UUID.randomUUID();
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 2);
    private static final String ENDPOINT = "/discipline/days/2026-12-02/items/";
    private final DisciplineService service = mock(DisciplineService.class);
    private final UsernamePasswordAuthenticationToken identity =
            new UsernamePasswordAuthenticationToken(OWNER.toString(), null, List.of());
    private MockMvc mvc;

    @BeforeEach void setup() {
        mvc = MockMvcBuilders.standaloneSetup(new DisciplineController(service)).build();
    }

    @Test void returnsAnAuthenticatedEmptyDayAndRejectsMalformedDates() throws Exception {
        when(service.day(OWNER, "today")).thenReturn(new DisciplineService.Day(TODAY, TODAY, true, 0, 0, List.of()));
        mvc.perform(get("/discipline/days/today").principal(identity))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(0));
        mvc.perform(get("/discipline/days/today")).andExpect(status().isUnauthorized());
        mvc.perform(put(ENDPOINT.replace("2026-12-02", "today") + UUID.randomUUID() + "/completion")
                    .principal(identity).contentType("application/json").content("{\"completed\":true,\"expectedVersion\":1}"))
                .andExpect(status().isBadRequest());
    }

    @Test void reportsStaleAndForeignTargetsWithoutAcceptingAnOwnerFromTheRequest() throws Exception {
        UUID item = UUID.randomUUID();
        when(service.complete(OWNER, TODAY, item, true, 1L)).thenThrow(new BusinessException(409, "请刷新"));
        mvc.perform(put(ENDPOINT + item + "/completion").principal(identity)
                    .contentType("application/json").content("{\"completed\":true,\"expectedVersion\":1}"))
                .andExpect(status().isConflict());
        when(service.complete(OWNER, TODAY, item, true, 2L)).thenThrow(new BusinessException(404, "任务不存在"));
        mvc.perform(put(ENDPOINT + item + "/completion").principal(identity)
                    .contentType("application/json").content("{\"completed\":true,\"expectedVersion\":2}"))
                .andExpect(status().isNotFound());
    }
}
