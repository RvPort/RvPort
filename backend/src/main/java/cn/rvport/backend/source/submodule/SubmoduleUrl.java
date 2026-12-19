package cn.rvport.backend.source.submodule;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Set;

/** 仅处理远程来源；内部受控 Git 对象复制不经过此入口。 */
public final class SubmoduleUrl {
    private SubmoduleUrl() { }
    public static String normalize(String value) {
        if (value == null || value.isBlank() || value.length() > 8192 || value.chars().anyMatch(c -> c <= 32 || c == 127)
                || value.contains("\\")) throw invalid();
        String url = value;
        if (url.startsWith("ext:") || url.startsWith("file:")) throw invalid();
        if (!url.contains("://") && url.matches("(?:[A-Za-z0-9._-]+@)?[A-Za-z0-9.-]+:.+")) {
            int separator = url.indexOf(':');
            if (separator == 1) throw invalid();
            url = "ssh://" + url.substring(0, separator) + "/" + url.substring(separator + 1);
        }
        try {
            URI uri = new URI(url).normalize();
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!Set.of("https", "http", "ssh").contains(scheme) || uri.getHost() == null
                    || uri.getQuery() != null || uri.getFragment() != null || uri.getRawPath() == null
                    || uri.getRawPath().isEmpty() || uri.getPort() > 65535
                    || (uri.getUserInfo() != null && (!scheme.equals("ssh") || !uri.getUserInfo().matches("[A-Za-z0-9._-]+")))) throw invalid();
            return new URI(scheme, uri.getUserInfo(), uri.getHost().toLowerCase(Locale.ROOT), uri.getPort(),
                    uri.getPath(), null, null).toASCIIString();
        } catch (URISyntaxException ex) { throw invalid(); }
    }

    public static String resolve(String parent, String child) {
        String root = normalize(parent);
        if (child != null && (child.startsWith("../") || child.startsWith("./"))) {
            return normalize(URI.create(root + (root.endsWith("/") ? "" : "/")).resolve(child).toString());
        }
        return normalize(child);
    }

    public static boolean sameCredentialScope(String first, String second) {
        URI a = URI.create(normalize(first)), b = URI.create(normalize(second));
        return a.getScheme().equals(b.getScheme()) && a.getHost().equals(b.getHost()) && port(a) == port(b)
                && java.util.Objects.equals(a.getUserInfo(), b.getUserInfo());
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : switch (uri.getScheme()) { case "https" -> 443; case "http" -> 80; default -> 22; };
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("SOURCE_SUBMODULE_INPUT_REJECTED"); }
}
