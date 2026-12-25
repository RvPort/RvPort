package cn.rvport.backend.source.baseline;

import cn.rvport.backend.common.error.ApiException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 项目裸仓库的对象读写。直接构造树和读取 blob，不执行源码属性、hooks 或过滤器。 */
@Component
public class ManagedSourceGit {
    static final int MAX_FILE_BYTES=64*1024*1024;
    static final long MAX_TREE_BYTES=1024L*1024*1024;
    static final int MAX_FILES=100_000;
    private final ManagedGitProcess git;

    public ManagedSourceGit(ManagedGitProcess git) { this.git=git; }

    public void initialize(Path repository) throws IOException {
        Files.createDirectories(repository.getParent());
        if(Files.exists(repository)) throw new IllegalStateException("SOURCE_REPOSITORY_ALREADY_EXISTS");
        git.run(null,null,16384,"init","--bare","--template=",repository.toAbsolutePath().toString());
    }

    public record Prepared(String commit, String tree, boolean changed) { }
    public record Entry(String path, String mode, String blob) { }

    public Prepared prepare(Path repository,Path source,String parent,String message) throws IOException {
        if(parent!=null) SourceWorkspace.requireCommit(parent);
        if(message==null || message.isBlank() || message.length()>4096) throw invalid();
        long[] budget={0,0};
        String tree=writeTree(repository,source,budget,true);
        if(parent!=null && tree.equals(tree(repository,parent))) return new Prepared(parent,tree,false);
        var args=new ArrayList<>(List.of("commit-tree",tree));
        if(parent!=null) { args.add("-p");args.add(parent); }
        String commit=text(git.run(repository,(message+"\n").getBytes(StandardCharsets.UTF_8),4096,args.toArray(String[]::new)));
        SourceWorkspace.requireCommit(commit);
        protect(repository,commit);
        return new Prepared(commit,tree,true);
    }

    /** 导入平台已获取的 Git 对象；不在此接受 URL 或解析用户 revision 表达式。 */
    public Prepared importCommit(Path repository,Path fetchedRepository,String commit,String parent) {
        SourceWorkspace.requireCommit(commit);
        if(parent!=null) SourceWorkspace.requireCommit(parent);
        git.run(repository,null,16384,"fetch","--no-tags","--no-write-fetch-head","--",
                fetchedRepository.toAbsolutePath().toString(),commit);
        if(parent!=null) {
            try { git.run(repository,null,4096,"merge-base","--is-ancestor",parent,commit); }
            catch(IllegalStateException ex) {
                if(!"SOURCE_GIT_FAILED".equals(ex.getMessage())) throw ex;
                throw new ApiException(HttpStatus.CONFLICT,"SOURCE_IMPORT_DIVERGED","Git 同步与本地修复分叉",
                        Map.of("messageEn","The Git import diverges from local repairs"));
            }
        }
        var entries=entries(repository,commit); // 不支持的对象必须在发布前拒绝。
        validateSize(repository,entries);
        String tree=tree(repository,commit);
        if(parent!=null && tree.equals(tree(repository,parent))) return new Prepared(parent,tree,false);
        protect(repository,commit);
        return new Prepared(commit,tree,true);
    }

    public String tree(Path repository,String commit) {
        SourceWorkspace.requireCommit(commit);
        return text(git.run(repository,null,4096,"rev-parse","--verify",commit+"^{tree}"));
    }

    /** 提交的第一父提交哈希（根提交返回空串）；校验入参与结果均为 40/64 位十六进制。 */
    public String parentOf(Path repository,String commit) {
        SourceWorkspace.requireCommit(commit);
        String parent=text(git.run(repository,null,4096,"rev-parse","--verify",commit+"^"));
        if(!parent.matches("[0-9a-f]{40}|[0-9a-f]{64}"))return "";
        return parent;
    }

