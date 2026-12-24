package io.routelens.task;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class TaskConfigurationTest {
    @Test void missingProgressTable() {
        var db = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.mockito.Mockito.when(db.queryForList("SELECT version FROM evaluation_schema ORDER BY version",Integer.class))
                .thenReturn(java.util.List.of(1,2,3));
        org.mockito.Mockito.when(db.queryForList("SELECT seq,kind,elapsed_ns FROM evaluation_progress LIMIT 0"))
                .thenThrow(new IllegalStateException("missing table"));
        assertThrows(IllegalStateException.class, () -> TaskConfiguration.validateSchema(db));
    }
    @Test void missingBudgetTable() {
        var db=org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        org.mockito.Mockito.when(db.queryForList("SELECT version FROM evaluation_schema ORDER BY version",Integer.class))
                .thenReturn(java.util.List.of(1,2,3));
        org.mockito.Mockito.when(db.queryForList("SELECT addition_key,receipt FROM evaluation_budget_addition LIMIT 0"))
                .thenThrow(new IllegalStateException("missing table"));
        assertThrows(IllegalStateException.class,()->TaskConfiguration.validateSchema(db));
    }
    @Test void missingConfig() {
        var env = new MockEnvironment().withProperty("RL_TASK_DB_PASSWORD","fixture");
        var error = assertThrows(IllegalStateException.class, () -> new TaskConfiguration().taskDatabase(env));
        assertEquals("Missing RL_TASK_DB_PORT",error.getMessage());
    }
}
