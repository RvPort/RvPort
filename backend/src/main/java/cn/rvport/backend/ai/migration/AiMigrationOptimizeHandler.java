package cn.rvport.backend.ai.migration;

import cn.rvport.backend.task.RvPortTaskTypes;
import cn.rvport.backend.worker.TaskExecutionContext;
import cn.rvport.backend.worker.TaskHandler;
import cn.rvport.backend.worker.TaskHandlerResult;
import org.springframework.stereotype.Component;

/** 性能优化任务入口：handle 委托 OptimizeRuntime，任务框架经 taskType 自动注册。 */
@Component
public class AiMigrationOptimizeHandler implements TaskHandler {

    private final AiMigrationOptimizeRuntime optimizeRuntime;

    public AiMigrationOptimizeHandler(AiMigrationOptimizeRuntime optimizeRuntime) {
        this.optimizeRuntime = optimizeRuntime;
    }

    @Override
    public String taskType() {
        return RvPortTaskTypes.AI_MIGRATION_OPTIMIZE;
    }

    @Override
    public TaskHandlerResult handle(TaskExecutionContext context) {
        optimizeRuntime.optimize(context.input(AiMigrationOptimizeInput.class), context);
        return TaskHandlerResult.success("性能优化完成");
    }
}