    /** 平台提交与上游提交分别验证，不能将展开提交与远端作直接快进比较。 */
    public Prepared importExpanded(Path repository, Path fetched, String commit, String parent,
            cn.rvport.backend.source.submodule.GitOrigin incoming,
            cn.rvport.backend.source.SourceRevisionView previous, boolean importedHead) {
        var old = previous.gitOrigin();
        String oldUpstream = old == null ? previous.gitCommit() : old.upstreamCommit();
        String oldUrl = old == null ? previous.gitUrl() : old.repositoryUrl();
        if (!importedHead || !cn.rvport.backend.source.submodule.SubmoduleUrl.normalize(oldUrl).equals(incoming.repositoryUrl())
                || old != null && !parent.equals(old.importedManagedCommit())) throw diverged();
        SourceWorkspace.requireCommit(commit); SourceWorkspace.requireCommit(parent);
        git.run(repository,null,65536,"fetch","--no-tags","--no-write-fetch-head","--",fetched.toAbsolutePath().toString(),commit);
        try { git.run(repository,null,4096,"merge-base","--is-ancestor",oldUpstream,incoming.upstreamCommit()); }
        catch (IllegalStateException failure) { if (!"SOURCE_GIT_FAILED".equals(failure.getMessage())) throw failure; throw diverged(); }
        var entries=entries(repository,commit); validateSize(repository,entries);
        String tree=tree(repository,commit);
        if (!tree.equals(incoming.expandedTree())) throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
        if (old != null && old.sourceFingerprint().equals(incoming.sourceFingerprint())) {
            if (!old.expandedTree().equals(tree)) throw SourceWorkspace.conflict("SOURCE_INPUT_SUPERSEDED");
            return new Prepared(parent,tree,false);
        }
        String published = new SubmoduleTree(git,this).commit(repository,tree,parent,incoming.manifestId().toString());
        return new Prepared(published,tree,true);
    }

    private static ApiException diverged() {
        return new ApiException(HttpStatus.CONFLICT,"SOURCE_IMPORT_DIVERGED","上游来源或本地修复发生分叉，不能覆盖",
                Map.of("messageEn","The upstream source or local repairs diverged; overwriting is not allowed"));
    }

    /**
     * 把补丁应用到指定目录（git apply，stdin 喂补丁，经 -C 切目录；不经 index/仓库/过滤器）。
     * checkOnly=true 仅 --check 预检不落内容；补丁与目录内容冲突等非零退出统一转
     * SOURCE_WORKSPACE_CHANGED 409（快进守卫的用户语义：工作区已变化，请刷新后重试），
     * 超时/输出超限等非适用性失败原样上抛。
     */
    public void applyPatch(Path directory,byte[] patch,boolean checkOnly) {
        try {
            git.run(null,patch,(int)Math.min(MAX_TREE_BYTES,Integer.MAX_VALUE),
                    "-C",directory.toAbsolutePath().normalize().toString(),
                    "apply","--whitespace=nowarn",checkOnly?"--check":"-");
        } catch(IllegalStateException failure) {
            if("SOURCE_GIT_FAILED".equals(failure.getMessage())) throw SourceWorkspace.conflict("SOURCE_WORKSPACE_CHANGED");
            throw failure;
        }
    }

    /**
     * 补丁是否已经应用过（fix round 1 幂等判定）：对目录内容做 {@code git apply --check --reverse}
     * ——反向补丁可套用即目录内容等于"补丁后"状态。返回 false 不区分"未应用/分叉"，调用方仍以
     * 正向 apply 的结果为准。
     */
    public boolean patchApplied(Path directory,byte[] patch) {
        try {
            git.run(null,patch,(int)Math.min(MAX_TREE_BYTES,Integer.MAX_VALUE),
                    "-C",directory.toAbsolutePath().normalize().toString(),
                    "apply","--check","--reverse","--whitespace=nowarn","-");
            return true;
        } catch(IllegalStateException failure) {
            if("SOURCE_GIT_FAILED".equals(failure.getMessage())) return false;
            throw failure;
        }
    }

