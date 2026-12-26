package cn.rvport.backend.source.validation;

import cn.rvport.backend.source.baseline.ManagedSourceGit;
import cn.rvport.backend.source.baseline.SourceLinks;
import cn.rvport.backend.source.baseline.SourceWorkspaceRepository;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import org.springframework.stereotype.Component;

/** 对固定 revision 文件逐项验证 Git blob 与 mode；绝不回退到可变工作树或上传包。 */
@Component
public class ValidationSnapshotVerifier {
    private final SourceWorkspaceRepository workspaces;
    private final ManagedSourceGit git;
    public ValidationSnapshotVerifier(SourceWorkspaceRepository workspaces,ManagedSourceGit git) {
        this.workspaces=workspaces;this.git=git;
    }
    public void verify(ValidationSourceSnapshot source,Path root) throws IOException {
        var workspace=workspaces.find(source.projectId()).orElseThrow(ValidationSourceErrors::incomplete);
        Path repository=Path.of(workspace.repositoryPath());
        if(!source.treeHash().equals(git.tree(repository,source.commit())) || Files.isSymbolicLink(root))
            throw ValidationSourceErrors.incomplete();
        var expected=new HashSet<String>();
        for(var entry:git.entries(repository,source.commit())) {
            Path file=root.resolve(entry.path()).normalize();
            if(!file.startsWith(root) || SourceLinks.crosses(root,file.getParent()) || !expected.add(entry.path()))
                throw ValidationSourceErrors.incomplete();
            if(SourceLinks.MODE.equals(entry.mode())) {
                if(!Files.isSymbolicLink(file) || !java.util.Arrays.equals(git.blob(repository,entry.blob()),
                        SourceLinks.read(file).getBytes(StandardCharsets.UTF_8))) throw ValidationSourceErrors.incomplete();
                continue;
            }
            if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)
                    || !file.toRealPath().startsWith(root.toRealPath())
                    || Files.isExecutable(file)!=entry.mode().equals("100755")
                    || !entry.blob().equals(blobHash(file,entry.blob().length()))) throw ValidationSourceErrors.incomplete();
        }
        try(var paths=Files.walk(root)) {
            for(Path file:paths.filter(p->!Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)).toList())
                if(!expected.remove(root.relativize(file).toString().replace('\\','/')))
                    throw ValidationSourceErrors.incomplete();
        }
        if(!expected.isEmpty()) throw ValidationSourceErrors.incomplete();
    }
    private String blobHash(Path file,int length) throws IOException {
        try {
            var hash=MessageDigest.getInstance(length==64?"SHA-256":"SHA-1");
            hash.update(("blob "+Files.size(file)+"\0").getBytes(StandardCharsets.UTF_8));
            try(var input=Files.newInputStream(file)) {
                byte[] buffer=new byte[65536];int count;
                while((count=input.read(buffer))!=-1) hash.update(buffer,0,count);
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
