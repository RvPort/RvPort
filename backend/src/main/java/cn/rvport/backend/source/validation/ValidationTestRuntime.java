package cn.rvport.backend.source.validation;

import cn.rvport.backend.automatedtest.AutomatedTestInput;
import cn.rvport.backend.buildvalidation.BuildValidationRepository;
import cn.rvport.backend.task.TaskStatus;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** 验证任务中的执行目录必须仍等于其成功构建的目录，不接受客户端替代。 */
@Service
public class ValidationTestRuntime {
    private final BuildValidationRepository builds;
    private final ValidationDeploymentRepository deployments;
    private final ObjectMapper mapper;
    public ValidationTestRuntime(BuildValidationRepository builds,ValidationDeploymentRepository deployments,ObjectMapper mapper) {
        this.builds=builds;this.deployments=deployments;this.mapper=mapper;
    }
    public void acquire(AutomatedTestInput input,TaskExecutionContext context) {
        var build=builds.findById(input.buildRunId()).orElseThrow(ValidationSourceErrors::unavailable);
        var identity=ValidationRunIdentity.require(build,mapper);
        if(build.status()!=TaskStatus.SUCCEEDED || !identity.equals(input.validationSource())
                || !Objects.equals(build.projectId(),context.task().projectId())
                || !Objects.equals(build.environmentId(),input.environmentId())
                || !Objects.equals(build.sourceDeployRunId(),input.sourceDeploymentId())
                || !Objects.equals(build.workingDirectory(),input.buildRoot())
                || !Objects.equals(build.buildFacts().get("buildBatchId"),Objects.toString(input.buildBatchId(),null)))
            throw ValidationSourceErrors.unavailable();
        ValidationPaths.relative(input.buildRoot(),input.workingDirectory());
        deployments.requireBinding(input.sourceDeploymentId(),input.buildRunId(),identity.sourceIdentity());
        context.publish(()->{deployments.acquire(build.id(),context.task().id(),context.attemptId(),
                (long)(input.timeoutSeconds()==null?3600:input.timeoutSeconds())+180);return null;});
    }
    public void release(AutomatedTestInput input,TaskExecutionContext context) {
        deployments.release(input.buildRunId(),context.task().id(),context.attemptId());
    }
    public String guard(AutomatedTestInput input,String path) {
        String marker=input.projectId()+"/"+input.buildRunId()+"/"+input.validationSource().sourceIdentity()
                +"/"+input.environmentId()+"/"+input.environmentConfigVersion();
        String markerPath=ValidationPaths.quote(input.buildRoot()+"/.rvport-validation-marker");
        return ValidationPaths.guard(input.buildRoot(),path)
                +"test ! -L "+markerPath+" && test -f "+markerPath+" && "
                +"test \"$(cat -- "+ValidationPaths.quote(input.buildRoot()+"/.rvport-validation-marker")+")\" = "
                +ValidationPaths.quote(marker)+" || { echo BUILD_VALIDATION_IDENTITY_UNAVAILABLE >&2; exit 126; }\n";
    }
}
