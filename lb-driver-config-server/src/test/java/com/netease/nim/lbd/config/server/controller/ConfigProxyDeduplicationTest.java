package com.netease.nim.lbd.config.server.controller;

import com.alibaba.fastjson2.JSONObject;
import com.netease.nim.lbd.config.server.model.SchemaConfig;
import com.netease.nim.lbd.config.server.service.ConfigService;
import com.netease.nim.lbd.config.server.utils.ConfigUtils;
import com.netease.nim.lbd.config.server.utils.MD5Util;
import org.junit.Test;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

import static org.junit.Assert.*;

public class ConfigProxyDeduplicationTest {
    private static final String A = "127.0.0.1:6000";
    private static final String B = "127.0.0.2:6000";
    private static final String C = "127.0.0.3:6000";
    private final SchemaConfig config = new SchemaConfig();

    @Test
    public void parserDeduplicatesTrimmedAddressesInFirstOccurrenceOrder() throws Exception {
        try (ServerSocket first = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
             ServerSocket second = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            String a = "127.0.0.1:" + first.getLocalPort();
            String b = "127.0.0.1:" + second.getLocalPort();
            JSONObject input = new JSONObject();
            input.put("schema", "test");
            input.put("proxy", Arrays.asList(b, " " + a + " ", b, a));
            assertEquals(Arrays.asList(b, a), ConfigUtils.parse(input.toJSONString()).getProxyList());
        }
    }

    @Test
    public void parserStillRejectsEmptyAndInvalidAddresses() {
        assertThrows(IllegalArgumentException.class,
                () -> ConfigUtils.parse("{\"schema\":\"test\",\"proxy\":[]}"));
        assertThrows(IllegalArgumentException.class,
                () -> ConfigUtils.parse("{\"schema\":\"test\",\"proxy\":[\"invalid\"]}"));
    }

    @Test
    public void uniqueListKeepsOriginalSortedJsonDigest() throws Exception {
        ConfigApiController controller = controller(B, A);
        JSONObject response = controller.fetchSqlProxyList(null, "test", null);
        assertEquals(200, response.getIntValue("code"));
        assertEquals(Arrays.asList(A, B), response.get("data"));
        assertEquals(digest(A, B), response.getString("md5"));
        assertEquals(304, controller.fetchSqlProxyList(null, "test", digest(A, B)).getIntValue("code"));
    }

    @Test
    public void duplicateAndOrderChangesKeepDigestAfterCacheExpiry() throws Exception {
        ConfigApiController controller = controller(A, B);
        controller.fetchSqlProxyList(null, "test", null);
        config.setProxyList(Arrays.asList(B, A, B, A));
        expireCache(controller);
        assertEquals(304, controller.fetchSqlProxyList(null, "test", digest(A, B)).getIntValue("code"));
        JSONObject response = controller.fetchSqlProxyList(null, "test", null);
        assertEquals(Arrays.asList(A, B), response.get("data"));
        assertEquals(digest(A, B), response.getString("md5"));
    }

    @Test
    public void actualNodeAdditionAndRemovalChangeDigest() throws Exception {
        ConfigApiController controller = controller(A, B);
        controller.fetchSqlProxyList(null, "test", null);
        config.setProxyList(Arrays.asList(C, B, A, C));
        expireCache(controller);
        JSONObject added = controller.fetchSqlProxyList(null, "test", digest(A, B));
        assertEquals(200, added.getIntValue("code"));
        assertEquals(digest(A, B, C), added.getString("md5"));
        config.setProxyList(Arrays.asList(B, B));
        expireCache(controller);
        JSONObject removed = controller.fetchSqlProxyList(null, "test", added.getString("md5"));
        assertEquals(200, removed.getIntValue("code"));
        assertEquals(digest(B), removed.getString("md5"));
    }

    @Test
    public void legacyDuplicateDigestRefreshesOnceThenReturns304() throws Exception {
        ConfigApiController controller = controller(B, A, A);
        JSONObject response = controller.fetchSqlProxyList(null, "test", digest(A, A, B));
        assertEquals(200, response.getIntValue("code"));
        assertEquals(Arrays.asList(A, B), response.get("data"));
        assertEquals(digest(A, B), response.getString("md5"));
        assertEquals(304, controller.fetchSqlProxyList(null, "test", response.getString("md5")).getIntValue("code"));
        expireCache(controller);
        assertEquals(304, controller.fetchSqlProxyList(null, "test", response.getString("md5")).getIntValue("code"));
    }

    private ConfigApiController controller(String... proxies) throws Exception {
        config.setSchema("test");
        config.setProxyList(Arrays.asList(proxies));
        ConfigService service = new ConfigService() {
            public void init(Map<String, String> properties) {
            }
            public boolean reload() {
                return true;
            }
            public SchemaConfig getSchemaConfig(String schema) {
                return config;
            }
            public Map<String, SchemaConfig> getConfigMap() {
                return Collections.singletonMap("test", config);
            }
        };
        ConfigApiController controller = new ConfigApiController();
        Field field = ConfigApiController.class.getDeclaredField("configService");
        field.setAccessible(true);
        field.set(controller, service);
        return controller;
    }

    private static String digest(String... sortedProxies) {
        return MD5Util.md5(JSONObject.toJSONString(Arrays.asList(sortedProxies)));
    }

    @SuppressWarnings("unchecked")
    private static void expireCache(ConfigApiController controller) throws Exception {
        Field field = ConfigApiController.class.getDeclaredField("md5CacheUpdateTimeMap");
        field.setAccessible(true);
        Map<String, Long> timestamps = (Map<String, Long>) field.get(controller);
        timestamps.put("test", 0L);
    }
}
