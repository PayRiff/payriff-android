package com.payriff.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import org.junit.Test;

/** Java callers of 1.1 keep compiling: {@code PayriffRegion.SA} is a static field holding {@code KSA} (CONTRACT §16.2). */
public class PayriffRegionJavaTest {

    @Test
    @SuppressWarnings("deprecation")
    public void saIsTheSameValueAsKsaFromJava() {
        assertSame(PayriffRegion.KSA, PayriffRegion.SA);
        assertEquals("https://api.gccpay.sa", new PayriffConfig.Builder().region(PayriffRegion.SA).build().getApiBaseUrl());
    }
}