    /** 运行 Git 的 source 子树是项目发布的唯一代码输入；拒绝用户 revision 表达式。 */
    public String runSourceTree(Path repository,String commit) {
        SourceWorkspace.requireCommit(commit);
        String tree=text(git.run(repository,null,4096,"rev-parse","--verify",commit+":source"));
        SourceWorkspace.requireCommit(tree);
        if(!"tree".equals(text(git.run(repository,null,4096,"cat-file","-t",tree))))
            throw invalid();
        return tree;
    }

    /** 原样提交运行目录的三棵业务树，不经过 index、attributes、filters 或 hooks。 */
    public String snapshotRun(Path workspace,String parent,String message,boolean force) throws IOException {
        Path repository=workspace.resolve(".git");
        long[] budget={0,0};
        try(var root=new ByteArrayOutputStream()) {
            for(String part:List.of("baseline","input","source")) {
                String tree=writeTree(repository,workspace.resolve(part),budget,!part.equals("input"));
                root.write(("040000 tree "+tree+"\t"+part+"\0").getBytes(StandardCharsets.UTF_8));
            }
            String tree=text(git.run(repository,root.toByteArray(),4096,"mktree","-z"));
            if(parent!=null) SourceWorkspace.requireCommit(parent);
            if(!force && parent!=null && tree.equals(tree(repository,parent)))return parent;
            var arguments=new ArrayList<>(List.of("commit-tree",tree));
            if(parent!=null)arguments.addAll(List.of("-p",parent));
            String commit=text(git.run(repository,(message+"\n").getBytes(StandardCharsets.UTF_8),4096,arguments.toArray(String[]::new)));
            protect(repository,commit);
            git.run(repository,null,4096,"update-ref","-m",message,"HEAD",commit,parent==null?"0".repeat(40):parent);
            git.run(repository,null,4096,"read-tree",commit);
            return commit;
        }
    }

    public void protect(Path repository,String commit) {
        SourceWorkspace.requireCommit(commit);
        git.run(repository,null,4096,"update-ref","refs/rvport/objects/"+commit,commit);
    }

    public void alignHead(Path repository,String commit) {
        SourceWorkspace.requireCommit(commit);
        git.run(repository,null,4096,"update-ref","refs/heads/managed",commit);
    }

    public List<Entry> entries(Path repository,String commit) {
        SourceWorkspace.requireCommit(commit);
        byte[] raw=git.run(repository,null,16*1024*1024,"ls-tree","-r","-z",commit);
        var result=new ArrayList<Entry>();
        var links=new SourceLinks();
        var names=new java.util.HashSet<String>();
        for(String entry:SourceLinks.decode(".",raw).split("\u0000")) {
            if(entry.isEmpty()) continue;
            int tab=entry.indexOf('\t');
            if(tab<0) throw invalid();
            String path=entry.substring(tab+1);requirePath(path);
            if (!names.add(path)) throw unsupported(path);
            String[] metadata=entry.substring(0,tab).split(" ");
            if(metadata.length!=3 || !"blob".equals(metadata[1])
                    || !("100644".equals(metadata[0]) || "100755".equals(metadata[0]) || SourceLinks.MODE.equals(metadata[0]))) throw unsupported(path);
            SourceWorkspace.requireCommit(metadata[2]);
            if (SourceLinks.MODE.equals(metadata[0])) {
                if (size(repository,metadata[2]) > SourceLinks.MAX_TARGET)
                    throw SourceLinks.invalid(path,"SYMLINK_TARGET_INVALID");
                byte[] bytes=git.run(repository,null,4096,"cat-file","blob",metadata[2]);
                links.add(path,SourceLinks.decode(path,bytes));
            }
            result.add(new Entry(path,metadata[0],metadata[2]));
            if(result.size()>MAX_FILES) throw tooLarge();
        }
        for (var path:names) {
            for(int pos=path.indexOf('/');pos>=0;pos=path.indexOf('/',pos+1))
                if (names.contains(path.substring(0,pos))) throw unsupported(path);
        }
        links.validate();
        return List.copyOf(result);
    }

