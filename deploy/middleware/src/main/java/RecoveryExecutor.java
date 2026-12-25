import com.xxl.job.core.context.XxlJobHelper;
import com.xxl.job.core.handler.IJobHandler;
import java.nio.file.*;

public final class RecoveryExecutor extends IJobHandler {
    public static void main(String[] args) throws Exception {
        NoopExecutor.start("rl-recovery","recovery","rlReconcile",new RecoveryExecutor());
    }

    @Override public synchronized void execute() throws Exception {
        String param=XxlJobHelper.getJobParam();
        String id=Path.of(XxlJobHelper.getJobLogFileName()).getFileName().toString().replaceFirst("[.]log$","");
        if ((param!=null && !param.isEmpty()) || !id.matches("[1-9][0-9]{0,18}")) {
            XxlJobHelper.handleFail("Expected an empty parameter and a log ID");
            return;
        }
        Path dir=Path.of("/signal"), pending=dir.resolve("pending");
        if (!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException("Signal directory unavailable");
        if (Files.exists(pending,LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(pending,LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException("Invalid marker");
            XxlJobHelper.handleSuccess("merged "+id);
            return;
        }
        Path temp=dir.resolve("publishing");
        Files.deleteIfExists(temp);
        Files.writeString(temp,id,StandardOpenOption.CREATE_NEW);
        Files.move(temp,pending,StandardCopyOption.ATOMIC_MOVE);
        XxlJobHelper.handleSuccess("published "+id);
    }
}
