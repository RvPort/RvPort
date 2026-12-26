package cn.rvport.backend.source.baseline;

import cn.rvport.backend.ai.migration.AiMigrationAgentRuntime;
import cn.rvport.backend.ai.migration.AiMigrationInput;
import cn.rvport.backend.ai.migration.executor.AiMigrationExecutorProperties;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.jooq.JSONB;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** AI 校验与项目发布之间的持久边界；私有结果一旦登记，后续 attempt 只重放发布。 */
@Service
public class SourceAiPublicationService {
    @org.springframework.beans.factory.annotation.Autowired
    private SourceWorkspaceEvents validationEvents;
    private static final long MAX_PAYLOAD=512L*1024*1024;
    private final SourceWorkspaceRepository workspaces;
    private final SourceRepairRepository sessions;
    private final SourcePublicationRepository operations;
    private final SourceAiResultRepository results;
    private final SourceMigrationPublicationRepository mappings;
    private final SourceLeaseService leases;
    private final SourcePublicationService publications;
    private final ManagedSourceGit git;
    private final ObjectMapper mapper;
    private final AiMigrationExecutorProperties executor;
    private final TransactionTemplate transaction;
    public SourceAiPublicationService(SourceWorkspaceRepository workspaces,SourceRepairRepository sessions,
            SourcePublicationRepository operations,SourceAiResultRepository results,SourceMigrationPublicationRepository mappings,
            SourceLeaseService leases,SourcePublicationService publications,ManagedSourceGit git,ObjectMapper mapper,
            AiMigrationExecutorProperties executor,PlatformTransactionManager manager) {
        this.workspaces=workspaces;this.sessions=sessions;this.operations=operations;this.results=results;this.mappings=mappings;
        this.leases=leases;this.publications=publications;this.git=git;this.mapper=mapper;this.executor=executor;
        this.transaction=new TransactionTemplate(manager);
    }

    public Optional<AiMigrationAgentRuntime.Executed> resume(AiMigrationInput input,TaskExecutionContext context) throws IOException {
        var result=checked(input,context);
        if(result==null)return Optional.empty();
        Path payload=Path.of(result.payloadPath()).toAbsolutePath().normalize();
        Path root=Path.of(workspace(input.projectId()).repositoryPath()).toAbsolutePath().getParent().resolve("validated-results");
        if(!payload.startsWith(root) || SourceLinks.crosses(root,payload) || !Files.isRegularFile(payload,LinkOption.NOFOLLOW_LINKS)
                || Files.size(payload)>MAX_PAYLOAD || !digest(payload).equals(result.payloadSha256()))throw invalid();
        try(var stream=Files.newInputStream(payload,LinkOption.NOFOLLOW_LINKS)) {
            var executed=mapper.readValue(stream,AiMigrationAgentRuntime.Executed.class);
            if(executed.result()==null || executed.result().invalid() || executed.result().allMissing())throw invalid();
            return Optional.of(executed);
        }
    }

    public SourceRepairSession begin(AiMigrationInput input,TaskExecutionContext context) throws IOException {
        var result=checked(input,context);
        var identity=JSONB.valueOf(mapper.writeValueAsString(Map.of("migrationRunId",input.migrationRunId(),"inputHash",hash(input))));
        // 当前 attempt 已领取后，前任 attempt 不能再写库；只释放同一任务的未发布租约。
        return context.publish(()->transaction.execute(status->{
            workspaces.lockProject(input.projectId());
            results.requireNoRollback(context.task().id());
            if(results.find(input.projectId(),context.task().id()).isEmpty())results.requireReportIdentity(input);
            var old=sessions.active(input.projectId()).orElse(null);
            if(old!=null && context.task().id().equals(old.taskId()) && context.task().createdBy().equals(old.actorId())
                    && !context.attemptId().equals(old.attemptId())) {
                var current=workspace(input.projectId());
                if(current.leaseGeneration()!=old.leaseGeneration() || current.version()!=old.expectedVersion()
                        || !current.headCommit().equals(old.expectedHead()))throw invalid();
                if(old.status()!=SourceRepairSession.Status.ACTIVE && old.status()!=SourceRepairSession.Status.PUBLISHING)throw invalid();
                var operation=operations.find(input.projectId(),old.id(),key(input)).orElse(null);
                if(operation!=null && operation.state()==SourcePublicationRepository.State.PREPARING)
                    if(!operations.transition(operation,SourcePublicationRepository.State.ABORTED,null,"SOURCE_REPAIR_LEASE_LOST"))throw invalid();
                if(!sessions.transition(old,SourceRepairSession.Status.ABORTED) || !workspaces.releaseLease(current))throw invalid();
            }
            var current=workspace(input.projectId());
            if(!current.baselineRevisionId().equals(input.sourceRevisionId()))throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
            if(result!=null && !result.projectBaseCommit().equals(current.headCommit()))throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
            var session=leases.claimTask(context,SourceRepairSession.Kind.AI_REPAIR,current.headCommit(),current.version(),identity);
            if(result!=null)results.rebind(result,session.id());
            return session;
        }));
    }

