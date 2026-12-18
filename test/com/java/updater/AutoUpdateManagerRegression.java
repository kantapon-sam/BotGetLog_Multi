package com.java.updater;

public final class AutoUpdateManagerRegression {

    private AutoUpdateManagerRegression() {
    }

    public static void main(String[] args) {
        assertOrder(1, "1.2.52", "1.2.51-zte1");
        assertOrder(-1, "v1.2.49-zte1", "1.2.52");
        assertOrder(0, "1.2.52+build.77", "v1.2.52");
        assertOrder(0, "1.2.52", "1.2.52-zte1");
        assertOrder(1, "1.2.52", "1.2.51");
        assertOrder(1, "1.2.100", "1.2.99");
        String json = "{\"assets\":["
                + "{\"url\":\"https://api.github.com/repos/acme/demo/releases/assets/101\","
                + "\"name\":\"other.zip\"},"
                + "{\"url\":\"https://api.github.com/repos/acme/demo/releases/assets/202\","
                + "\"name\":\"BotGetLog_Multi-dist-1.1.43.zip\"}]}";

        assertEquals(
                "https://api.github.com/repos/acme/demo/releases/assets/202",
                AutoUpdateManager.findGitHubAssetApiUrl(
                        json, "BotGetLog_Multi-dist-1.1.43.zip"));
        assertEquals("", AutoUpdateManager.findGitHubAssetApiUrl(json, "missing.zip"));
        assertEquals("", AutoUpdateManager.findGitHubAssetApiUrl("", "missing.zip"));
        System.out.println("PASS AutoUpdateManagerRegression");
    }

    private static void assertOrder(int expected, String left, String right) {
        int order = Integer.signum(AutoUpdateManager.compareVersions(left, right));
        if (order != expected) {
            throw new AssertionError(left + " vs " + right + " gave " + order);
        }
    }

    private static void assertEquals(String expected, String actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected [" + expected + "] but was [" + actual + "]");
        }
    }
}
