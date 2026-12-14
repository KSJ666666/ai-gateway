package cn.ksj.gateway.usage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TokenEstimatorTest {

    @Test
    void cjkCountsAsOneTokenAndOtherCharsAsQuarter() {
        assertEquals(0, TokenEstimator.estimate(null));
        assertEquals(0, TokenEstimator.estimate(""));
        assertEquals(3, TokenEstimator.estimate("你好吗"));
        assertEquals(1, TokenEstimator.estimate("abcd"));
        assertEquals(2, TokenEstimator.estimate("abcde"));
        assertEquals(3, TokenEstimator.estimate("你好 abcd"));
    }
}
