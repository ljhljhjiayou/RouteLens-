import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.executor.XxlJobExecutor;
import com.xxl.job.core.handler.IJobHandler;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

public final class NoopExecutor {
    public static void main(String[] args) throws Exception {
        var executor = new XxlJobExecutor();
        executor.setAdminAddresses("http://admin:8080/xxl-job-admin");
        executor.setAccessToken(System.getenv("JOB_TOKEN"));
        executor.setTimeout(5);
        executor.setAppname("rl-check");
        executor.setAddress("http://executor:9999/");
        executor.setPort(9999);
        executor.setLogPath("/tmp/rl-job");
        XxlJobExecutor.registJobHandler("rlNoop", new IJobHandler() {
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
        Runtime.getRuntime().addShutdownHook(new Thread(executor::destroy));
        executor.start();
        new CountDownLatch(1).await();
    }
}