    public void checkpoint(AiMigrationInput input,TaskExecutionContext context,SourceRepairSession session,
            AiMigrationAgentRuntime.Executed executed) throws IOException {
        if(checked(input,context)!=null)throw invalid();
        var run=executed.runSource();
        if(run==null || executed.result().invalid() || executed.result().allMissing())throw invalid();
        Path runRepository=Path.of(run.repositoryPath()).toAbsolutePath().normalize();
        Path expected=Path.of(executor.workspaceRoot(),"runs",input.migrationRunId().toString(),".git").toAbsolutePath().normalize();
        if(!runRepository.equals(expected) || SourceLinks.crosses(Path.of(executor.workspaceRoot()).toAbsolutePath().normalize(),runRepository))throw invalid();
        Path repository=Path.of(workspace(input.projectId()).repositoryPath());
        Path temp=Files.createTempDirectory(repository.getParent(),"validated-source-");
        Path payload=null;
        boolean registered=false;
        try {
            String tree=git.runSourceTree(runRepository,run.resultCommit());
            git.protect(runRepository,run.baseCommit());git.protect(runRepository,run.resultCommit());
            Path source=temp.resolve("source");git.materialize(runRepository,tree,source);
            var prepared=git.prepare(repository,source,session.expectedHead(),"AI 迁移修复 / AI migration repair");
            if(!prepared.tree().equals(tree))throw invalid();
            Path directory=repository.getParent().resolve("validated-results");
            if(Files.isSymbolicLink(directory))throw invalid();
            Files.createDirectories(directory);
            payload=Files.createTempFile(directory,input.migrationRunId()+"-",".json");
            try(var stream=Files.newOutputStream(payload);var bounded=new java.io.FilterOutputStream(stream) {
                long count;
                @Override public void write(int value)throws IOException {if(++count>MAX_PAYLOAD)throw new IOException("SOURCE_AI_RESULT_TOO_LARGE");out.write(value);}
                @Override public void write(byte[] bytes,int start,int length)throws IOException {
                    if((count+=length)>MAX_PAYLOAD)throw new IOException("SOURCE_AI_RESULT_TOO_LARGE");out.write(bytes,start,length);
                }
            }) {mapper.writeValue(bounded,executed);}
            var result=new SourceAiResultRepository.Result(input.migrationRunId(),context.task().id(),input.projectId(),context.task().createdBy(),
                    hash(input),session.id(),session.expectedHead(),prepared.commit(),tree,run.baseCommit(),run.resultCommit(),payload.toString(),digest(payload),null);
            context.publish(()->transaction.execute(status->{
                workspaces.lockProject(input.projectId());leases.requireActive(session);results.insert(result);return null;
            }));
            registered=true;
        } finally {
            SourcePrivateFiles.remove(temp);
            if(!registered && payload!=null)Files.deleteIfExists(payload);
        }
    }

