package cn.rvport.backend.source.submodule;

import static org.assertj.core.api.Assertions.*;
import java.util.List;
import java.util.UUID;
import org.jooq.JSONB;
import org.junit.jupiter.api.Test;

class GitOriginTests {
    static final String A="a".repeat(40), B="b".repeat(40), C="c".repeat(40);
    @Test void fingerprintIsCanonicalAndPublishedRevisionDoesNotChangeSourceIdentity() {
        var first=new GitOrigin.Module("vendor/z","","https://example.org/z",A);
        var second=new GitOrigin.Module("vendor/a","","https://example.org/a",B);
        UUID id=UUID.randomUUID();
        var origin=new GitOrigin(id,"flatten-v1","https://EXAMPLE.org/root","dev",A,B,C,null,List.of(first,second));
        var reordered=new GitOrigin(id,"flatten-v1","https://example.org/root","another-ref",A,C,C,null,List.of(second,first));
        assertThat(origin.sourceFingerprint()).isEqualTo(reordered.sourceFingerprint());
        assertThat(origin.submodules()).containsExactly(second,first);
        var published=origin.published(C,C);
        assertThat(published.upstreamCommit()).isEqualTo(A);
        assertThat(published.importedManagedCommit()).isEqualTo(C);
        assertThat(published.sourceFingerprint()).isEqualTo(origin.sourceFingerprint());
        assertThat(GitOriginRepository.decode(JSONB.valueOf(GitOriginRepository.encode(origin)))).isEqualTo(origin);
        assertThat(GitOriginRepository.decode(null)).isNull();
        assertThatThrownBy(()->origin.published(B,A)).hasMessage("SOURCE_GIT_ORIGIN_INVALID");
        assertThatThrownBy(()->origin.submodules().add(first)).isInstanceOf(UnsupportedOperationException.class);
    }
    @Test void rejectsMalformedOrUnboundedSourceFacts() {
        var module=new GitOrigin.Module("lib","","https://example.org/lib",A);
        assertThatThrownBy(()->new GitOrigin(UUID.randomUUID(),"v2","https://example.org/root",null,A,B,C,null,List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new GitOrigin(UUID.randomUUID(),"flatten-v1","https://example.org/root",null,A,B,C,"wrong",List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new GitOrigin(UUID.randomUUID(),"flatten-v1","https://example.org/root","x".repeat(4097),A,B,C,null,List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new GitOrigin(UUID.randomUUID(),"flatten-v1","https://example.org/root",null,A,B,C,null,List.of(module,module))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new GitOrigin.Module("other","parent","https://example.org/lib",A)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->GitOriginRepository.decode(JSONB.valueOf("{}"))).hasMessage("SOURCE_GIT_ORIGIN_INVALID");
        var nested=new GitOrigin.Module("lib/nested","lib","https://example.org/nested",A);
        assertThatThrownBy(()->new GitOrigin(UUID.randomUUID(),"flatten-v1","https://example.org/root",null,A,B,C,null,List.of(nested))).hasMessage("SOURCE_GIT_ORIGIN_INVALID");
        assertThat(new GitOrigin(UUID.randomUUID(),"flatten-v1","https://example.org/root",null,A,B,C,null,List.of(nested,module)).submodules()).hasSize(2);
        var many=java.util.stream.IntStream.range(0,129).mapToObj(i->new GitOrigin.Module("lib"+i,"","https://example.org/lib",A)).toList();
        assertThatThrownBy(()->new GitOrigin(UUID.randomUUID(),"flatten-v1","https://example.org/root",null,A,B,C,null,many)).hasMessage("SOURCE_GIT_ORIGIN_INVALID");
        var large=java.util.stream.IntStream.range(0,128).mapToObj(i->new GitOrigin.Module("库".repeat(1000)+i,"","https://example.org/"+"x".repeat(7000),A)).toList();
        assertThatThrownBy(()->new GitOrigin(UUID.randomUUID(),"flatten-v1","https://example.org/root",null,A,B,C,null,large)).hasMessage("SOURCE_GIT_ORIGIN_INVALID");
    }
    @Test void validatesPathComponentsWithoutRejectingOrdinaryNames() {
        for(String path:List.of("src/file.c","依赖/路径 with spaces.h",".gitmodules"))assertThat(SubmodulePath.require(path)).isEqualTo(path);
        for(String path:java.util.Arrays.asList(null,""," ","/a","a\\b","C:a","a\nq","a\u007fq","a/../b","a/./b","a//b","a/",".GiT/config","x".repeat(4097)))
            assertThatThrownBy(()->SubmodulePath.require(path)).hasMessage("SOURCE_SUBMODULE_INPUT_REJECTED");
    }
    @Test void remoteUrlsAndCredentialScopesAreExplicit() {
        assertThat(SubmoduleUrl.normalize("git@Example.org:team/lib.git")).isEqualTo("ssh://git@example.org/team/lib.git");
        assertThat(SubmoduleUrl.resolve("https://example.org/team/root.git","../lib.git")).isEqualTo("https://example.org/team/lib.git");
        assertThat(SubmoduleUrl.resolve("ssh://git@example.org/team/root.git/","./nested")).isEqualTo("ssh://git@example.org/team/root.git/nested");
        assertThat(SubmoduleUrl.sameCredentialScope("https://example.org/a","https://example.org:443/b")).isTrue();
        assertThat(SubmoduleUrl.sameCredentialScope("http://example.org/a","http://example.org:80/b")).isTrue();
        assertThat(SubmoduleUrl.sameCredentialScope("ssh://git@example.org/a","ssh://git@example.org:22/b")).isTrue();
        for(String other:List.of("http://example.org/b","https://other.org/b","https://example.org:8443/b"))
            assertThat(SubmoduleUrl.sameCredentialScope("https://example.org/a",other)).isFalse();
        assertThat(SubmoduleUrl.sameCredentialScope("ssh://git@example.org/a","ssh://other@example.org/b")).isFalse();
        for(String url:java.util.Arrays.asList(null,"","a b","x\ny","/tmp/repo","file:///repo","ext::cmd","https://u:secret@example.org/a",
                "https://u@example.org/a","ssh://u:secret@example.org/a","https://example.org/a?token=x","https://example.org/a#x",
                "https://example.org","https://example.org:99999/a","https://%/a","C:/temp/a","a\\b","x".repeat(8193)))
            assertThatThrownBy(()->SubmoduleUrl.normalize(url)).hasMessage("SOURCE_SUBMODULE_INPUT_REJECTED");
    }
}
