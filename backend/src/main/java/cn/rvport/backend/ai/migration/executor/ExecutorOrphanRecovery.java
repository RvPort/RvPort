package cn.rvport.backend.ai.migration.executor;

import cn.rvport.backend.task.*;
import java.io.IOException;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 处理取消早于 Docker 创建及 Worker 崩溃留下的容器，只清理本库已知的终止 attempt。 */
@Service
@ConditionalOnProperty(prefix="rvport.worker",name="enabled",havingValue="true")
public class ExecutorOrphanRecovery {
    private final TaskRuntimeHandleRepository handles;
    private final TaskRepository tasks;
    private final ExecutorIsolationProperties properties;
    private final ExecutorContainerService.DockerCli cli;
    @Autowired public ExecutorOrphanRecovery(TaskRuntimeHandleRepository handles,TaskRepository tasks,ExecutorIsolationProperties properties) {
        this(handles,tasks,properties,new ExecutorContainerService.ProcessDockerCli());
    }
    ExecutorOrphanRecovery(TaskRuntimeHandleRepository handles,TaskRepository tasks,ExecutorIsolationProperties properties,ExecutorContainerService.DockerCli cli) {
        this.handles=handles;this.tasks=tasks;this.properties=properties;this.cli=cli;
    }
    @Scheduled(initialDelay=20000,fixedDelay=10000)
    public void recover() {
        try {
            for(String name:cli.ownedNames(properties.network())) {
                if(!name.matches("rvport-executor-[0-9a-f-]{36}-[0-9a-f-]{36}"))continue;
                UUID task,attempt;
                try {task=UUID.fromString(name.substring(16,52));attempt=UUID.fromString(name.substring(53));}
                catch(IllegalArgumentException invalid) {continue;}
                var handle=handles.findById(attempt).orElse(null);var execution=tasks.findById(task).orElse(null);
                if(handle==null || execution==null || !handle.taskId().equals(task) || handle.handleType()!=TaskRuntimeHandleType.TASK
                        || !(RvPortTaskTypes.AI_MIGRATION.equals(execution.type())
                                || RvPortTaskTypes.AI_MIGRATION_VERIFY.equals(execution.type())
                                || RvPortTaskTypes.AI_MIGRATION_OPTIMIZE.equals(execution.type())))continue;
                if(handle.status()==TaskRuntimeHandleStatus.ACTIVE && execution.status()==TaskStatus.RUNNING)continue;
                if(cli.ownsContainer(name))cli.runQuiet(ExecutorContainerCommandFactory.removeCommand(name));
            }
        } catch(IOException error) {org.slf4j.LoggerFactory.getLogger(getClass()).warn("Executor orphan inspection deferred failureType={}",error.getClass().getSimpleName());}
        catch(InterruptedException interrupted) {Thread.currentThread().interrupt();}
    }
}
