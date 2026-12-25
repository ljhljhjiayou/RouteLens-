package io.routelens.task;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "rl.tasks.enabled", havingValue = "true")
class TaskConfiguration {
    @Bean
    EvaluationTasks evaluationTasks(HikariDataSource pool, io.routelens.chat.ChatAccess chat) {
        return new EvaluationTasks(pool, chat, System::nanoTime);
    }

    @Bean
    TaskRuntime taskRuntime(EvaluationTasks tasks, Environment env) {
        try {
            String directory=env.getProperty("RL_TASK_RECOVERY_DIR");
            var signal=directory==null?null:java.nio.file.Path.of(directory);
            return new TaskRuntime(tasks,new TaskQueue(port(env,"RL_TASK_MQ_PORT")),signal,1);
        } catch (Exception unavailable) {
            throw new IllegalStateException("Task queue or recovery unavailable");
        }
    }

    static String required(Environment env, String key) {
        String value = env.getProperty(key);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing " + key);
        return value;
    }

    static int port(Environment env, String key) {
        String value = required(env, key);
        if (!value.matches("[1-9][0-9]{0,4}") || Integer.parseInt(value) > 65535)
            throw new IllegalStateException("Invalid " + key);
        return Integer.parseInt(value);
    }

    @Bean
    HikariDataSource taskDatabase(Environment env) {
        int mysql = port(env, "RL_TASK_DB_PORT");
        port(env, "RL_TASK_MQ_PORT");
        String password = required(env, "RL_TASK_DB_PASSWORD");
        var pool = new HikariDataSource();
        pool.setMaximumPoolSize(8);
        pool.setConnectionTimeout(5000);
        pool.setJdbcUrl("jdbc:mysql://127.0.0.1:" + mysql + "/routelens?connectTimeout=3000&socketTimeout=5000");
        pool.setUsername("app");
        pool.setPassword(password);
        try {
            validateSchema(new JdbcTemplate(pool));
            return pool;
        } catch (RuntimeException unavailable) {
            pool.close();
            throw new IllegalStateException("Task database or schema unavailable");
        }
    }

    static void validateSchema(JdbcTemplate db) {
        if (!java.util.List.of(1,2,3).equals(db.queryForList("SELECT version FROM evaluation_schema ORDER BY version",Integer.class)))
            throw new IllegalStateException("Unexpected task version");
        db.queryForList("SELECT summary FROM evaluation_measurement LIMIT 0");
        db.queryForList("SELECT seq,kind,elapsed_ns FROM evaluation_progress LIMIT 0");
        db.queryForList("SELECT ledger,deadline_us,parallelism,cells FROM evaluation_budget LIMIT 0");
        db.queryForList("SELECT stage,reservation,settled,current_flag FROM evaluation_budget_task LIMIT 0");
        db.queryForList("SELECT addition_key,receipt FROM evaluation_budget_addition LIMIT 0");
        // Exercise the actual DML privileges without writing a row.
        for (String table : new String[]{"evaluation_task", "evaluation_attempt", "evaluation_outbox",
                "evaluation_measurement", "evaluation_progress","evaluation_budget","evaluation_budget_task","evaluation_budget_addition"}) {
            String id=table.startsWith("evaluation_budget") ? "budget_id" : "task_id";
            db.queryForList("SELECT "+id+" FROM " + table + " LIMIT 0");
            db.update("UPDATE " + table + " SET "+id+"="+id+" WHERE 1=0");
            db.update("INSERT INTO " + table + " SELECT * FROM " + table + " WHERE 1=0");
        }
    }
}
