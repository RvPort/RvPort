package cn.rvport.backend.kb;

import cn.rvport.backend.common.error.ApiException;
import cn.rvport.backend.common.path.ServerPathException;
import cn.rvport.backend.common.path.ServerPathGuard;
import cn.rvport.backend.kb.FindingCodeContextResponse.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.util.*;
import org.springframework.http.HttpStatus;

/** 只保留选区附近的行。摘要与窗口来自同一条字节流，未校验的内容不会返回。 */
public record KbPinnedSource(String file, int start, int left, int end, int right, String sha) {
    private static final int MAX=65536;

    static String section(String type,String key) {
        if (type==null && key==null) return "FACT";
        if (key!=null && !key.isBlank() && key.length()<=512) {
            if ("stepId".equals(type)) return "STEPS";
            if ("occurrenceId".equals(type)) return "OCCURRENCES";
        }
        throw new ApiException(HttpStatus.BAD_REQUEST,"FINDING_QUERY_INVALID","选择参数无效 / Invalid location selector");
    }

    static ApiException unavailable() {
        return new ApiException(HttpStatus.NOT_FOUND,"FINDING_SOURCE_LOCATION_UNAVAILABLE",
                "无可用源码位置 / Source location unavailable");
    }

    private static ApiException unreadable() {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY,"FINDING_SOURCE_RANGE_UNREADABLE",
                "无法展示此范围 / Cannot display source range");
    }

    public FindingCodeContextResponse read(Path root, FindingView finding) {
        return read(root,finding.id(),finding.scanRunId(),finding.sourceRevisionId());
    }

    FindingCodeContextResponse read(Path root, UUID id, UUID runId, UUID revisionId) {
        try {
            var path=ServerPathGuard.resolveExistingRelativeFileUnderRoot(root.toAbsolutePath().normalize(),file);
            var digest=KbEvidenceRows.digest();
            var lines=new TreeMap<Integer,String>();
            int last=end>start && right==1 ? end-1 : end;
            if (start<1 || last<start || left<1 || right<1 || (start==end && right<left)) throw unreadable();
            int limit=(int)Math.min((long)last+20,(long)start+255);
            boolean truncated=limit<last;
            try (var stream=new BufferedInputStream(new DigestInputStream(Files.newInputStream(path),digest),65536)) {
                var buffer=new ByteArrayOutputStream();
                int number=1;
                for (int b; (b=stream.read())!=-1; ) {
                    if (number<start-20 || number>limit) {
                        if (b=='\n') number++;
                        continue;
                    }
                    if (b=='\n') {
                        lines.put(number++,decode(buffer));
                        buffer.reset();
                    } else {
                        if (buffer.size()>=4*MAX) throw unreadable();
                        buffer.write(b);
                    }
                }
                if (buffer.size()>0) lines.put(number,decode(buffer));
            }
            if (!sha.equals(HexFormat.of().formatHex(digest.digest())))
                throw new ApiException(HttpStatus.CONFLICT,"FINDING_SOURCE_DIGEST_MISMATCH",
                    "源码与扫描版本不符 / Source differs from scan");
            editorColumn(lines.get(start),left);
            if (last<=limit) {
                if (!lines.containsKey(last)) throw unreadable();
                if (end==last) editorColumn(lines.get(last),right);
            }
            int lo=start,hi=Math.min(last,limit);
            int used=0;
            for (int i=start;i<=hi;i++) {
                used+=lines.get(i).length();
                if (used>MAX) {
                    if (i==start) throw unreadable();
                    hi=i-1;
                    truncated=true;
                    break;
                }
            }
            int first=lines.firstKey(),finalLine=lines.lastKey();
            while (hi-lo+1<256 && (lo>first || hi<finalLine)) {
                boolean before=lo>first && (hi==finalLine || start-lo<=hi-last);
                int i=before?lo-1:hi+1;
                used+=lines.get(i).length();
                if (used>MAX) break;
                if (before) lo--; else hi++;
            }
            var result=new ArrayList<CodeLine>();
            for (int i=lo;i<=hi;i++) result.add(new CodeLine(i,lines.get(i),i>=start && i<=last));
            return new FindingCodeContextResponse(id,runId,file,20,20,lo,hi,start,last,
                    result,revisionId,sha,new MapSpan(new Point(start,left),new Point(end,right)),
                    "utf8-byte",truncated || lo>first || hi<finalLine);
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw unreadable();
        } catch (IOException | ServerPathException e) {
            throw new ApiException(HttpStatus.NOT_FOUND,"FINDING_SOURCE_FILE_NOT_FOUND",
                    "固定源码不可用 / Pinned source unavailable");
        }
    }

    static String decode(ByteArrayOutputStream bytes) throws IOException {
        var data=bytes.toByteArray();
        int len=data.length;
        if (len>0 && data[len-1]=='\r') len--;
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data,0,len)).toString();
    }

    public static int editorColumn(String text,int column) {
        if (text==null) throw unreadable();
        int offset=1;
        for (int i=0;i<text.length();) {
            if (offset==column) return i+1;
            int cp=text.codePointAt(i);
            offset+=cp<128?1:cp<2048?2:cp<65536?3:4;
            i+=Character.charCount(cp);
        }
        if (offset!=column) throw unreadable();
        return text.length()+1;
    }
}
