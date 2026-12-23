package cn.rvport.backend.source.archive;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.source.baseline.*;
import cn.rvport.backend.source.runtime.GitClientAdapter;
import cn.rvport.backend.source.submodule.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 仅上传调用。旧报告解包没有联网权限。 */
@Component
public class ArchivePreparation {
    private final SourceArchiveExtractor extractor;
    private final ManagedSourceGit git;
    private final ManagedGitProcess process;
    private final SubmoduleTree trees;
    private final GitSubmoduleResolver resolver;
    private final GitClientAdapter transport;

    @org.springframework.beans.factory.annotation.Autowired
    public ArchivePreparation(SourceArchiveExtractor extractor, ManagedSourceGit git, ManagedGitProcess process,
            SubmoduleTree trees, GitSubmoduleResolver resolver,
            @Value("${rvport.source.archive.trusted-mirror:}") String mirror) {
        this(extractor,git,process,trees,resolver,new ArchiveTransport(mirror));
    }

    ArchivePreparation(SourceArchiveExtractor extractor, ManagedSourceGit git, ManagedGitProcess process,
            SubmoduleTree trees, GitSubmoduleResolver resolver, GitClientAdapter transport) {
        this.extractor=extractor;
        this.git=git;
        this.process=process;
        this.trees=trees;
        this.resolver=resolver;
        this.transport=transport;
    }

    public void prepare(Path root,Path archive,String name) throws IOException {
        List<Path> declarations;
        try (var entries=Files.walk(root)) {
            declarations=entries.filter(p->p.getFileName().toString().equals(".gitmodules"))
                    .sorted(Comparator.comparingInt(Path::getNameCount)).toList();
        }
        if (declarations.isEmpty()) return;
        Path scratch=Files.createTempDirectory(root.getParent(),".archive-");
        try (var session=resolver.new ArchiveSession(scratch,Instant.now().plusSeconds(300),transport)) {
            var locks=new ArchiveLocks(root,scratch,archive,name,extractor,git,process,trees);
            var context=new Context(root,session,locks,new HashSet<>());
            for (Path declaration:declarations) {
                context.visit(declaration.getParent(),null,null,0);
            }
            if (!hasFiles(root)) throw new SourceArchiveException(SourceArchiveErrorCode.SOURCE_ARCHIVE_EMPTY,"源码包没有可用文件");
        } catch (SubmoduleFailure failure) {
            throw diagnostic(failure);
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            throw diagnostic(rejected(""));
        } finally {
            ImportFiles.discard(scratch);
        }
    }

    private static boolean hasFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return false;
        try (var paths=Files.walk(dir)) {
            return paths.anyMatch(Files::isRegularFile);
        }
    }

    private static SubmoduleFailure rejected(String path) {
        return new SubmoduleFailure("SOURCE_SUBMODULE_INPUT_REJECTED","SUBMODULE_DISCOVERY",path,null,
                "INVALID_CONFIGURATION",false);
    }

    private final class Context {
        final Path root;
        final GitSubmoduleResolver.ArchiveSession session;
        final ArchiveLocks locks;
        final Set<Path> visited;
        Context(Path root, GitSubmoduleResolver.ArchiveSession session, ArchiveLocks locks, Set<Path> visited) {
            this.root=root;
            this.session=session;
            this.locks=locks;
            this.visited=visited;
        }

        void visit(Path dir,Path expected,String parentUrl,int depth) throws IOException {
            Path config=dir.resolve(".gitmodules");
            if (!visited.add(dir) || !Files.exists(config)) return;
            if (!Files.isRegularFile(config) || Files.size(config)>1024*1024) throw rejected(root.relativize(config).toString());
            var sections=trees.archiveSections(config);
            var paths=new ArrayList<Path>();
            for (var fields:sections.values()) {
                Path mount=dir.resolve(SubmodulePath.require(fields.get("path")));
                String path=root.relativize(mount).toString();
                session.count(path,depth+1);
                if (paths.stream().anyMatch(other->mount.startsWith(other)||other.startsWith(mount))
                        || Files.exists(mount) && !Files.isDirectory(mount)) throw rejected(path);
                paths.add(mount);
            }
            for (var entry:sections.entrySet()) {
                String mount=entry.getValue().get("path"), raw=entry.getValue().get("url");
                Path target=dir.resolve(mount);
                String path=root.relativize(target).toString();
                String url;
                if (raw!=null && (raw.startsWith("./") || raw.startsWith("../"))) {
                    url=parentUrl==null?null:SubmoduleUrl.resolve(parentUrl,raw);
                } else url=SubmoduleUrl.normalize(raw);
                String module=SubmodulePath.require(entry.getKey().substring("submodule.".length()));
                Path base=expected==null?root.relativize(dir).resolve(".git"):expected;
                visit(target,base.resolve("modules").resolve(module),url,depth+1);
                if (!hasFiles(target)) {
                    if (url==null) throw ArchiveLocks.unavailable(path,"MISSING_BASE_URL");
                    String sha=locks.locked(dir,expected,mount,raw,path);
                    ImportFiles.discard(target);
                    Files.createDirectories(target.getParent());
                    session.expand(path,depth+1,url,sha,target);
                    if (!hasFiles(target)) throw rejected(path);
                }
            }
            for (String section:sections.keySet()) trees.removeSection(config,section);
            if (Files.readString(config).isBlank()) Files.delete(config);
        }
    }

    static ApiException diagnostic(SubmoduleFailure failure) {
        var details=new LinkedHashMap<>(failure.details());
        if (details.get("lockedCommit")==null) details.remove("lockedCommit");
        String code=failure.errorCode();
        HttpStatus status=HttpStatus.UNPROCESSABLE_ENTITY;
        if (code.equals("SOURCE_SUBMODULE_LIMIT_EXCEEDED")) {
            status="TOTAL_TIME".equals(details.get("reason"))?HttpStatus.GATEWAY_TIMEOUT:HttpStatus.PAYLOAD_TOO_LARGE;
        } else if ("SUBMODULE_FETCH".equals(details.get("phase")) && !code.endsWith("INPUT_REJECTED")) {
            code="SOURCE_SUBMODULE_FETCH_FAILED";
            status=HttpStatus.BAD_GATEWAY;
        }
        String reason=details.get("reason").toString();
        String message="子模块导入失败（"+reason+"），请补齐子模块源码后重新打包，或使用 Git 同步";
        details.put("message",message);
        details.put("messageEn","Submodule import failed ("+reason+"). Include submodule sources or use Git sync.");
        return new ApiException(status,code,message,details);
    }
}
