package cn.rvport.backend.kb;

import java.util.List;
import java.util.UUID;

public record FindingCodeContextResponse(
        UUID findingId,
        UUID scanRunId,
        String filePath,
        int contextBefore,
        int contextAfter,
        int startLine,
        int endLine,
        int highlightStartLine,
        int highlightEndLine,
        List<CodeLine> lines,
        UUID sourceRevisionId, String fileSha256, MapSpan span, String columnUnit, Boolean truncated
) {
    public record Point(int line, int column) {}
    public record MapSpan(Point start, Point end) {}
    public FindingCodeContextResponse(UUID findingId,UUID scanRunId,String filePath,int contextBefore,int contextAfter,
            int startLine,int endLine,int highlightStartLine,int highlightEndLine,List<CodeLine> lines) {
        this(findingId,scanRunId,filePath,contextBefore,contextAfter,startLine,endLine,highlightStartLine,
                highlightEndLine,lines,null,null,null,null,null);
    }
    public record CodeLine(
            int lineNumber,
            String text,
            boolean highlighted
    ) {
    }
}