    public Map<String,Object> publish(AiMigrationInput input,TaskExecutionContext context) throws IOException {
        var result=checked(input,context);if(result==null)throw invalid();
        if(result.response()!=null)return response(result.response());
        var operation=operations.find(input.projectId(),result.sessionId(),key(input)).orElse(null);
        Map<String,Object> response;
        if(operation!=null && (operation.state()==SourcePublicationRepository.State.REGISTERED
                || operation.state()==SourcePublicationRepository.State.RECOVERY_REQUIRED || operation.state()==SourcePublicationRepository.State.COMPLETED)) {
            context.throwIfCancellationRequested();publications.recover(operation);
            response=response(operations.find(input.projectId(),operation.id()).orElseThrow().response());
        } else {
            var session=sessions.find(input.projectId(),result.sessionId()).orElseThrow(SourceAiPublicationService::invalid);
            if(!context.attemptId().equals(session.attemptId()) || session.status()!=SourceRepairSession.Status.ACTIVE) {
                session=begin(input,context);result=checked(input,context);
            }
            Path repository=Path.of(workspace(input.projectId()).repositoryPath());
            if(!git.tree(repository,result.snapshotCommit()).equals(result.sourceTreeHash()))throw invalid();
            Path temp=Files.createTempDirectory(repository.getParent(),"publication-source-");
            try {
                Path source=temp.resolve("source");git.materialize(repository,result.snapshotCommit(),source);
                response=publications.publish(session,context,source,key(input),result.inputHash(),"AI 迁移修复","AI migration repair");
            } finally {SourcePrivateFiles.remove(temp);}
        }
        var finalResult=result;var finalResponse=response;
        context.publish(()->transaction.execute(status->{
            workspaces.lockProject(input.projectId());
            var fresh=results.find(input.projectId(),context.task().id()).orElseThrow(SourceAiPublicationService::invalid);
            if(fresh.response()!=null)return null;
            if("PUBLISHED".equals(finalResponse.get("status")))
                mappings.register(input.projectId(),input.migrationRunId(),UUID.fromString(finalResponse.get("operationId").toString()),
                        finalResult.projectBaseCommit(),finalResponse.get("commit").toString(),finalResult.runBaseCommit(),finalResult.runResultCommit(),finalResult.sourceTreeHash(),1);
            try {results.complete(fresh,JSONB.valueOf(mapper.writeValueAsString(finalResponse)));}
            catch(IOException ex){throw new java.io.UncheckedIOException(ex);}
            if(validationEvents!=null && "PUBLISHED".equals(finalResponse.get("status")))
                validationEvents.workspace(workspace(input.projectId()),context.task().id(),null,
                        "AI 修复发布关联已完成，可验证修复源码","AI repair publication is linked; repaired source can be validated");
            return null;
        }));
        return response;
    }

    public void abort(SourceRepairSession session,TaskExecutionContext context) {
        var active=sessions.active(session.projectId()).orElse(null);
        if(active!=null && active.id().equals(session.id()) && active.status()==SourceRepairSession.Status.ACTIVE)leases.abort(session,context);
    }
    private SourceAiResultRepository.Result checked(AiMigrationInput input,TaskExecutionContext context)throws IOException {
        var result=results.find(input.projectId(),context.task().id()).orElse(null);
        if(result!=null && (!result.actorId().equals(context.task().createdBy()) || !result.runId().equals(input.migrationRunId())
                || !result.inputHash().equals(hash(input))))throw invalid();
        return result;
    }
    private String hash(AiMigrationInput input)throws IOException {
        var canonical=mapper.copy().configure(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS,true);
        return HexFormat.of().formatHex(digester().digest(canonical.writeValueAsBytes(input)));
    }
    private static String digest(Path path)throws IOException {
        var digest=digester();try(var input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer=new byte[8192];int count;while((count=input.read(buffer))!=-1)digest.update(buffer,0,count);
        }return HexFormat.of().formatHex(digest.digest());
    }
    private static MessageDigest digester() {try{return MessageDigest.getInstance("SHA-256");}catch(java.security.NoSuchAlgorithmException ex){throw new IllegalStateException(ex);}}
    private Map<String,Object> response(JSONB json)throws IOException {if(json==null)throw invalid();return mapper.readValue(json.data(),new TypeReference<Map<String,Object>>(){});}
    private static String key(AiMigrationInput input) {return "ai:"+input.migrationRunId();}
    private SourceWorkspace workspace(UUID project) {return workspaces.find(project).orElseThrow(SourceAiPublicationService::invalid);}
    private static cn.rvport.backend.common.error.ApiException invalid() {return SourceWorkspace.conflict("SOURCE_MIGRATION_PUBLICATION_INVALID");}
}
