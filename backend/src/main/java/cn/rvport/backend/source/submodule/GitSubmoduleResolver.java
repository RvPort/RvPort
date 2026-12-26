package cn.rvport.backend.source.submodule;

import cn.rvport.backend.source.baseline.ManagedSourceGit;
import cn.rvport.backend.source.baseline.SubmoduleTree;
import cn.rvport.backend.source.runtime.GitClientAdapter;
import cn.rvport.backend.source.runtime.GitSyncCommand;
import cn.rvport.backend.worker.TaskExecutionContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class GitSubmoduleResolver {
    public record Result(String commit, GitOrigin origin) { }
    private record Fetched(Path repository, String commit) { }
    private final GitClientAdapter client;
    private final SubmoduleTree trees;
    private final ManagedSourceGit git;
    private final int maxDepth, maxModules;
    private final long maxCacheBytes;

    public GitSubmoduleResolver(GitClientAdapter client, SubmoduleTree trees, ManagedSourceGit git,
            @Value("${rvport.source.submodules.max-depth:8}") int maxDepth,
            @Value("${rvport.source.submodules.max-modules:128}") int maxModules,
            @Value("${rvport.source.submodules.max-cache-bytes:2147483648}") long maxCacheBytes) {
        if (maxDepth < 1 || maxModules < 1 || maxModules > 128 || maxCacheBytes < 1) throw new IllegalArgumentException("SOURCE_GIT_BUDGET_INVALID");
        this.client = client; this.trees = trees; this.git = git;
        this.maxDepth = maxDepth; this.maxModules = maxModules; this.maxCacheBytes = maxCacheBytes;
    }

    public Result resolve(GitSyncCommand root, String upstream, UUID importId, boolean managed,
            Instant deadline, TaskExecutionContext context) throws IOException {
        String url = SubmoduleUrl.normalize(root.gitUrl());
        State state = new State(root, importId, deadline, context);
        Path repository = root.worktreeDir().resolve(".git");
        String tree = visit(state, repository, url, upstream, "", 0, new HashSet<>());
        if (state.modules.isEmpty() && !managed) return new Result(upstream, null);
        String commit = trees.commit(repository, tree, upstream, importId.toString());
        git.entries(repository, commit); // 校验最终挂载路径及链接边界；完整大小/内容校验在发布物化时再次执行。
        GitOrigin origin = new GitOrigin(importId, "flatten-v1", url,
                root.gitBranch() == null ? root.gitCommit() : root.gitBranch(), upstream, commit, tree, null, state.modules);
        return new Result(commit, origin);
    }

    public GitImportBudget budget(Path root, Instant deadline, TaskExecutionContext context) {
        return new GitImportBudget(root,maxCacheBytes,deadline,context);
    }

    /** 每个同步上传请求共享一个预算和对象缓存，不持有 Worker 身份或仓库凭据。 */
    public final class ArchiveSession implements AutoCloseable {
        private final State state;
        private final GitImportBudget budget;
        private int local;
        private long expandedBytes;
        private long files;

        public ArchiveSession(Path scratch, Instant deadline, GitClientAdapter anonymous) {
            budget=budget(scratch,deadline,null);
            var root=new GitSyncCommand(null,null,null,scratch,null,
                    Duration.between(Instant.now(),deadline),budget::register,true);
            state=new State(root,UUID.randomUUID(),deadline,null);
            state.anonymous=java.util.Objects.requireNonNull(anonymous);
        }

        public void count(String path,int depth) {
            budget.check();
            if(depth>maxDepth) throw limit(path,null,"DEPTH").limit(depth,maxDepth);
            if(++local+state.modules.size()>maxModules)
                throw limit(path,null,"MODULE_COUNT").limit(local+state.modules.size(),maxModules);
            state.local=local;
        }

        public void expand(String path,int depth,String url,String sha,Path target) throws IOException {
            var source=fetch(state,url,sha,path);
            String tree=visit(state,source.repository,url,sha,path,depth,new HashSet<>());
            String commit=trees.commit(source.repository,tree,sha,state.importId.toString());
            var entries=git.entries(source.repository,commit);
            // 压缩包补齐的依赖仍沿用原有的无链接规则。
            for (var entry:entries) {
                if ("120000".equals(entry.mode())) throw new SubmoduleFailure("SOURCE_OBJECT_UNSUPPORTED",
                        "FLATTEN",path+"/"+entry.path(),sha,"ARCHIVE_LINK_UNSUPPORTED",false);
            }
            files+=entries.size();
            expandedBytes+=git.validateSize(source.repository,entries);
            if(files>100_000 || expandedBytes>1L<<30) throw limit(path,sha,"EXPANDED_TREE");
            git.materialize(source.repository,commit,target);
            budget.check();
        }
        @Override public void close() {budget.close();}
    }

    private String visit(State state, Path repository, String url, String commit, String prefix,
            int depth, Set<String> ancestors) throws IOException {
        check(state, prefix, commit);
        if (depth > maxDepth) throw limit(prefix,commit,"DEPTH").limit(depth,maxDepth);
        if (!ancestors.add(url + "\n" + commit)) throw limit(prefix, commit, "CYCLE");
        try {
            List<SubmoduleTree.Link> links;
            try { links = trees.links(repository, commit); }
            catch (SubmoduleFailure failure) { throw new SubmoduleFailure(failure.errorCode(), "SUBMODULE_DISCOVERY", prefix, commit, "INVALID_CONFIGURATION", false); }
            catch (IllegalArgumentException invalid) { throw new SubmoduleFailure("SOURCE_SUBMODULE_INPUT_REJECTED","SUBMODULE_DISCOVERY",prefix,commit,"UNSAFE_INPUT",false); }
            Map<String, String> replacements = new LinkedHashMap<>();
            for (var link : links) {
                String path = prefix.isEmpty() ? link.path() : prefix + "/" + link.path();
                String childUrl;
                try { childUrl = SubmoduleUrl.resolve(url, link.url()); SubmodulePath.require(path); }
                catch (IllegalArgumentException ex) { throw new SubmoduleFailure("SOURCE_SUBMODULE_INPUT_REJECTED", "SUBMODULE_DISCOVERY", prefix, commit, "UNSAFE_INPUT", false); }
                if (state.local + state.modules.size() >= maxModules) throw limit(path, link.commit(), "MODULE_COUNT").limit(state.local+state.modules.size()+1,maxModules);
                state.modules.add(new GitOrigin.Module(path, prefix, childUrl, link.commit()));
                Fetched fetched = fetch(state, childUrl, link.commit(), path);
                String childTree = visit(state, fetched.repository, childUrl, link.commit(), path, depth + 1, ancestors);
                String childCommit = trees.commit(fetched.repository, childTree, link.commit(), state.importId.toString());
                trees.importObjects(repository, fetched.repository, childCommit);
                replacements.put(link.path(), childTree);
            }
            return links.isEmpty() ? git.tree(repository, commit) : trees.flatten(repository, commit, replacements);
        } finally { ancestors.remove(url + "\n" + commit); }
    }

    private Fetched fetch(State state, String url, String commit, String path) throws IOException {
        String key = url + "\n" + commit;
        Fetched cached = state.cache.get(key);
        if (cached != null) return cached;
        Path directory = state.root.worktreeDir().resolve(".git/rvport-submodules/" + state.cache.size());
        Files.createDirectories(directory.getParent());
        var credential = state.anonymous==null && SubmoduleUrl.sameCredentialScope(state.root.gitUrl(), url) ? state.root.credential() : null;
        check(state, path, commit);
        cn.rvport.backend.source.runtime.GitSyncResult result;
        try {result = (state.anonymous==null ? client : state.anonymous).sync(new GitSyncCommand(url, null, commit, directory, credential,
                Duration.between(Instant.now(), state.deadline), process -> {
                    if(state.root.processRegistrar()!=null)state.root.processRegistrar().accept(process);
                    else state.context.registerLocalProcess(process,Duration.ofSeconds(2));
                }, true));}
        catch(cn.rvport.backend.source.runtime.GitRuntimeException failed) {
            check(state,path,commit);
            throw new SubmoduleFailure("SOURCE_SUBMODULE_FETCH_FAILED","SUBMODULE_FETCH",path,commit,"PROCESS_FAILED",false);
        }
        check(state, path, commit);
        if (result.exitCode() != 0) {
            throw fetchFailure(result,"SUBMODULE_FETCH",path,commit);
        }
        if (!commit.equals(result.actualCommit())) throw new SubmoduleFailure("SOURCE_SUBMODULE_COMMIT_UNAVAILABLE", "SUBMODULE_FETCH", path, commit, "COMMIT_MISMATCH", false);
        Fetched fetched = new Fetched(directory.resolve(".git"), commit);
        state.cache.put(key, fetched);
        return fetched;
    }

    public static SubmoduleFailure fetchFailure(cn.rvport.backend.source.runtime.GitSyncResult result,String phase,String path,String commit) {
            String output = (result.stderr() == null ? "" : result.stderr()).toLowerCase(java.util.Locale.ROOT);
            boolean auth = output.contains("authentication failed") || output.contains("could not read username") || output.contains("permission denied");
            boolean network = output.contains("could not resolve host") || output.contains("connection reset") || output.contains("connection timed out");
            boolean missing = output.contains("not our ref") || output.contains("unadvertised object") || output.contains("couldn't find remote ref") || output.contains("not a valid object name");
            return new SubmoduleFailure(auth ? "SOURCE_SUBMODULE_AUTH_REQUIRED" : missing ? "SOURCE_SUBMODULE_COMMIT_UNAVAILABLE" : "SOURCE_SUBMODULE_FETCH_FAILED",
                    phase, path, commit, auth ? "AUTH_REQUIRED" : missing ? "COMMIT_UNAVAILABLE" : network ? "NETWORK_TRANSIENT" : "UNKNOWN", network && !auth && !missing)
                    .process(result.exitCode(),output.contains("[output truncated]"));
    }

    private void check(State state, String path, String commit) throws IOException {
        if(state.context!=null) state.context.throwIfCancellationRequested();
        if (!Instant.now().isBefore(state.deadline)) throw limit(path, commit, "TOTAL_TIME").limit(Instant.now().toEpochMilli(),state.deadline.toEpochMilli());
        try (var files = Files.walk(state.root.worktreeDir())) {
            long total = 0;
            var iterator=files.filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)).iterator();
            while(iterator.hasNext()) {
                Path file=iterator.next();
                total += Files.size(file);
                if (total > maxCacheBytes) throw limit(path, commit, "CACHE_BYTES").limit(total,maxCacheBytes);
            }
        }
    }

    private static SubmoduleFailure limit(String path, String commit, String reason) {
        return new SubmoduleFailure("SOURCE_SUBMODULE_LIMIT_EXCEEDED", "SUBMODULE_FETCH", path, commit, reason, false);
    }
    private static final class State {
        GitClientAdapter anonymous;
        int local;
        final GitSyncCommand root; final UUID importId; final Instant deadline; final TaskExecutionContext context;
        final List<GitOrigin.Module> modules = new ArrayList<>(); final Map<String, Fetched> cache = new HashMap<>();
        State(GitSyncCommand root, UUID importId, Instant deadline, TaskExecutionContext context) {
            this.root = root; this.importId = importId; this.deadline = deadline; this.context = context;
        }
    }
}
