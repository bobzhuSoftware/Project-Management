package com.pm.config;

import com.pm.process.CommandCancelledException;
import com.pm.process.CommandFailedException;
import com.pm.process.CommandTimeoutException;
import com.pm.project.ProjectService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GlobalExceptionHandlerTest {

    @RestController
    static class Thrower {
        @GetMapping("/throw/{kind}")
        String doThrow(@PathVariable String kind) {
            throw switch (kind) {
                case "notFound" -> new ProjectService.NotFoundException("nf");
                case "bad" -> new IllegalArgumentException("bad");
                case "conflict" -> new IllegalStateException("conflict");
                case "failed" -> new CommandFailedException("failed", 2);
                case "cancelled" -> new CommandCancelledException("cancelled");
                case "timeout" -> new CommandTimeoutException("timeout");
                default -> new RuntimeException("boom");
            };
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Thrower())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @ParameterizedTest
    @CsvSource({
            "notFound,  404, NOT_FOUND",
            "bad,       400, BAD_REQUEST",
            "conflict,  409, CONFLICT",
            "failed,    409, COMMAND_FAILED",
            "cancelled, 409, COMMAND_CANCELLED",
            "timeout,   409, COMMAND_TIMEOUT",
            "other,     500, INTERNAL",
    })
    void mapsExceptionsToStatusAndCode(String kind, int httpStatus, String code) throws Exception {
        mvc.perform(get("/throw/" + kind))
                .andExpect(status().is(httpStatus))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.error").isNotEmpty());
    }
}