    public byte[] blob(Path repository,String object) {
        SourceWorkspace.requireCommit(object);
        if(size(repository,object)>MAX_FILE_BYTES) throw tooLarge();
        return git.run(repository,null,MAX_FILE_BYTES,"cat-file","blob",object);
    }

    public long blobSize(Path repository,String object) {SourceWorkspace.requireCommit(object);return size(repository,object);}

    public String diff(Path repository,String base,String target,List<String> paths,java.time.Duration remaining) {
        SourceWorkspace.requireCommit(base);SourceWorkspace.requireCommit(target);
        var arguments=new ArrayList<>(List.of("--literal-pathspecs","diff","--no-ext-diff","--no-textconv","--no-color","--find-renames=100%","--unified=3",base,target,"--"));
        for(String path:paths) {requirePath(path);arguments.add(path);}
        return new String(git.run(repository,null,16*1024*1024,remaining,arguments.toArray(String[]::new)),StandardCharsets.UTF_8);
    }

    public void materialize(Path repository,String commit,Path target) throws IOException {
        var entries=entries(repository,commit);validateSize(repository,entries);
        // 必须为平台新建目录，不能覆盖历史快照或跟随已有链接。
        Files.createDirectory(target);
        for(var entry:entries) {
            if (SourceLinks.MODE.equals(entry.mode())) continue;
            Path file=target.resolve(entry.path()).normalize();
            if(!file.startsWith(target.normalize())) throw invalid();
            Files.createDirectories(file.getParent());
            byte[] content=blob(repository,entry.blob());rejectLfsAt(content,entry.path());
            Files.write(file,content,StandardOpenOption.CREATE_NEW);
            if("100755".equals(entry.mode())) {
                var permissions=Files.getPosixFilePermissions(file);
                permissions.add(PosixFilePermission.OWNER_EXECUTE);permissions.add(PosixFilePermission.GROUP_EXECUTE);
                permissions.add(PosixFilePermission.OTHERS_EXECUTE);Files.setPosixFilePermissions(file,permissions);
            }
        }
        for (Entry entry:entries) {
            if (!SourceLinks.MODE.equals(entry.mode())) continue;
            Path file=target.resolve(entry.path());
            Files.createDirectories(file.getParent());
            SourceLinks.create(file,SourceLinks.decode(entry.path(),blob(repository,entry.blob())));
        }
    }

    private String writeTree(Path repository,Path root,long[] budget,boolean allowLinks) throws IOException {
        var links = new SourceLinks();
        String tree=writeTree(repository,root,budget,root,links,allowLinks);
        links.validate();
        return tree;
    }

