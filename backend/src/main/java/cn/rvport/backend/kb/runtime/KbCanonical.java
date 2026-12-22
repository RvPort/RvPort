package cn.rvport.backend.kb.runtime;

import cn.rvport.backend.kb.KbEvidenceRows;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;

/** JCS 的对象键按 UTF-16 排序。JDK 25 的最短往返十进制按 ECMAScript 调整指数表示。 */
final class KbCanonical {
    private KbCanonical() {}

    static String ref(String kind, JsonNode value) {
        return kind.charAt(0)+":"+KbEvidenceRows.hash(kind+'\0'+encode(value));
    }

    static String encode(JsonNode value) {
        StringBuilder b = new StringBuilder();
        append(value,b);
        return b.toString();
    }

    private static void append(JsonNode value, StringBuilder b) {
        if (value.isObject()) {
            var keys = new ArrayList<String>();
            value.fieldNames().forEachRemaining(keys::add);
            Collections.sort(keys);
            b.append('{');
            boolean first = true;
            for (var key : keys) {
                if (!first) b.append(',');
                first = false;
                string(key,b);
                append(value.get(key),b.append(':'));
            }
            b.append('}');
        } else if (value.isArray()) {
            b.append('[');
            for (int i=0; i<value.size(); i++) {
                if (i>0) b.append(',');
                append(value.get(i),b);
            }
            b.append(']');
        } else if (value.isTextual()) string(value.textValue(),b);
        else if (value.isFloatingPointNumber()) {
            double d = value.doubleValue();
            if (!Double.isFinite(d)) throw new IllegalArgumentException("non-finite number");
            var number = BigDecimal.valueOf(d).stripTrailingZeros();
            b.append(Math.abs(d)>=1e21 || (d!=0 && Math.abs(d)<1e-6)
                    ? number.toString().replace('E','e') : number.toPlainString());
        } else {
            if (value.isIntegralNumber() && value.bigIntegerValue().abs().bitLength()>53)
                throw new IllegalArgumentException("unsafe integer");
            b.append(value.asText());
        }
    }

    private static void string(String text, StringBuilder b) {
        b.append('"');
        for (int i=0;i<text.length();) {
            int c=text.codePointAt(i);
            i+=Character.charCount(c);
            switch(c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\t' -> b.append("\\t");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                default -> {
                    if (c>=0xd800 && c<=0xdfff) throw new IllegalArgumentException("invalid Unicode");
                    if (c<32) b.append(String.format("\\u%04x",c));
                    else b.appendCodePoint(c);
                }
            }
        }
        b.append('"');
    }
}
