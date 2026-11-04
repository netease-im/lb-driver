package com.netease.nim.lbd.test;

import com.netease.nim.lbd.ClientFeatureLevel;
import com.netease.nim.lbd.Constants;
import org.junit.Assert;
import org.junit.Test;

/**
 * Created by caojiajun on 2026/10/15
 */
public class ClientFeatureLevelTest {

    @Test
    public void testLevelMapping() {
        Assert.assertEquals(1, ClientFeatureLevel.LEVEL_1.getLevel());
        Assert.assertEquals("level-1", ClientFeatureLevel.LEVEL_1.getDisplayName());
        Assert.assertEquals(2, ClientFeatureLevel.LEVEL_2.getLevel());
        Assert.assertEquals("level-2", ClientFeatureLevel.LEVEL_2.getDisplayName());
    }

    @Test
    public void testLevelOf() {
        Assert.assertEquals(ClientFeatureLevel.LEVEL_1, ClientFeatureLevel.levelOf(1));
        Assert.assertEquals(ClientFeatureLevel.LEVEL_2, ClientFeatureLevel.levelOf(2));
        //未知等级不抛异常，日志里按可读名打印
        Assert.assertNull(ClientFeatureLevel.levelOf(3));
        Assert.assertNull(ClientFeatureLevel.levelOf(0));
    }

    @Test
    public void testDisplayNameOf() {
        Assert.assertEquals("level-2", ClientFeatureLevel.displayNameOf(2));
        Assert.assertEquals("unknown(3)", ClientFeatureLevel.displayNameOf(3));
    }

    @Test
    public void testCurrentLevel() {
        Assert.assertEquals(ClientFeatureLevel.LEVEL_2, ClientFeatureLevel.CURRENT);
        Assert.assertEquals(2, Constants.CLIENT_FEATURE_LEVEL);
    }
}
