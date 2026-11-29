package com.doubledimple.ociserver.service.nginx.support;

/**
 * 行级 diff: "  ctx" / "- removed" / "+ added"，按行做最长公共子序列（沿用旧 NginxConfigServiceImpl 的实现）
 */
public final class LineDiff {

    private static final int MAX_LINES = 4000;

    private LineDiff() {
    }

    public static String diff(String oldText, String newText) {
        String[] a = oldText == null || oldText.isEmpty() ? new String[0] : oldText.split("\n", -1);
        String[] b = newText == null || newText.isEmpty() ? new String[0] : newText.split("\n", -1);
        if (a.length > MAX_LINES || b.length > MAX_LINES) {
            return "- (内容过大，省略 diff)\n";
        }
        int n = a.length, m = b.length;
        int[][] dp = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                if (a[i].equals(b[j])) {
                    dp[i][j] = dp[i + 1][j + 1] + 1;
                } else {
                    dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        int i = 0, j = 0;
        while (i < n && j < m) {
            if (a[i].equals(b[j])) {
                sb.append("  ").append(a[i]).append("\n");
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                sb.append("- ").append(a[i]).append("\n");
                i++;
            } else {
                sb.append("+ ").append(b[j]).append("\n");
                j++;
            }
        }
        while (i < n) {
            sb.append("- ").append(a[i++]).append("\n");
        }
        while (j < m) {
            sb.append("+ ").append(b[j++]).append("\n");
        }
        return sb.toString();
    }
}
