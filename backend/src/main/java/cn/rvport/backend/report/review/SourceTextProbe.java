package cn.rvport.backend.report.review;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/** 仅用于决定能否向复核提供原字节。猜测的字符集不作为浏览编码。 */
enum SourceTextProbe {
    BINARY, AMBIGUOUS, LEGACY, UTF16_LE, UTF16_BE;

    private static final String[] MAGIC = {"7f454c46","89504e470d0a1a0a","504b0304","1f8b","ffd8ff",
            "25504446","47494638","4d5a9000","425a68","fd377a585a00","28b52ffd","52617221"};

    static SourceTextProbe classify(byte[] bytes) {
        int n = Math.min(8192, bytes.length);
        String prefix = HexFormat.of().formatHex(bytes, 0, Math.min(8,n));
        for (String magic : MAGIC) if (prefix.startsWith(magic)) return BINARY;
        if (n == 0) return LEGACY;
        int even = 0, odd = 0, controls = 0, printable = 0;
        for (int i=0; i<n; i++) {
            int b = bytes[i] & 255;
            if (b == 0) {
                if ((i & 1) == 0) even++; else odd++;
            } else if (control(b)) controls++;
            else if (b < 127) printable++;
        }
        boolean bom = prefix.startsWith("fffe") || prefix.startsWith("feff");
        if (bom || even + odd > 0) {
            boolean little = bom ? prefix.startsWith("fffe") : odd > even;
            if (bytes.length % 2 != 0 || !bom && (Math.max(even,odd) * 6 < n || Math.min(even,odd) > 0)) return BINARY;
            try {
                var decoder = (little ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_16BE).newDecoder();
                var text = decoder.decode(ByteBuffer.wrap(bytes,0,n));
                if (text.chars().anyMatch(c -> control(c) || c==0xffff || c==0xfffe)) return BINARY;
                // 短二进制样本也可能恰好严格解码成功。无 BOM 时至少要有两个 ASCII 文本字符。
                if (!bom && text.chars().filter(c -> c>=32 && c<127).limit(2).count()<2) return BINARY;
                return little ? UTF16_LE : UTF16_BE;
            } catch (CharacterCodingException malformed) {
                return BINARY;
            }
        }
        if (controls * 50 > n) return BINARY;
        return printable * 5 >= n ? LEGACY : AMBIGUOUS;
    }

    private static boolean control(int c) {
        return c == 127 || c < 32 && c != '\t' && c != '\r' && c != '\n' && c != '\f';
    }
}
