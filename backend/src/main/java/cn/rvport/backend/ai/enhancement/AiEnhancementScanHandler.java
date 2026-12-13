package cn.rvport.backend.ai.enhancement;

import cn.rvport.backend.task.RvPortTaskTypes;
import cn.rvport.backend.worker.TaskExecutionContext;
import cn.rvport.backend.worker.TaskHandler;
import cn.rvport.backend.worker.TaskHandlerResult;
import org.springframework.stereotype.Component;

/** 独立增强扫描任务入口：handle 委托 Runtime+Bridge，任务框架经 taskType 自动注册。 */
@Component
public class AiEnhancementScanHandler implements TaskHandler {

    private final AiEnhancementScanService service;

    public AiEnhancementScanHandler(AiEnhancementScanService service) {
        this.service = service;
    }

    @Override
    public String taskType() {
        return RvPortTaskTypes.AI_ENHANCE_SCAN;
    }

    @Override
    public TaskHandlerResult handle(TaskExecutionContext context) {
        try {
            int reviewed = service.execute(context.input(AiEnhancementScanInput.class), context);
            return TaskHandlerResult.success("增强扫描完成，已审核 " + reviewed
                    + " 条，产物已归档（报告生成时可消费）");
        } catch (java.io.IOException | InterruptedException failure) {
            if (failure instanceof InterruptedException interrupted) Thread.currentThread().interrupt();
            throw new IllegalStateException("AI_ENHANCE_SCAN_EXECUTION_FAILED " + failure.getMessage(), failure);
        }
    }
}
