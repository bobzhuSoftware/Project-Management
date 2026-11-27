package com.pm.process;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PortUtilsTest {

    @Test
    void groupsPortsByPidAndSkipsMalformedLines() {
        assertThat(PortUtils.parsePidPortLines(List.of(
                "1234 8080", "  1234 5173 ", "42 80", "", "WARNING: something", "12x 99", "7")))
                .containsOnlyKeys(1234L, 42L)
                .containsEntry(1234L, List.of(8080, 5173))
                .containsEntry(42L, List.of(80));
    }
}
