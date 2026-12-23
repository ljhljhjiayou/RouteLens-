package io.routelens.task;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class TaskConfigurationTest {
    @Test void missingConfig() {
        var env = new MockEnvironment().withProperty("RL_TASK_DB_PASSWORD","fixture");
        var error = assertThrows(IllegalStateException.class, () -> new TaskConfiguration().taskDatabase(env));
        assertEquals("Missing RL_TASK_DB_PORT",error.getMessage());
    }
}
