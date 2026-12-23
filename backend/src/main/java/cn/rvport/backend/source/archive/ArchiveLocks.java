package cn.rvport.backend.source.archive;

import cn.rvport.backend.source.baseline.*;
import cn.rvport.backend.source.submodule.SubmoduleFailure;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/** 上传元数据只提供锁定证据。Git 只打开平台初始化的临时裸仓库。 */
final class ArchiveLocks {
    private static final Pattern DATA = Pattern.compile(
            "(?:.*/)?\\.git(?:/modules/.+)?/(?:HEAD|refs/heads/.+|packed-refs|objects/(?:[a-f0-9]{2}/[a-f0-9]{38}|pack/pack-[a-f0-9]{40}\\.pack))");
    private static final Pattern SHA = Pattern.compile("[a-f0-9]{40}");
    private final Path root, evidence, archive;
    private final String name;
    private final SourceArchiveExtractor extractor;
    private final ManagedSourceGit git;
    private final ManagedGitProcess process;
    private final SubmoduleTree trees;
    private final Map<Path,Parent> parents = new HashMap<>();
    record Parent(Path repository,String commit) {}

    ArchiveLocks(Path root,Path scratch,Path archive,String name,SourceArchiveExtractor extractor,
                 ManagedSourceGit git,ManagedGitProcess process,SubmoduleTree trees) {
        this.root=root;
        this.evidence=scratch.resolve("evidence");
        this.archive=archive;
        this.name=name;
        this.extractor=extractor;
        this.git=git;
        this.process=process;
        this.trees=trees;
    }

    static boolean allowed(String path) {
        return path.endsWith("/.git") || DATA.matcher(path).matches();
    }

    static SubmoduleFailure unavailable(String path,String reason) {
        return new SubmoduleFailure("SOURCE_ARCHIVE_SUBMODULE_LOCK_UNAVAILABLE","SUBMODULE_DISCOVERY",path,null,reason,false);
    }

    String locked(Path dir,Path expectedModules,String mount,String url,String path) {
        Parent parent;
        try {
            if (!Files.exists(evidence)) {
                Files.createDirectory(evidence);
                extractor.evidence(archive,name,evidence);
            }
            parent=parents.get(dir);
            if (parent==null) {
                Path meta=metadata(dir,expectedModules);
                String commit=head(meta);
                Path repo=Files.createTempDirectory(evidence.getParent(),"lock-").resolve("repo");
                git.initialize(repo);
                // 从白名单中只转移对象，绝不导入配置、引用、Git 指针或上传的 pack 索引。
                try (var files=Files.walk(meta.resolve("objects"))) {
                    for (Path file:files.filter(Files::isRegularFile).toList()) {
                        Path relative=meta.relativize(file);
                        if (!allowed(".git/"+relative) || relative.getNameCount()!=3) throw new IOException();
                        Path target=repo.resolve(relative);
                        Files.createDirectories(target.getParent());
                        Files.move(file,target);
                        if (file.toString().endsWith(".pack"))
                            process.run(repo,null,4096,"index-pack",target.toString());
                    }
                }
                process.run(repo,null,4096,"fsck","--strict","--no-reflogs","--no-dangling",commit);
                process.run(repo,null,128,"cat-file","-e",commit+"^{commit}");
                parent=new Parent(repo,commit);
                parents.put(dir,parent);
            }
        } catch (IOException | IllegalStateException | IllegalArgumentException ex) {
            throw unavailable(path,"INVALID_PARENT");
        }
        String locked;
        try {
            locked=trees.lockedCommit(parent.repository,parent.commit,mount);
        } catch (SubmoduleFailure | IllegalStateException | IllegalArgumentException ex) {
            throw unavailable(path,"MISSING_GITLINK");
        }
        try {
            if (!url.equals(trees.lockedUrl(parent.repository,parent.commit,mount))) throw unavailable(path,"SOURCE_MISMATCH");
        } catch (SubmoduleFailure | IllegalStateException ex) {
            throw unavailable(path,"SOURCE_MISMATCH");
        }
        return locked;
    }

    private Path metadata(Path dir,Path expected) throws IOException {
        Path meta=evidence.resolve(root.relativize(dir)).resolve(".git");
        if (Files.isDirectory(meta)) return meta;
        String pointer=small(meta);
        if (!pointer.startsWith("gitdir: ") || expected==null) throw new IOException();
        Path mapped=meta.getParent().resolve(pointer.substring(8)).normalize();
        if (!mapped.equals(evidence.resolve(expected)) || !mapped.startsWith(evidence)) throw new IOException();
        return mapped;
    }

    private static String small(Path file) throws IOException {
        if (Files.size(file)>4096) throw new IOException();
        return Files.readString(file).strip();
    }

    static String head(Path meta) throws IOException {
        String value=small(meta.resolve("HEAD"));
        if (value.startsWith("ref: refs/heads/")) {
            String ref=cn.rvport.backend.source.submodule.SubmodulePath.require(value.substring(5));
            if (Files.isRegularFile(meta.resolve(ref))) value=small(meta.resolve(ref));
            else {
                try (var lines=Files.lines(meta.resolve("packed-refs"))) {
                    var matches=lines.filter(s->s.endsWith(" "+ref)).limit(2).toList();
                    if (matches.size()!=1) throw new IOException();
                    value=matches.getFirst().split(" ",2)[0];
                }
            }
        }
        if (!SHA.matcher(value).matches()) throw new IOException();
        return value;
    }
}
