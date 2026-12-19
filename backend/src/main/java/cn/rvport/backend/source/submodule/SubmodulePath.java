package cn.rvport.backend.source.submodule;

/** Git 路径采用仓库相对 POSIX 表达，不接受平台目录或 revision 表达式。 */
public final class SubmodulePath {
    private SubmodulePath() { }
    public static String require(String value) {
        if (value == null || value.isBlank() || value.length() > 4096 || value.startsWith("/")
                || value.contains("\\") || value.contains(":") || value.chars().anyMatch(c -> c < 32 || c == 127)) throw invalid();
        for (String part : value.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.equalsIgnoreCase(".git")) throw invalid();
        }
        return value;
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("SOURCE_SUBMODULE_INPUT_REJECTED"); }
}
