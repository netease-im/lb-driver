package com.netease.nim.lbd.config.server.controller;

import com.alibaba.fastjson2.JSONObject;
import com.netease.nim.lbd.config.server.model.SchemaConfig;
import com.netease.nim.lbd.config.server.model.AzDefinition;
import com.netease.nim.lbd.config.server.model.ProxyPolicy;
import jakarta.servlet.http.HttpServletRequest;
import com.netease.nim.lbd.config.server.service.ConfigService;
import com.netease.nim.lbd.config.server.utils.ConfigUtils;
import com.netease.nim.lbd.config.server.utils.MD5Util;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Arrays;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class ConfigProxyDeduplicationTest {
    private static final String A = "127.0.0.1:6000";
    private static final String B = "127.0.0.2:6000";
    private static final String C = "127.0.0.3:6000";
    private final SchemaConfig config = new SchemaConfig();

    @Test
    public void parserDeduplicatesTrimmedAddressesInSortedOrder() throws Exception {
        try (ServerSocket first = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
             ServerSocket second = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            String a = "127.0.0.1:" + first.getLocalPort();
            String b = "127.0.0.1:" + second.getLocalPort();
            JSONObject input = new JSONObject();
            input.put("schema", "test");
            input.put("proxy", Arrays.asList(b, " " + a + " ", b, a));
            List<String> expected = new ArrayList<>(Arrays.asList(a, b));
            Collections.sort(expected);
            assertEquals(expected, ConfigUtils.parse(input.toJSONString()).getProxyList());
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
    public void uniqueListKeepsMainPolicyAwareDigest() throws Exception {
        ConfigApiController controller = controller(B, A);
        JSONObject response = fetch(controller, null);
        assertEquals(200, response.getIntValue("code"));
        assertEquals(Arrays.asList(A, B), response.get("data"));
        assertEquals(digest(A, B), response.getString("md5"));
        assertEquals(304, fetch(controller, digest(A, B)).getIntValue("code"));
    }

    @Test
    public void duplicateAndOrderChangesKeepDigest() throws Exception {
        ConfigApiController controller = controller(A, B);
        fetch(controller, null);
        config.setProxyList(Arrays.asList(B, A, B, A));
        assertEquals(304, fetch(controller, digest(A, B)).getIntValue("code"));
        JSONObject response = fetch(controller, null);
        assertEquals(Arrays.asList(A, B), response.get("data"));
        assertEquals(digest(A, B), response.getString("md5"));
    }

    @Test
    public void actualNodeAdditionAndRemovalChangeDigest() throws Exception {
        ConfigApiController controller = controller(A, B);
        fetch(controller, null);
        config.setProxyList(Arrays.asList(C, B, A, C));
        JSONObject added = fetch(controller, digest(A, B));
        assertEquals(200, added.getIntValue("code"));
        assertEquals(digest(A, B, C), added.getString("md5"));
        config.setProxyList(Arrays.asList(B, B));
        JSONObject removed = fetch(controller, added.getString("md5"));
        assertEquals(200, removed.getIntValue("code"));
        assertEquals(digest(B), removed.getString("md5"));
    }

    @Test
    public void legacyDuplicateDigestRefreshesOnceThenReturns304() throws Exception {
        ConfigApiController controller = controller(B, A, A);
        JSONObject response = fetch(controller, digest(A, A, B));
        assertEquals(200, response.getIntValue("code"));
        assertEquals(Arrays.asList(A, B), response.get("data"));
        assertEquals(digest(A, B), response.getString("md5"));
        assertEquals(304, fetch(controller, response.getString("md5")).getIntValue("code"));
    }

    @Test
    public void customAzListIsDeduplicatedAndReorderingReturns304() throws Exception {
        ConfigApiController controller = azController();
        JSONObject response = fetch(controller, null, "az1", null, "2");
        assertEquals(200, response.getIntValue("code"));
        assertEquals(Arrays.asList(A, B), response.get("data"));
        assertEquals("az", response.getString("policy"));
        assertEquals(variantDigest("az", "az1", A, B), response.getString("md5"));
        config.getAzProxyMap().put("az1", Arrays.asList(A, B, A));
        assertEquals(304, fetch(controller, response.getString("md5"), "az1", null, "2").getIntValue("code"));
        config.getAzProxyMap().put("az1", Arrays.asList(A, C, C));
        JSONObject changed = fetch(controller, response.getString("md5"), "az1", null, "2");
        assertEquals(200, changed.getIntValue("code"));
        assertEquals(Arrays.asList(A, C), changed.get("data"));
        assertEquals(variantDigest("az", "az1", A, C), changed.getString("md5"));
    }

    @Test
    public void identicalListsStillHaveDistinctPolicyAndAzDigests() throws Exception {
        ConfigApiController controller = azController();
        JSONObject firstAz = fetch(controller, null, "az1", null, "2");
        JSONObject secondAz = fetch(controller, firstAz.getString("md5"), "az2", null, "2");
        assertEquals(200, secondAz.getIntValue("code"));
        assertEquals(firstAz.get("data"), secondAz.get("data"));
        assertEquals(variantDigest("az", "az2", A, B), secondAz.getString("md5"));
        JSONObject fallback = fetch(controller, firstAz.getString("md5"), "az1", "default", "2");
        assertEquals(200, fallback.getIntValue("code"));
        assertEquals(firstAz.get("data"), fallback.get("data"));
        assertEquals(digest(A, B), fallback.getString("md5"));
        assertEquals("default", fallback.getString("policy"));
        assertEquals(304, fetch(controller, fallback.getString("md5"), "az1", "default", "2").getIntValue("code"));
        assertEquals(304, fetch(controller, fallback.getString("md5"), "az1", null, "1").getIntValue("code"));
    }

    @Test
    public void legacyAzDuplicateDigestRefreshesOnce() throws Exception {
        ConfigApiController controller = azController();
        JSONObject response = fetch(controller, variantDigest("az", "az1", A, A, B), "az1", null, "2");
        assertEquals(200, response.getIntValue("code"));
        assertEquals(variantDigest("az", "az1", A, B), response.getString("md5"));
        assertEquals(304, fetch(controller, response.getString("md5"), "az1", null, "2").getIntValue("code"));
    }

    private ConfigApiController azController() throws Exception {
        ConfigApiController controller = controller(B, A, B);
        config.setPolicy(ProxyPolicy.AZ);
        AzDefinition first = new AzDefinition();
        first.setName("az1");
        AzDefinition second = new AzDefinition();
        second.setName("az2");
        config.setAzList(Arrays.asList(first, second));
        Map<String, List<String>> azProxies = new HashMap<>();
        azProxies.put("az1", Arrays.asList(B, A, A));
        azProxies.put("az2", Arrays.asList(A, B, B));
        config.setAzProxyMap(azProxies);
        return controller;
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
        return variantDigest("default", null, sortedProxies);
    }

    private static String variantDigest(String policy, String az, String... sortedProxies) {
        JSONObject json = new JSONObject();
        json.put("az", az);
        json.put("data", Arrays.asList(sortedProxies));
        json.put("policy", policy);
        return MD5Util.md5(json.toJSONString());
    }

    private static JSONObject fetch(ConfigApiController controller, String md5) {
        return fetch(controller, md5, null, null, "2");
    }

    private static JSONObject fetch(ConfigApiController controller, String md5, String az, String policy, String level) {
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(
                ConfigProxyDeduplicationTest.class.getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> {
                    if ("getHeader".equals(method.getName())) {
                        return null;
                    }
                    if ("getRemoteAddr".equals(method.getName())) {
                        return "127.0.0.1";
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        return controller.fetchSqlProxyList(request, "test", md5, az, null, policy, level, null);
    }
}
