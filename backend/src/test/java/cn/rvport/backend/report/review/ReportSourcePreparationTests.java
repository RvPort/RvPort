package cn.rvport.backend.report.review;

import cn.rvport.backend.artifact.*;
import cn.rvport.backend.report.ReportGenerateInput;
import cn.rvport.backend.report.review.ReportSourceSnapshotService.File;
import cn.rvport.backend.source.*;
import cn.rvport.backend.task.*;
import cn.rvport.backend.worker.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.services.s3.model.S3Exception;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReportSourcePreparationTests {
    @TempDir Path tmp;
    final UUID project=UUID.randomUUID(), revision=UUID.randomUUID(), report=UUID.randomUUID(), attempt=UUID.randomUUID();
    final ObjectMapper mapper=new ObjectMapper();
    final SourceRepository revisions=mock(SourceRepository.class);
    final ReportSourceMaterializer materializer=mock(ReportSourceMaterializer.class);
    final StoredArtifactRepository records=mock(StoredArtifactRepository.class);
    final ObjectStorageService objects=mock(ObjectStorageService.class);
    final TaskExecutionContext ctx=mock(TaskExecutionContext.class);
    final SourceRevisionView pinned=view(project,revision);
    SourceRevisionView view(UUID owner, UUID id) {
        return new SourceRevisionView(id,owner,SourceRevisionType.ARCHIVE,null,null,null,null,null,null,null,null,false,null,null);
    }
    final ReportSourcePreparation prep=new ReportSourcePreparation(new StoredArtifactService(objects,records,mapper),
            revisions,materializer,mapper);
    Path root,ws;

    @BeforeEach void setup() throws Exception {
        var task=new TaskView(UUID.randomUUID(),project,"REPORT_GENERATE",TaskStatus.RUNNING,0,null,UUID.randomUUID(),
                null,null,null,null,60,null,null,0);
        when(ctx.task()).thenReturn(task);
        when(ctx.input(ReportGenerateInput.class)).thenReturn(new ReportGenerateInput(project,revision,report));
        when(ctx.attemptId()).thenReturn(attempt);
        when(revisions.findById(revision)).thenReturn(Optional.of(pinned));
        root=Files.createDirectory(tmp.resolve("fixed"));
        when(materializer.prepare(pinned)).thenReturn(new ReportSourceMaterializer.Materialized(root,root,"fixed"));
    }

    static String key(String path) {return SourceSelection.hash(path.getBytes(StandardCharsets.UTF_8));}
    static File special(String path,String reason) {return new File(key(path),path,null,null,null,false,reason);}
    static File special(String path) {return special(path,"INVALID_UTF8");}
    ReportSourcePreparation.Prepared prepare(String digest,List<File> files) throws Exception {
        ws=Files.createTempDirectory(tmp,"attempt");
        Files.createDirectory(ws.resolve("input"));
        var source=new ReportSourceSnapshotService.Manifest(revision,digest,files,digest==null?"SOURCE_NOT_CAPTURED":null);
        return prep.prepare(new ReportReviewManifest(project,revision,"ctx",ReportMode.AI_ENHANCED,null,
                source,List.of(),null,null),ws,ctx);
    }
    ReportSourcePreparation.Prepared prepare(File... files) throws Exception {return prepare("fixed",List.of(files));}
    void write(String name,byte[] bytes) throws Exception {
        Path file=root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.write(file,bytes);
    }
    @Test void fourCasesShareOneRecoveryAndPublishNoOtherFiles() throws Exception {
        var files=new ArrayList<File>();
        for(var sample:SpecialSources.fixtures()) {
            write(sample.path(),sample.bytes());
            files.add(special(sample.path()));
        }
        write("not-selected",new byte[]{42});
        var prepared=prepare("fixed",files);
        verify(materializer,only()).prepare(pinned);
        verifyNoInteractions(records,objects);
        assertThat(root).doesNotExist();
        assertThat(prepared.source().resolve("not-selected")).doesNotExist();
        var meta=ws.resolve("input/source-metadata.json");
        assertThat(prepared.summary()).containsEntry("skipped",2).containsEntry("rawFiles",2)
                .containsEntry("attemptId",attempt).containsEntry("reportId",report)
                .containsEntry("metadataSha256",SourceSelection.hash(Files.readAllBytes(meta)));
        assertThat(prepared.summary().toString()).doesNotContain("windows.hpp",tmp.toString());
        assertThat(Files.readString(meta)).doesNotContain("int fft","pragma once");
        var json=mapper.readTree(meta.toFile());
        assertThat(json.path("version").asInt()).isOne();
        int i=0;
        for(var sample:SpecialSources.fixtures()) {
            var row=json.path("files").get(i++);
            assertThat(row.get("path").asText()).isEqualTo(sample.path());
            assertThat(row.get("available").asBoolean()).isEqualTo(sample.text());
            Path delivered=prepared.source().resolve(sample.path());
            if (sample.text()) {
                assertThat(Files.readAllBytes(delivered)).isEqualTo(sample.bytes());
                assertThat(row.get("sha256").asText()).isEqualTo(SourceSelection.hash(sample.bytes()));
            } else {
                assertThat(delivered).doesNotExist();
                assertThat(row.has("sha256")).isFalse();
            }
        }
    }

    @Test void linksUnknownAndSizes() throws Exception {
        Files.createDirectories(root.resolve("dir"));
        write("dir/x","test".getBytes());
        for (String[] pair:List.of(new String[]{"link","dir/x"},new String[]{"deep","dir"},
                new String[]{"cycle","cycle"},new String[]{"broken","gone"}))
            Files.createSymbolicLink(root.resolve(pair[0]),Path.of(pair[1]));
        byte[] edge=new byte[10*1024*1024]; Arrays.fill(edge,(byte)'a');
        write("edge",edge);
        write("over",Arrays.copyOf(edge,edge.length+1));
        assertThat(ReportSourcePreparation.read(new ByteArrayInputStream(new byte[edge.length+22]),ctx)).hasSize(edge.length+1);
        write("amb",new byte[]{-1,-5,-6,-7});
        var result=prepare(special("link"),special("deep/x"),special("cycle"),special("broken"),special("dir/x"),
                special("missing"),special("edge"),special("over"),special("amb"),special("path","PATH_UNSAFE"),
                special("old","FILE_TOO_LARGE"),special("future","NEW"));
        assertThat(result.raw()).containsExactlyInAnyOrder("edge","dir/x");
        assertThat(result.summary().get("reasons")).isEqualTo(Map.of("SKIP_UNSAFE",5,"SKIP_SIZE",2,
                "SKIP_AMBIGUOUS",1,"RAW_TEXT",2,"SOURCE_UNAVAILABLE",1,"SKIP_UNKNOWN",1));
    }

    @Test void wideTextAndBinary() throws Exception {
        var list=new ArrayList<File>();
        for(String encoding:List.of("UTF-16BE","UTF-16LE","UTF-16","UTF-8","x-UTF-16LE-BOM")) {
            String name="a\"b\n"+encoding;
            write(name,"// 测试\r\nint main() {}\r\n".getBytes(encoding));
            list.add(special(name,"BINARY_FILE"));
        }
        var p=prepare("fixed",list);
        var meta=mapper.readTree(ws.resolve("input/source-metadata.json").toFile());
        for(int i=0;i<list.size();i++) {
            String name=list.get(i).path();
            assertThat(meta.at("/files/"+i+"/path").asText()).isEqualTo(name);
            assertThat(Files.readAllBytes(p.source().resolve(name))).isEqualTo("// 测试\r\nint main() {}\r\n".getBytes(name.substring(4)));
        }
        assertThat(SourceTextProbe.classify(new byte[0])).isEqualTo(SourceTextProbe.LEGACY);
        for (String bytes:List.of("fffe00d8","000000","00000000","01020304","504b0304","7f454c46","fffe0000","00ff00ffffffeeeeeeee","00ff00ff"))
            assertThat(SourceTextProbe.classify(HexFormat.of().parseHex(bytes))).as(bytes).isEqualTo(SourceTextProbe.BINARY);
    }

    @Test void noFallbackForUncapturedOrMissing() throws Exception {
        assertThat(prepare(null,List.of()).uncaptured()).isTrue();
        assertThat(prepare(null,List.of(special("x"))).gaps()).contains("x");
        when(revisions.findById(revision)).thenReturn(Optional.empty());
        assertThat(prepare(special("x")).gaps()).contains("x");
        verifyNoInteractions(materializer);
        when(revisions.findById(revision)).thenReturn(Optional.of(pinned));
        when(materializer.prepare(pinned)).thenThrow(new IOException("SOURCE_COMMIT_UNAVAILABLE"),
                new IOException("SOURCE_OBJECT_IDENTITY_MISMATCH"),new IOException("private"));
        assertThat(prepare(special("x")).gaps()).contains("x");
        fails("SOURCE_CONTENT_CHANGED",false,special("x"));
        fails("REPORT_SOURCE_IO_FAILED",true,special("x"));
    }

    void fails(String code,boolean retry,File... files) {
        assertThatThrownBy(()->prepare(files)).isInstanceOfSatisfying(ReportAiFailure.class,error->{
            assertThat(error.getMessage()).isEqualTo(code);
            assertThat(error.diagnostics()).containsEntry("phase","SOURCE_PREPARE").containsEntry("attemptId",attempt)
                    .containsEntry("reportId",report).containsEntry("retryable",retry).containsKeys("message","messageEn");
            assertThat(error.diagnostics().toString()).doesNotContain("private","password",tmp.toString());
            assertThat(new TaskRetryPolicy().shouldRetry(code,new TaskExecutionException(code,"safe",error))).isEqualTo(retry);
        });
    }
    @Test void manifestPreflight() {
        var valid=new File(key("a"),"a","hash",2,UUID.randomUUID(),true,null);
        for (String path:List.of("","/a","D:/p","\\p","../x","a/../b","./x","x//y","a","a/b","a\0bad"))
            fails("REPORT_SOURCE_PATH_UNSAFE",false,valid,special(path));
        fails("REPORT_SOURCE_MANIFEST_INVALID",false,new File("fake","x",null,null,null,false,null));
        fails("REPORT_SOURCE_MANIFEST_INVALID",false,new File(key("x"),"x",null,null,null,true,null));
        fails("REPORT_SOURCE_MANIFEST_INVALID",false,new File(key("x"),"x",null,null,UUID.randomUUID(),true,null));
        verifyNoInteractions(objects,records,materializer);
    }
    @Test void missingManagedCommitDoesNotSwitchToAnotherRevision() throws Exception {
        when(materializer.prepare(pinned)).thenThrow(new IllegalStateException("SOURCE_GIT_FAILED"),
                new IllegalStateException("internal"));
        assertThat(prepare(special("x")).gaps()).containsExactly("x");
        assertThatThrownBy(()->prepare(special("x"))).hasMessage("internal");
        verify(revisions,times(2)).findById(revision);
        verifyNoMoreInteractions(revisions);
    }
    @Test void fixedIdentityAndHash() throws Exception {
        when(revisions.findById(revision)).thenReturn(Optional.of(view(UUID.randomUUID(),revision)),
                Optional.of(view(project,UUID.randomUUID())),Optional.of(pinned));
        fails("SOURCE_CONTENT_CHANGED",false,special("x"));
        fails("SOURCE_CONTENT_CHANGED",false,special("x"));
        assertThatThrownBy(()->prepare("other",List.of(special("x")))).hasMessage("SOURCE_CONTENT_CHANGED");
        assertThat(root).doesNotExist();
        write("x",new byte[]{42});
        fails("SOURCE_CONTENT_CHANGED",false,new File(key("x"),"x","fake",null,null,false,"INVALID_UTF8"));
    }
    @Test void storageFailuresAreScopedAndRecoverable() throws Exception {
        String k=key("f"), hash=key("hello");
        UUID id=UUID.randomUUID();
        var file=new File(k,"f",hash,1,id,true,null);
        fails("ARTIFACT_NOT_FOUND",false,file);
        assertThat(new TaskRetryPolicy().shouldRetry("ARTIFACT_NOT_FOUND",new IllegalArgumentException())).isTrue();
        var view=new StoredArtifactView(id,project,null,StoredArtifactOwnerType.SOURCE_REVISION,UUID.randomUUID(),
                "SOURCE_"+k,"b","o","text/plain",5,hash,Map.of("sourceRevisionId",revision.toString(),"fileKey",k,"contentHash",hash),null);
        when(records.findById(id)).thenReturn(Optional.of(view));
        when(objects.open("b","o")).thenThrow(new ObjectStorageException("private",S3Exception.builder().statusCode(404).build()),
                new ObjectStorageException("private",new java.net.SocketTimeoutException()),
                new ObjectStorageException("private",new java.net.ConnectException()),
                new ObjectStorageException("private",S3Exception.builder().statusCode(503).build()))
                .thenReturn(new ByteArrayInputStream("wrong".getBytes()),new ByteArrayInputStream(new byte[0]),
                        new ByteArrayInputStream("hello".getBytes()));
        fails("ARTIFACT_OBJECT_NOT_FOUND",false,file);
        for(int i=0;i<3;i++) fails("REPORT_SOURCE_STORAGE_FAILED",true,file);
        fails("SOURCE_CONTENT_CHANGED",false,file);
        fails("SOURCE_CONTENT_CHANGED",false,file);
        assertThat(Files.readString(prepare(file).source().resolve("f"))).isEqualTo("hello");
        verifyNoInteractions(materializer);
    }
    @Test void artifactScope() {
        var file=new File(key("x"),"x","hash",1,UUID.randomUUID(),true,null);
        for(int i=0;i<9;i++) {
            var v=new StoredArtifactView(i==0?null:file.artifactId(),i==1?null:project,null,
                    i==2?null:StoredArtifactOwnerType.SOURCE_REVISION,UUID.randomUUID(),
                    i==3?"wrong":"SOURCE_"+file.fileKey(),"b","o","text/plain",10485761L,i==7?"wrong":"hash",
                    Map.of("sourceRevisionId",i==4?"wrong":revision.toString(),"fileKey",i==5?"wrong":file.fileKey(),
                           "contentHash",i==6?"wrong":"hash"),null);
            when(records.findById(file.artifactId())).thenReturn(Optional.of(v));
            fails("SOURCE_CONTENT_CHANGED",false,file);
        }
        verifyNoInteractions(objects);
    }
    @Test void cancellationAndLostLeaseCloseRecovery() throws Exception {
        doThrow(new TaskAttemptLostException()).when(ctx).throwIfCancellationRequested();
        assertThatThrownBy(()->prepare(special("x"))).isInstanceOf(TaskAttemptLostException.class);
        assertThat(root).doesNotExist();
        when(ctx.isCancellationRequested()).thenReturn(true);
        doThrow(new TaskCancelledException("cancel")).when(ctx).throwIfCancellationRequested();
        assertThatThrownBy(()->prepare(special("x"))).isInstanceOf(TaskCancelledException.class);
        verify(materializer,only()).prepare(pinned);
    }
}