    private String writeTree(Path repository,Path directory,long[] budget,Path root,SourceLinks links,boolean allowLinks) throws IOException {
        if(Files.isSymbolicLink(directory) || !Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS)) throw unsupported();
        try(var children=Files.list(directory);var tree=new ByteArrayOutputStream()) {
            for(Path child:children.sorted(Comparator.comparing(path->path.getFileName().toString())).toList()) {
                String name=child.getFileName().toString();requirePath(name);
                String mode,type,object;
                if(Files.isSymbolicLink(child)) {
                    if (!allowLinks) throw unsupported();
                    String value=SourceLinks.read(child);
                    links.add(root.relativize(child).toString(),value);
                    byte[] content=value.getBytes(StandardCharsets.UTF_8);
                    if (++budget[0]>MAX_FILES || (budget[1]+=content.length)>MAX_TREE_BYTES) throw tooLarge();
                    mode=SourceLinks.MODE; type="blob";
                    object=text(git.run(repository,content,4096,"hash-object","-w","--stdin"));
                } else if(Files.isDirectory(child,LinkOption.NOFOLLOW_LINKS)) {
                    mode="040000";type="tree";object=writeTree(repository,child,budget,root,links,allowLinks);
                    // Git 不表达空目录；避免物化后再次提交产生仅空目录差异。
                    if(text(git.run(repository,null,4096,"cat-file","-s",object)).equals("0"))continue;
                } else {
                    if(!Files.isRegularFile(child,LinkOption.NOFOLLOW_LINKS)) throw unsupported();
                    long size=Files.size(child);
                    if(size>MAX_FILE_BYTES || ++budget[0]>MAX_FILES || (budget[1]+=size)>MAX_TREE_BYTES) throw tooLarge();
                    byte[] content;
                    try(var channel=Files.newByteChannel(child,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
                        var buffer=ByteBuffer.allocate(Math.toIntExact(size));
                        while(buffer.hasRemaining() && channel.read(buffer)!=-1) { }
                        if(buffer.hasRemaining() || channel.read(ByteBuffer.allocate(1))!=-1) throw new IOException("SOURCE_FILE_CHANGED");
                        content=buffer.array();
                    }
                    rejectLfs(content);
                    mode=Files.isExecutable(child)?"100755":"100644";type="blob";
                    object=text(git.run(repository,content,4096,"hash-object","-w","--stdin"));
                }
                tree.write((mode+" "+type+" "+object+"\t"+name+"\0").getBytes(StandardCharsets.UTF_8));
            }
            return text(git.run(repository,tree.toByteArray(),4096,"mktree","-z"));
        }
    }

    public long validateSize(Path repository,List<Entry> entries) {
        long total=0;
        for(var entry:entries) {
            long size=size(repository,entry.blob());
            if(size>MAX_FILE_BYTES || (total+=size)>MAX_TREE_BYTES) throw tooLarge();
            if(size<1024 && !SourceLinks.MODE.equals(entry.mode())) rejectLfsAt(blob(repository,entry.blob()),entry.path());
        }
        return total;
    }
    private long size(Path repository,String object) {
        return Long.parseLong(text(git.run(repository,null,4096,"cat-file","-s",object)));
    }
    static void requirePath(String path) {
        if(path==null || path.isBlank() || path.startsWith("/") || path.contains("\\") || path.contains(":") || path.indexOf('\0')>=0)
            throw invalid();
        for(String part:path.split("/",-1)) {
            if(part.isEmpty() || part.equals(".") || part.equals("..") || part.equalsIgnoreCase(".git")) throw invalid();
        }
    }
    private static void rejectLfs(byte[] content) {
        String prefix=new String(content,0,Math.min(content.length,128),StandardCharsets.UTF_8);
        if(prefix.startsWith("version https://git-lfs.github.com/spec/v1")) throw unsupported();
    }
    private static void rejectLfsAt(byte[] content,String path) {
        try {rejectLfs(content);} catch(ApiException unsupported) {throw unsupported(path);}
    }
    private static String text(byte[] bytes) { return new String(bytes,StandardCharsets.UTF_8).trim(); }
    private static ApiException invalid() {
        return new ApiException(HttpStatus.BAD_REQUEST,"SOURCE_REQUEST_INVALID","源码路径或对象无效",Map.of("messageEn","Invalid source path or object"));
    }
    private static ApiException unsupported() {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,"SOURCE_OBJECT_UNSUPPORTED","源码含不支持的对象或外部内容",Map.of("messageEn","Unsupported source object or external content"));
    }
    private static ApiException unsupported(String path) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,"SOURCE_OBJECT_UNSUPPORTED","源码含不支持的对象或外部内容",
                Map.of("messageEn","Unsupported source object or external content","relativePath",path));
    }
    private static ApiException tooLarge() {
        return new ApiException(HttpStatus.PAYLOAD_TOO_LARGE,"SOURCE_PAYLOAD_TOO_LARGE","源码超出资源限制",Map.of("messageEn","Source exceeds resource limits"));
    }
}
