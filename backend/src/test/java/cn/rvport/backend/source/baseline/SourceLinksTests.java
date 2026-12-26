package cn.rvport.backend.source.baseline;

import static org.assertj.core.api.Assertions.*;
import cn.rvport.backend.common.error.ApiException;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.apache.commons.compress.archivers.tar.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourceLinksTests {
    @TempDir Path temp;

    @Test void checksIntermediateTargetsBeforeDotDotAndInvalidatesPreviousResolutions() {
        var links = new SourceLinks();
        links.add("d/one","../ok");
        links.add("d/back","..");
        links.add("entry","d/back/ok");
        links.add("unknown","dir/missing");
        links.add("middle","entry");
        links.add("safe","middle");
        links.validate();
        links.add("escape","d/back/../secret");
        assertThatThrownBy(links::validate).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo("SOURCE_OBJECT_UNSUPPORTED");
            assertThat(e.details()).containsEntry("mode","120000").containsEntry("relativePath","escape")
                    .containsEntry("reasonCode","SYMLINK_OUTSIDE_PROJECT").containsKey("messageEn");
            assertThat(e.details().toString()).doesNotContain("secret");
        });
        var dangling = new SourceLinks();
        dangling.add("a","absent/../data");
        dangling.validate();
        dangling.add("absent",".");
        assertThatThrownBy(dangling::validate).isInstanceOf(ApiException.class);
    }

    @Test void unsafeBytesTargetsAndLimitsFailClosed() {
        for (String value : List.of("", "/etc/passwd", "C:/absolute","a\\b", "target\0", ".Git/config",
                "../back", "missing/../../x", "x".repeat(4096))) {
            var links = new SourceLinks();
            assertThatThrownBy(() -> {links.add("x",value);links.validate();}).isInstanceOf(ApiException.class);
        }
        assertThatThrownBy(()->SourceLinks.decode("a",new byte[]{(byte)0xff})).isInstanceOf(ApiException.class);
        var loop = new SourceLinks();
        loop.add("loop","loop");
        loop.add("indirect","loop/../../outside");
        assertThatThrownBy(loop::validate).isInstanceOf(ApiException.class);
        var deep = new SourceLinks();
        for(int i=0;i<300;i++) deep.add("n"+i, "n"+(i+1));
        // 共享解析缓存不应让深度限制依赖 HashMap 的迭代顺序。
        assertThatThrownBy(deep::validate).isInstanceOf(ApiException.class);
        var limited = new SourceLinks(2);
        limited.add("x","one/two/three");
        assertThatThrownBy(limited::validate).isInstanceOf(ApiException.class);
        var large = new SourceLinks();
        for(int i=0;i<4000;i++) large.add("alias"+i, "./target");
        large.add("target","./missing");
        large.validate();
        assertThatThrownBy(()->SourceLinks.check(temp.resolve("absent"))).isInstanceOf(ApiException.class);
    }

    @Test void cyclesRemainLeavesAndGenuineGitChangesRoundTrip() throws Exception {
        var git = new ManagedSourceGit(new ManagedGitProcess());
        Path repo=temp.resolve("r.git"), dir=Files.createDirectory(temp.resolve("source"));
        git.initialize(repo);
        Files.createDirectory(dir.resolve("d"));
        Files.writeString(dir.resolve("d/f"),"same");
        var raw=Map.of("d/back","..","alias","d","nested","alias/f","a","b","b","a","self","self",
                "dangling","missing", "special","./d//","unicode","路径 空格 ","long","s".repeat(130));
        for(var e:raw.entrySet()) SourceLinks.create(dir.resolve(e.getKey()),e.getValue());
        var first=git.prepare(repo,dir,null,"initial");
        var copy=temp.resolve("copy");
        git.materialize(repo,first.commit(),copy);
        var copy2=Files.createDirectory(temp.resolve("second"));
        SourceLinks.copyTree(copy,copy2);
        for(var e:raw.entrySet()) {
            assertThat(SourceLinks.read(copy.resolve(e.getKey()))).isEqualTo(e.getValue());
            assertThat(SourceLinks.read(copy2.resolve(e.getKey()))).isEqualTo(e.getValue());
        }
        assertThat(git.prepare(repo,copy,first.commit(),"same").changed()).isFalse();
        assertThat(Files.readString(copy.resolve("nested"))).isEqualTo("same");
        Files.delete(copy.resolve("nested"));
        Files.writeString(copy.resolve("nested"),"same");
        var change=git.prepare(repo,copy,first.commit(),"mode");
        assertThat(change.changed()).isTrue();
        assertThat(git.diff(repo,first.commit(),change.commit(),List.of("nested"),java.time.Duration.ofSeconds(5)))
                .contains("120000","100644");
        var out = new ByteArrayOutputStream();
        try(var tar=new TarArchiveOutputStream(out)) {
            assertThat(SourceTar.write(dir,tar)).isEqualTo(new SourceTar.Counts(raw.size()+1,4));
        }
        var found=new HashMap<String,String>();
        try(var tar=new TarArchiveInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            TarArchiveEntry item;
            while((item=tar.getNextEntry())!=null) {
                if(item.isSymbolicLink()) {
                    assertThat(item.getSize()).isZero();
                    found.put(item.getName(),item.getLinkName());
                } else assertThat(found).isEmpty();
            }
        }
        assertThat(found).isEqualTo(raw);
        Path extracted=Files.createDirectory(temp.resolve("extract"));
        Process untar=new ProcessBuilder("tar","xf","-","-C",extracted.toString()).start();
        try(var pipe=untar.getOutputStream()){out.writeTo(pipe);}
        assertThat(untar.waitFor()).isZero();
        for(var e:raw.entrySet()) assertThat(SourceLinks.read(extracted.resolve(e.getKey()))).isEqualTo(e.getValue());
        assertThat(git.prepare(repo,extracted,first.commit(),"archive").changed()).isFalse();
    }

    @Test void upstreamLinkUpdatesRequireFastForwardAndNeverChangeAnOlderSnapshot() throws Exception {
        var git=new ManagedSourceGit(new ManagedGitProcess());
        Path a=temp.resolve("remote.git"), b=temp.resolve("local.git");
        git.initialize(a);
        git.initialize(b);
        Path src=Files.createDirectory(temp.resolve("files"));
        Files.writeString(src.resolve("real"),"first");
        Path link=Files.createSymbolicLink(src.resolve("alias"),Path.of("real"));
        var start=git.prepare(a,src,null,"add");
        git.importCommit(b,a,start.commit(),null);
        assertThat(git.importCommit(b,a,start.commit(),start.commit()).changed()).isFalse();
        Files.delete(link);
        Files.createSymbolicLink(link,Path.of("./real"));
        var next=git.prepare(a,src,start.commit(),"link text");
        var update=git.importCommit(b,a,next.commit(),start.commit());
        assertThat(update.commit()).isEqualTo(next.commit());
        assertThat(git.diff(b,start.commit(),next.commit(),List.of(),java.time.Duration.ofSeconds(5)))
                .contains("-real","+./real");
        Path old=temp.resolve("old");
        git.materialize(b,start.commit(),old);
        assertThat(SourceLinks.read(old.resolve("alias"))).isEqualTo("real");
        Files.writeString(old.resolve("real"),"local");
        var local=git.prepare(b,old,start.commit(),"local");
        assertThatThrownBy(()->git.importCommit(b,a,next.commit(),local.commit()))
                .isInstanceOfSatisfying(ApiException.class,e->assertThat(e.code()).isEqualTo("SOURCE_IMPORT_DIVERGED"));
        assertThatThrownBy(()->SourceLinks.create(link,"./real//")).isInstanceOf(IOException.class);
        assertThat(SourceLinks.crosses(link,link)).isTrue();
        Path pipe=src.resolve("pipe");
        assertThat(new ProcessBuilder("mkfifo",pipe.toString()).start().waitFor()).isZero();
        assertThatThrownBy(()->SourceLinks.check(src)).isInstanceOf(IOException.class);
    }

    @Test void rejectsAncestorAliasAndWorktreeControlLinks() throws Exception {
        Path from=Files.createDirectories(temp.resolve("from")), to=Files.createDirectories(temp.resolve("to"));
        Files.createDirectories(from.resolve("sub"));
        Files.writeString(from.resolve("sub/f"),"must-not-copy");
        Files.createSymbolicLink(to.resolve("sub"),Path.of("."));
        assertThatThrownBy(()->SourceLinks.copyTree(from,to)).isInstanceOf(ApiException.class);
        assertThat(to.resolve("f")).doesNotExist();
        Files.createSymbolicLink(from.resolve("sub/out"),Path.of("../../out"));
        assertThatThrownBy(()->SourceLinks.check(from)).isInstanceOf(ApiException.class);
        var cmd=new ManagedGitProcess();
        var git=new ManagedSourceGit(cmd);
        cmd.run(null,null,4096,"init","--template=",temp.toString());
        for(var part:List.of("source","baseline","input")) Files.createDirectory(temp.resolve(part));
        Files.createSymbolicLink(temp.resolve("input/x"),Path.of("x"));
        assertThatThrownBy(()->git.snapshotRun(temp,null,"test",true)).isInstanceOf(ApiException.class);
        Files.delete(temp.resolve("input/x"));
        Files.createSymbolicLink(temp.resolve("source/x"),Path.of("../input/x"));
        assertThatThrownBy(()->git.snapshotRun(temp,null,"test",true)).isInstanceOf(ApiException.class);
    }
}
