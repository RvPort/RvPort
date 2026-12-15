package cn.rvport.backend.report.review;

import cn.rvport.backend.artifact.StoredArtifactService;
import cn.rvport.backend.worker.TaskExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;

/** 一次任务物化一次固定源码和完整证据；批次仅替换有界索引，不重复复制源码。 */
final class ReportAiWorkspace implements AutoCloseable {
    record ObjectRef(String ref,String path,long bytes,String hash,String kind,String chunks,String chunksHash) { }
    private final Path root;
    private final ObjectMapper mapper;
    private final ReportAiBudget budget;
    private final TaskExecutionContext context;
    private final Map<String,String> hashes=new LinkedHashMap<>();
    private final Map<String,ObjectRef> objects=new LinkedHashMap<>();
    private final Map<UUID,String> details=new HashMap<>(),analyses=new HashMap<>();
    private final Map<String,Integer> lines=new HashMap<>();
    private final Map<String,String> sourceHashes=new HashMap<>();
    private final Map<String,String> sourceRefs=new HashMap<>();
    private final List<String> sourceIndexes=new ArrayList<>();
    private final Map<UUID,Set<String>> allowed=new LinkedHashMap<>();
    private long bytes;
    ReportAiWorkspace(ObjectMapper mapper,ReportAiBudget budget,TaskExecutionContext context) throws IOException {
        this.mapper=mapper;this.budget=budget;this.context=context;root=Files.createTempDirectory("rvport-report-review-");
    }
    Path root(){return root;}
    long bytes(){return bytes;}
    Map<UUID,Set<String>> allowed(List<ReviewItemSnapshot> items) {
        Map<UUID,Set<String>> result=new LinkedHashMap<>();for(var item:items)result.put(item.id(),allowed.get(item.id()));return result;
    }
    void prepare(ReportReviewManifest manifest,ReportAiBatchPlan plan,StoredArtifactService artifacts) throws IOException {
        prepare(manifest,plan,artifacts,null);
    }
    void prepare(ReportReviewManifest manifest,ReportAiBatchPlan plan,StoredArtifactService artifacts,
            cn.rvport.backend.kb.KbEvidenceReader reader) throws IOException {
        Files.createDirectories(root.resolve("input/objects"));Files.createDirectories(root.resolve("source"));Files.createDirectories(root.resolve("output"));
        for(var file:manifest.source().files()) {
            context.throwIfCancellationRequested();if(!file.contextAvailable() || file.artifactId()==null)continue;
            String path="source/"+file.path();Path target=root.resolve(path).normalize();
            if(!target.startsWith(root.resolve("source")) || target.equals(root.resolve("source")) || sourceHashes.containsKey(file.path()))
                throw ReportAiFailure.invalid("REPORT_SOURCE_PATH_UNSAFE");
            try(var input=artifacts.download(file.artifactId()).resource().getInputStream();var output=output(path)) {input.transferTo(output);}
            String hash=ReportSourceMaterializer.hashFile(target);
            if(!hash.equals(file.contentHash()))throw ReportAiFailure.invalid("SOURCE_CONTENT_CHANGED");
            hashes.put(path,hash);sourceHashes.put(file.path(),hash);lines.put(file.path(),countLines(target));
            String ref="source:"+SourceSelection.hash(file.path().getBytes(StandardCharsets.UTF_8));
            sourceRefs.put(file.path(),ref);register(ref,path,"SOURCE");
        }
        var sourcePage=new ByteArrayOutputStream();int sourcePageIndex=0;
        for(var file:manifest.source().files()) {
            var row=new LinkedHashMap<String,Object>();row.put("path",file.path());row.put("fileKey",file.fileKey());
            row.put("sourceRef",sourceRefs.get(file.path()));row.put("contentHash",file.contentHash());row.put("totalLines",lines.get(file.path()));
            row.put("contextAvailable",sourceRefs.containsKey(file.path()));row.put("reasonCode",file.reasonCode());
            byte[] encoded=(mapper.writeValueAsString(row)+"\n").getBytes(StandardCharsets.UTF_8);
            if(encoded.length>budget.maxIndexPageBytes())throw ReportAiFailure.invalid("REPORT_AI_INDEX_INVALID");
            if(sourcePage.size()>0 && sourcePage.size()+encoded.length>budget.maxIndexPageBytes()) {
                sourceIndexes.add(writeSourcePage(sourcePageIndex++,sourcePage));sourcePage.reset();
            }
            sourcePage.write(encoded);
        }
        if(sourcePage.size()>0)sourceIndexes.add(writeSourcePage(sourcePageIndex,sourcePage));
        Map<UUID,String> runRefs=new HashMap<>();
        if(manifest.selection()!=null)for(var source:manifest.selection().sources()) {
            if(source.runId()==null)continue;
            if(runRefs.containsKey(source.runId()))throw ReportAiFailure.invalid("REPORT_AI_REVIEW_INPUT_INVALID");
            String ref="analysis:"+source.runId();String path="input/objects/run-"+source.runId()+".json";
            writeJson(path,Map.of("runId",source.runId(),"type",source.type(),"execution",source.execution()));
            register(ref,path,"ANALYSIS");runRefs.put(source.runId(),ref);
        }
        for(var batch:plan.batches())for(var item:batch) {
            context.throwIfCancellationRequested();String ref="detail:"+item.id(),path="input/objects/item-"+item.id()+".json";
            // 导航摘要可缩略，完整事实（含标题与人工说明）按原结构流式保存，读分页可无损重组。
            try {writeJson(path,materialize(item,reader));register(ref,path,"EVIDENCE");}
            catch(ReportAiFailure failure) {
                var identity=new LinkedHashMap<String,Object>();identity.put("itemId",item.id());
                if(item.sourceRunId()!=null)identity.put("sourceRunId",item.sourceRunId());throw failure.context(identity);
            }
            details.put(item.id(),ref);
            if(runRefs.containsKey(item.sourceRunId()))analyses.put(item.id(),runRefs.get(item.sourceRunId()));
            var evidence=new LinkedHashSet<String>();evidence.add("analysis:"+item.id());
            int end=item.endLine()==null?(item.startLine()==null?0:item.startLine()):item.endLine();
            if(item.relativePath()!=null && Objects.equals(sourceHashes.get(item.relativePath()),item.sourceContentHash())
                    && sourceHashes.containsKey(item.relativePath()) && item.startLine()!=null && item.startLine()>0
                    && end>=item.startLine() && end<=lines.get(item.relativePath()))
                evidence.add("source:"+item.fileKey()+":"+item.sourceContentHash()+":"+item.startLine()+"-"+end);
            allowed.put(item.id(),Set.copyOf(evidence));
        }
        String classFile=ReportEvidenceReader.class.getName().replace('.','/')+".class";
        var jarManifest=new Manifest();jarManifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION,"1.0");
        jarManifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS,ReportEvidenceReader.class.getName());
        try(var jar=new JarOutputStream(output("input/reader.jar"),jarManifest);var input=ReportEvidenceReader.class.getResourceAsStream("/"+classFile)) {
            if(input==null)throw ReportAiFailure.invalid("REPORT_AI_READER_UNAVAILABLE");
            jar.putNextEntry(new JarEntry(classFile));input.transferTo(jar);jar.closeEntry();
        }
        remember("input/reader.jar");
    }
    void batch(ReportReviewManifest manifest,ReportAiBatchPlan plan,int index) throws IOException {
        verify();
        // 上批输出不可充当本批成功；公共 input/source 文件始终复用同一只读树。
        ReportSourceMaterializer.remove(root.resolve("output"));Files.createDirectory(root.resolve("output"));
        List<String> obsolete=hashes.keySet().stream().filter(p->p.startsWith("input/index-") || p.equals("input/findings.jsonl")
                || p.equals("input/manifest.json") || p.equals("input/registry.properties")).toList();
        for(String path:obsolete){bytes-=Files.size(root.resolve(path));Files.delete(root.resolve(path));hashes.remove(path);}
        var registry=new Properties();var indexFiles=new ArrayList<String>();var page=new ByteArrayOutputStream();
        int pageIndex=0;
        for(var item:plan.batches().get(index)) {
            var row=new LinkedHashMap<String,Object>();row.put("inputId",item.id());row.put("title",shortText(item.title()));
            row.put("titleEn",shortText(item.titleEn()));row.put("relativePath",shortText(item.relativePath()));
            row.put("navigationOnly",true);row.put("detailRef",details.get(item.id()));row.put("analysisRef",analyses.get(item.id()));
            row.put("sourceRef",sourceRefs.get(item.relativePath()));row.put("startLine",item.startLine());row.put("endLine",item.endLine());
            row.put("sourceAvailable",allowed.get(item.id()).size()>1);row.put("evidenceRefs",allowed.get(item.id()));
            byte[] line=(mapper.writeValueAsString(row)+"\n").getBytes(StandardCharsets.UTF_8);
            if(line.length>budget.maxIndexPageBytes())throw ReportAiFailure.invalid("REPORT_AI_INDEX_INVALID");
            if(page.size()>0 && page.size()+line.length>budget.maxIndexPageBytes()) {
                indexFiles.add(writePage(pageIndex++,page));page.reset();
            }
            page.write(line);include(registry,details.get(item.id()));include(registry,analyses.get(item.id()));
        }
        if(page.size()>0)indexFiles.add(writePage(pageIndex,page));
        // 固定源码全文可按已登记文件引用查阅，无法通过读取器任意访问宿主文件。
        for(String ref:sourceRefs.values())include(registry,ref);
        try(var output=output("input/registry.properties")){registry.store(output,"RvPort fixed batch references");}remember("input/registry.properties");
        var data=new LinkedHashMap<String,Object>();data.put("schemaVersion",ReportAiBudget.PROTOCOL);data.put("readerVersion",ReportAiBudget.READER);
        data.put("planDigest",plan.digest());data.put("batchIndex",index);data.put("sourceRevisionId",manifest.sourceRevisionId());
        data.put("sourceDigest",manifest.source().sourceDigest());data.put("expectedCount",plan.batches().get(index).size());
        data.put("indexFiles",indexFiles);data.put("sourceRoot","source");data.put("outputFile","output/results.jsonl");
        data.put("sourceIndexFiles",sourceIndexes);
        data.put("readerCommand","java -jar input/reader.jar REF [BYTE_CURSOR] [SOURCE_START_LINE] [SOURCE_END_LINE]");
        data.put("budget",budget);writeJson("input/manifest.json",data);remember("input/manifest.json");
    }
    void verify() throws IOException {
        for(var entry:hashes.entrySet()) {
            context.throwIfCancellationRequested();Path file=root.resolve(entry.getKey());
            if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || !entry.getValue().equals(ReportSourceMaterializer.hashFile(file)))
                throw ReportAiFailure.invalid("REPORT_AI_INPUT_MODIFIED");
        }
    }
    private void include(Properties registry,String ref) {
        if(ref==null)return;var object=objects.get(ref);
        registry.setProperty(ref,Base64.getUrlEncoder().withoutPadding().encodeToString(object.path().getBytes(StandardCharsets.UTF_8))
                +"|"+object.bytes()+"|"+object.hash()+"|"+object.kind()+"|"+budget.maxReadBytes()+"|"
                +Base64.getUrlEncoder().withoutPadding().encodeToString(object.chunks().getBytes(StandardCharsets.UTF_8))+"|"+object.chunksHash());
    }
    private String writePage(int index,ByteArrayOutputStream page) throws IOException {
        String path=index==0?"input/findings.jsonl":"input/index-"+index+".jsonl";
        try(var output=output(path)){page.writeTo(output);}remember(path);return path;
    }
    private String writeSourcePage(int index,ByteArrayOutputStream page) throws IOException {
        String path="input/source-index-"+index+".jsonl";
        try(var output=output(path)){page.writeTo(output);}remember(path);return path;
    }
    private void register(String ref,String path,String kind) throws IOException {
        remember(path);String chunks="input/objects/chunks-"+SourceSelection.hash(ref.getBytes(StandardCharsets.UTF_8))+".bin";
        try(var input=Files.newInputStream(root.resolve(path));var output=output(chunks)) {
            byte[] block;while((block=input.readNBytes(4096)).length>0)output.write(HexFormat.of().parseHex(SourceSelection.hash(block)));
        }
        remember(chunks);
        if(objects.putIfAbsent(ref,new ObjectRef(ref,path,Files.size(root.resolve(path)),hashes.get(path),kind,chunks,hashes.get(chunks)))!=null)
            throw ReportAiFailure.invalid("REPORT_AI_REVIEW_INPUT_INVALID");
    }
    private void remember(String path) throws IOException {hashes.put(path,ReportSourceMaterializer.hashFile(root.resolve(path)));}
    @SuppressWarnings("unchecked")
    Object materialize(ReviewItemSnapshot item,cn.rvport.backend.kb.KbEvidenceReader reader) {
        var version=ReportSnapshotStore.reference(item.originalSnapshot());
        if(version==null) return item;
        var row=mapper.convertValue(item,LinkedHashMap.class);
        var original=(Map<String,Object>)row.get("originalSnapshot");
        var evidence=(Map<String,Object>)original.get("evidence");
        evidence.put("finding",reader.full(version,item.sourceRefId()));
        return row;
    }
    private void writeJson(String path,Object value) throws IOException {
        try(var output=output(path)){mapper.writeValue(output,value);}
        catch(IOException failure) {
            for(Throwable cause=failure;cause!=null;cause=cause.getCause())if(cause instanceof ReportAiFailure typed)throw typed;
            throw failure;
        }
    }
    private OutputStream output(String path) throws IOException {
        Path file=root.resolve(path);Files.createDirectories(file.getParent());
        return new FilterOutputStream(Files.newOutputStream(file,StandardOpenOption.CREATE_NEW)) {
            @Override public void write(int value) throws IOException {charge(1);out.write(value);}
            @Override public void write(byte[] data,int offset,int length) throws IOException {charge(length);out.write(data,offset,length);}
        };
    }
    private void charge(long length) throws IOException {
        context.throwIfCancellationRequested();long maximum=budget.maxWorkspaceBytes()-budget.maxBatchOutputBytes();
        if(length>maximum-bytes)throw new ReportAiFailure("REPORT_AI_REVIEW_INPUT_TOO_LARGE","MATERIALIZE","SIZE",
                Math.addExact(bytes,length),maximum,"bytes",true);
        bytes+=length;
    }
    private static String shortText(String value){if(value==null)return null;return value.codePointCount(0,value.length())<=160?value:value.substring(0,value.offsetByCodePoints(0,160))+"…";}
    private static int countLines(Path file) throws IOException {
        int count=0,previous=-1;
        try(var reader=Files.newBufferedReader(file,StandardCharsets.UTF_8)) {
            int value;while((value=reader.read())!=-1){if(count==0)count=1;if(value=='\r' || value=='\n' && previous!='\r')count++;previous=value;}
        }
        return count;
    }
    @Override public void close() throws IOException {ReportSourceMaterializer.remove(root);}
}
