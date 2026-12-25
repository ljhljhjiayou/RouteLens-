import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.executor.XxlJobExecutor;
import com.xxl.job.core.handler.IJobHandler;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

public final class NoopExecutor {
    public static void main(String[] args) throws Exception {
        start("rl-check","executor","rlNoop", new IJobHandler() {
            @Override public void execute() {
                String run = XxlJobHelper.getJobParam();
                if (run == null || !run.matches("[a-f0-9]{32}")) {
                    XxlJobHelper.handleFail("Invalid run ID");
                    return;
                }
                String file = Path.of(XxlJobHelper.getJobLogFileName()).getFileName().toString();
                String logId = file.replaceFirst("[.]log$", "");
                System.out.println("NOOP " + run + " " + logId);
                XxlJobHelper.handleSuccess(run);
            }
        });
    }

    static void start(String name,String host,String handler,IJobHandler job) throws Exception {
        String token=System.getenv("JOB_TOKEN");
        if (token==null || token.isBlank()) throw new IllegalStateException("Missing JOB_TOKEN");
        var executor = new XxlJobExecutor();
        executor.setAdminAddresses("http://admin:8080/xxl-job-admin");
        executor.setAccessToken(token);
        executor.setTimeout(5);
        executor.setAppname(name);
        executor.setAddress("http://"+host+":9999/");
        executor.setPort(9999);
        executor.setLogPath("/tmp/rl-job");
        XxlJobExecutor.registJobHandler(handler,job);
        Runtime.getRuntime().addShutdownHook(new Thread(executor::destroy));
        executor.start();
        new CountDownLatch(1).await();
    }
}
