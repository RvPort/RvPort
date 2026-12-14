package cn.rvport.backend.source.submodule;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/** 通过真实 API/Worker/Git HTTP 验收；必须显式选择本轮专属 Compose。 */
@EnabledIfEnvironmentVariable(named="RVPORT_SUBMODULE_COMPOSE_TEST",matches="true")
class SubmoduleComposeAcceptanceTests {
    @TempDir Path root;
    final ObjectMapper json=new ObjectMapper();
    final HttpClient client=HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).connectTimeout(Duration.ofSeconds(10)).build();
    String base;
    JsonNode request(String method,String path,Object payload)throws Exception {
        var builder=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(30));
        if(!method.equals("GET")){
            JsonNode csrf=request("GET","/api/auth/csrf",null);
            builder.header(csrf.path("headerName").asText(),csrf.path("token").asText()).header("Content-Type","application/json").header("Idempotency-Key",UUID.randomUUID().toString());
        }
        var response=client.send(builder.method(method,payload==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build(),HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).withFailMessage(method+" "+path+" status="+response.statusCode()+" "+response.body()).isBetween(200,299);
        return json.readTree(response.body()).path("data");
    }
    void task(JsonNode created)throws Exception {
        String id=created.path("id").asText();assertThat(id).isNotBlank();Instant deadline=Instant.now().plusSeconds(150);
        while(Instant.now().isBefore(deadline)){
            JsonNode state=request("GET","/api/tasks/"+id,null);String status=state.path("status").asText();
            if(status.equals("SUCCEEDED"))return;
            assertThat(status).withFailMessage(state.toString()).isIn("QUEUED","RUNNING","RETRYING");Thread.sleep(500);
        }
        fail("任务未在截止前完成: "+id);
    }
    ObjectNode body(Object... values){var result=json.createObjectNode();for(int i=0;i<values.length;i+=2)result.set(values[i].toString(),json.valueToTree(values[i+1]));return result;}

    void ordinaryAndArchive(GitSubmoduleResolverTests fixture,String url)throws Exception {
        String plain=fixture.plain(root.resolve("plain.git"),"main.c","int main(){return 0;}\n",null);
        String p=request("POST","/api/projects",Map.of("name","plain-"+UUID.randomUUID())).path("id").asText();
        task(request("POST","/api/projects/"+p+"/sources/git-sync",body("gitUrl",url+"/plain.git")));
        JsonNode source=request("GET","/api/projects/"+p+"/sources",null).path("items").get(0);
        assertThat(source.path("gitCommit").asText()).isEqualTo(plain);assertThat(source.path("gitOrigin").isNull()).isTrue();
        String a=request("POST","/api/projects",Map.of("name","archive-"+UUID.randomUUID())).path("id").asText();
        var zipBytes=new java.io.ByteArrayOutputStream();
        try(var zip=new java.util.zip.ZipOutputStream(zipBytes)){zip.putNextEntry(new java.util.zip.ZipEntry("main.c"));zip.write("int main(){return 0;}\n".getBytes(StandardCharsets.UTF_8));zip.closeEntry();}
        String boundary="fixture"+UUID.randomUUID();var multipart=new java.io.ByteArrayOutputStream();
        multipart.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\"source.zip\"\r\nContent-Type: application/zip\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        multipart.write(zipBytes.toByteArray());multipart.write(("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.UTF_8));
        var csrf=request("GET","/api/auth/csrf",null);
        var response=client.send(HttpRequest.newBuilder(URI.create(base+"/api/projects/"+a+"/sources/archive"))
                .header(csrf.path("headerName").asText(),csrf.path("token").asText()).header("Content-Type","multipart/form-data; boundary="+boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipart.toByteArray())).build(),HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).withFailMessage(response.body()).isEqualTo(200);
        JsonNode ws=request("GET","/api/projects/"+a+"/source-workspace",null);
        assertThat(ws.path("baselineCommit").asText()).isNotBlank().isEqualTo(ws.path("headCommit").asText());
        assertThat(request("GET","/api/projects/"+a+"/sources",null).path("items").get(0).path("gitOrigin").isNull()).isTrue();
    }

    @Test void realImportScanReportManualRepairAndLocalProtection()throws Exception {
        assertThat(System.getenv("RVPORT_ACCEPTANCE_PROJECT")).isEqualTo("rvport-submodule-20261211");
        base="http://rvport-submodule-20261211-backend-1:8080";
        var login=request("POST","/api/auth/login",Map.of("username","admin","password",System.getenv().getOrDefault("RVPORT_ACCEPTANCE_PASSWORD","admin123")));
        if(login.path("user").path("mustChangePassword").asBoolean()){
            request("POST","/api/auth/change-password",Map.of("currentPassword","admin123","newPassword","Submodule123!"));
            request("POST","/api/auth/login",Map.of("username","admin","password","Submodule123!"));
        }
        var fixture=new GitSubmoduleResolverTests();fixture.root=root;var server=fixture.serve();
        try {
            String url="http://rvport-submodule-unit-20261211:"+server.getAddress().getPort();
            ordinaryAndArchive(fixture,url);
            String leaf=fixture.plain(root.resolve("leaf.git"),"leaf.h","#include <immintrin.h>\n__m256d f(__m256d a,__m256d b){ return _mm256_add_pd(a,b); }\n",null);
            String child=fixture.module(root.resolve("child.git"),"../leaf.git",leaf,null);
            String upstream=fixture.module(root.resolve("main.git"),"../child.git",child,null);
            String id=request("POST","/api/projects",Map.of("name","submodule-acceptance-"+UUID.randomUUID(),"sourceArch","x86_64","targetArch","riscv64")).path("id").asText();
            String project="/api/projects/"+id;
            var sync=body("gitUrl",url+"/main.git","gitBranch","master","activate",false);
            task(request("POST",project+"/sources/git-sync",sync));
            JsonNode ws=request("GET",project+"/source-workspace",null),source=request("GET",project+"/sources",null).path("items").get(0);
            String baseline=ws.path("baselineCommit").asText();
            assertThat(ws.path("state").asText()).isEqualTo("READY");assertThat(ws.path("headCommit").asText()).isEqualTo(baseline);
            assertThat(ws.path("initialCommit").asText()).isEqualTo(baseline);assertThat(baseline).isNotEqualTo(upstream);
            assertThat(source.path("gitOrigin").path("upstreamCommit").asText()).isEqualTo(upstream);
            assertThat(source.path("gitOrigin").path("submodules").size()).isEqualTo(2);
            String files=project+"/source-workspace/commits/"+baseline+"/files";
            JsonNode entry=request("GET",files+"?keyword=leaf.h",null).path("items").get(0);
            String key=entry.path("fileKey").asText();assertThat(key).isNotBlank();
            assertThat(request("GET",files+"/"+key+"/context",null).toString()).contains("_mm256_add_pd");
            task(request("POST",project+"/sources/git-sync",sync));
            assertThat(request("GET",project+"/sources",null).path("total").asInt()).isEqualTo(1);
            assertThat(request("GET",project+"/source-workspace",null).path("baselineGeneration").asLong()).isEqualTo(1);
            task(request("POST",project+"/kb-scans",Map.of("sourceRevisionId",source.path("id").asText(),"language","cpp","sourceArch","x86_64")));
            JsonNode ready=request("GET",project+"/reports/evaluation/readiness",null);
            assertThat(ready.path("canGenerateStandard").asBoolean()).withFailMessage(ready.toString()).isTrue();
            task(request("POST",project+"/reports/evaluation",body("sourceRevisionId",source.path("id").asText(),"mode","STANDARD","selectionToken",ready.path("selectionToken").asText())));
            JsonNode report=request("GET",project+"/reports/evaluation",null).path("items").get(0);
            String reportId=report.path("id").asText();
            assertThat(request("GET","/api/reports/"+reportId+"/source-files?keyword=leaf.h",null).path("total").asInt()).isEqualTo(1);
            ws=request("GET",project+"/source-workspace",null);
            JsonNode session=request("POST",project+"/source-workspace/repair-sessions",body("expectedHeadCommit",baseline,"expectedWorkspaceVersion",ws.path("workspaceVersion").asLong()));
            String sessionId=session.path("sessionId").asText();assertThat(sessionId).isNotBlank();
            long version=session.path("workspaceVersion").asLong();
            JsonNode saved=request("POST",project+"/source-workspace/repair-sessions/"+sessionId+"/commits",
                    body("expectedHeadCommit",baseline,"expectedWorkspaceVersion",version,"summary","修改主代码和依赖","summaryEn","Repair source and dependency",
                            "operations",List.of(Map.of("action","UPSERT","path","manual.c","content","int repaired_main;\n","expectedAbsent",true),
                                    Map.of("action","UPSERT","path","lib/lib/repaired.h","content","int repaired_dependency;\n","expectedAbsent",true))));
            assertThat(saved.path("status").asText()).isEqualTo("PUBLISHED");
            ws=request("GET",project+"/source-workspace",null);assertThat(ws.path("baselineCommit").asText()).isEqualTo(baseline);assertThat(ws.path("state").asText()).isEqualTo("BASELINE_PENDING");
            JsonNode repaired=request("GET",project+"/sources",null).path("items").get(0);
            assertThat(repaired.path("gitOrigin")).isEqualTo(source.path("gitOrigin"));
            JsonNode forbidden=request("POST",project+"/sources/git-sync",sync);String taskId=forbidden.path("id").asText();
            JsonNode failed=null;for(int i=0;i<100;i++){failed=request("GET","/api/tasks/"+taskId,null);if(failed.path("status").asText().equals("FAILED"))break;Thread.sleep(300);}
            assertThat(failed.path("status").asText()).withFailMessage(failed.toString()).isEqualTo("FAILED");assertThat(failed.toString()).contains("SOURCE_IMPORT_DIVERGED");
            assertThat(request("GET",project+"/overview",null).path("sourceWorkspace").path("state").asText()).isEqualTo("BASELINE_PENDING");
            // 历史报告依然读取原始固定树，人工提交不得改写它。
            assertThat(request("GET","/api/reports/"+reportId+"/source-files?keyword=repaired.h",null).path("total").asInt()).isZero();
            Files.writeString(Path.of("target/submodule-compose-result.json"),json.writeValueAsString(Map.of("projectId",id,"reportId",reportId,"upstream",upstream,"baseline",baseline,"repaired",saved,"origin",source.path("gitOrigin"))));
        } finally {server.stop(0);}
    }
}
