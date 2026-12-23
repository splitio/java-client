package io.split.auth;

import org.apache.log4j.Logger;
import org.apache.log4j.SimpleLayout;
import org.apache.log4j.WriterAppender;
import org.junit.Assert;
import org.junit.Test;

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class DefaultTokenSourceTest {

    /** Verifies the existing grant constructor has no environment identity. */
    @Test
    public void grantWithoutEnvIdDefaultsToNull() {
        Assert.assertNull(new Grant("jwt", 1000, null).envId());
    }

    /** Verifies absent and JSON-null environment claims are both optional. */
    @Test
    public void missingAndNullEnvIdClaimsAreAccepted() throws Exception {
        for (String payload : new String[]{"{\"exp\":2000}", "{\"exp\":2000,\"x-fme-envId\":null}"}) {
            DefaultTokenSource source = new DefaultTokenSource(
                    () -> new TokenSource.TokenResponse(jwtPayload(payload), "response"), new MutableClock(0), 60);
            Assert.assertNull(source.current().envId());
        }
    }

    @Test
    public void currentUsesStrictSixtySecondMargin() throws Exception {
        MutableClock clock = new MutableClock(0);
        AtomicInteger calls = new AtomicInteger();
        DefaultTokenSource source = new DefaultTokenSource(() -> {
            int call = calls.incrementAndGet();
            return new TokenSource.TokenResponse(jwt(call == 1 ? 1000 : 2000), "response-" + call);
        }, clock, 60);
        AtomicInteger callbacks = new AtomicInteger();
        source.onRefresh(callbacks::incrementAndGet);

        Grant initial = source.current();
        Assert.assertEquals("env-test", initial.envId());
        clock.setEpochSecond(940);
        Assert.assertSame(initial, source.current());
        Assert.assertEquals(1, calls.get());
        clock.setEpochSecond(941);
        Grant refreshed = source.current();
        Assert.assertEquals(2000, refreshed.expiresAt());
        Assert.assertEquals("response-2", refreshed.response());
        Assert.assertEquals(2, calls.get());
        Assert.assertEquals(2, callbacks.get());
    }

    @Test
    public void successfulFetchesLogExpiryAndTriggerWithoutToken() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        MutableClock clock = new MutableClock(0);
        DefaultTokenSource source = new DefaultTokenSource(() -> {
            int call = calls.incrementAndGet();
            return new TokenSource.TokenResponse(jwt(1000 * call), "response");
        }, clock, 60);
        Logger logger = Logger.getLogger(DefaultTokenSource.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try {
            source.current();
            clock.setEpochSecond(941);
            Grant refreshed = source.current();
            source.refresh(refreshed);
        } finally {
            logger.removeAppender(appender);
            appender.close();
        }

        String log = output.toString();
        Assert.assertTrue(log.contains("expires_at=1000"));
        Assert.assertTrue(log.contains("expires_at=2000"));
        Assert.assertTrue(log.contains("expires_at=3000"));
        Assert.assertTrue(log.contains("after initial"));
        Assert.assertTrue(log.contains("after expiry"));
        Assert.assertTrue(log.contains("after 401"));
        Assert.assertFalse(log.contains(".signature"));
    }

    @Test
    public void refreshIsConditionalAndCallbackCountsActualCalls() throws Exception {
        MutableClock clock = new MutableClock(0);
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger callbacks = new AtomicInteger();
        DefaultTokenSource source = new DefaultTokenSource(() -> {
            int call = calls.incrementAndGet();
            return new TokenSource.TokenResponse(jwt(1000 + call), call);
        }, clock, 60);
        source.onRefresh(callbacks::incrementAndGet);

        Grant first = source.current();
        Grant second = source.refresh(first);
        Assert.assertSame(second, source.refresh(first));
        Assert.assertEquals(2, calls.get());
        Grant third = source.refresh(second);
        Assert.assertSame(third, source.refresh(second));
        Assert.assertEquals(3, calls.get());
        Assert.assertEquals(3, callbacks.get());
    }

    @Test
    public void olderOrEqualGrantNeverReplacesCurrentAndStaleRefreshFails() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        DefaultTokenSource source = new DefaultTokenSource(() -> {
            int call = calls.incrementAndGet();
            long expiresAt = call == 1 ? 2000 : (call == 2 ? 1000 : 2000);
            return new TokenSource.TokenResponse(jwt(expiresAt), call);
        }, new MutableClock(0), 60);

        Grant initial = source.current();
        assertStaleToken(source, initial);
        assertStaleToken(source, initial);
        Assert.assertSame(initial, source.current());
        Assert.assertEquals(3, calls.get());
    }

    private static void assertStaleToken(DefaultTokenSource source, Grant stale) throws Exception {
        try {
            source.refresh(stale);
            Assert.fail("expected AuthError");
        } catch (AuthError error) {
            Assert.assertEquals("stale_token", error.reason());
            Assert.assertTrue(error.retryable());
        }
    }

    @Test
    public void refreshFailurePreservesErrorAndDoesNotRetry() {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger callbacks = new AtomicInteger();
        IOExceptionCause cause = new IOExceptionCause();
        AuthError expected = new AuthError("network", true, cause);
        DefaultTokenSource source = new DefaultTokenSource(() -> {
            calls.incrementAndGet();
            throw expected;
        }, new MutableClock(0), 60);
        source.onRefresh(callbacks::incrementAndGet);

        try {
            source.current();
            Assert.fail("expected AuthError");
        } catch (AuthError error) {
            Assert.assertSame(expected, error);
            Assert.assertEquals("network", error.reason());
            Assert.assertTrue(error.retryable());
            Assert.assertSame(cause, error.getCause());
        }
        Assert.assertEquals(1, calls.get());
        Assert.assertEquals(0, callbacks.get());
    }

    @Test
    public void callbackFailureDoesNotPreventAuthCall() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        DefaultTokenSource source = new DefaultTokenSource(() -> {
            calls.incrementAndGet();
            return new TokenSource.TokenResponse(jwt(2000), new Object());
        }, new MutableClock(0), 60);
        source.onRefresh(() -> {
            throw new IllegalStateException("callback failed");
        });

        Logger logger = Logger.getLogger(DefaultTokenSource.class);
        StringWriter output = new StringWriter();
        WriterAppender appender = new WriterAppender(new SimpleLayout(), output);
        logger.addAppender(appender);
        try {
            Assert.assertEquals(2000, source.current().expiresAt());
        } finally {
            logger.removeAppender(appender);
            appender.close();
        }
        Assert.assertEquals(1, calls.get());
        Assert.assertTrue(output.toString().contains("callback failed"));
        Assert.assertTrue(output.toString().contains("IllegalStateException"));
    }

    @Test
    public void malformedBase64UrlJwtIsNonRetryable() {
        DefaultTokenSource source = new DefaultTokenSource(
                () -> new TokenSource.TokenResponse("header.%%%.signature", new Object()),
                new MutableClock(0), 60);
        try {
            source.current();
            Assert.fail("expected AuthError");
        } catch (AuthError error) {
            Assert.assertEquals("invalid_token", error.reason());
            Assert.assertFalse(error.retryable());
            Assert.assertNotNull(error.getCause());
        }
    }

    @Test(timeout = 10000)
    public void concurrentCurrentAndConditionalRefreshShareOneFlight() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger callbacks = new AtomicInteger();
        CountDownLatch[] fetchEntered = {new CountDownLatch(1)};
        CountDownLatch[] releaseFetch = {new CountDownLatch(1)};
        DefaultTokenSource source = new DefaultTokenSource(() -> {
            int call = calls.incrementAndGet();
            fetchEntered[0].countDown();
            try {
                Assert.assertTrue(releaseFetch[0].await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AuthError("interrupted", true, e);
            }
            return new TokenSource.TokenResponse(jwt(2000 + call), call);
        }, new MutableClock(0), 60);
        source.onRefresh(callbacks::incrementAndGet);

        List<Grant> initial = concurrentCalls(8, source::current, fetchEntered, releaseFetch);
        Assert.assertEquals(1, calls.get());
        Assert.assertEquals(1, callbacks.get());
        for (Grant grant : initial) {
            Assert.assertSame(initial.get(0), grant);
        }

        fetchEntered[0] = new CountDownLatch(1);
        releaseFetch[0] = new CountDownLatch(1);
        Grant stale = initial.get(0);
        List<Grant> refreshed = concurrentCalls(8, () -> source.refresh(stale), fetchEntered, releaseFetch);
        Assert.assertEquals(2, calls.get());
        Assert.assertEquals(2, callbacks.get());
        for (Grant grant : refreshed) {
            Assert.assertSame(refreshed.get(0), grant);
        }
    }

    private static List<Grant> concurrentCalls(int count, Callable<Grant> call, CountDownLatch[] fetchEntered,
                                                CountDownLatch[] releaseFetch) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(count);
        try {
            CountDownLatch ready = new CountDownLatch(count);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Grant>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    Assert.assertTrue(start.await(5, TimeUnit.SECONDS));
                    return call.call();
                }));
            }
            Assert.assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            Assert.assertTrue(fetchEntered[0].await(5, TimeUnit.SECONDS));
            releaseFetch[0].countDown();
            List<Grant> results = new ArrayList<>();
            for (Future<Grant> future : futures) {
                results.add(future.get(5, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private static String jwt(long expiresAt) {
        return jwtPayload("{\"exp\":" + expiresAt + ",\"x-fme-envId\":\"env-test\"}");
    }

    private static String jwtPayload(String payload) {
        return "e30." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".signature";
    }

    private static final class IOExceptionCause extends java.io.IOException { }

    private static final class MutableClock extends Clock {
        private long _epochSecond;

        private MutableClock(long epochSecond) {
            _epochSecond = epochSecond;
        }

        private void setEpochSecond(long epochSecond) {
            _epochSecond = epochSecond;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochSecond(_epochSecond);
        }
    }
}
