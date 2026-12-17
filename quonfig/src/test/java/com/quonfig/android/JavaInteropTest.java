package com.quonfig.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Calls the public API from Java (plan section 3, Statsig's StatsigFromJavaTest
 * pattern). It must compile against the API as Java sees it: getInt/getDouble,
 * the *Millis twins, fun-interface callbacks as lambdas, builders and the
 * ContextValue.of factories.
 */
public class JavaInteropTest {
    private static QuonfigContext context() {
        return new QuonfigContext.Builder()
                .put("user", "key", "u1")
                .put("user", "age", 42L)
                .put("user", "score", 0.5)
                .put("user", "beta", true)
                .put("user", "groups", Arrays.asList("a", "b"))
                .putValue("device", "key", ContextValue.of("d1"))
                .build();
    }

    @Test
    public void optionsBuilderAndValueFactories() {
        QuonfigOptions options = new QuonfigOptions.Builder("qf_pk_x")
                .domain("quonfig-staging.com")
                .apiUrls(Collections.singletonList("https://primary.example.com"))
                .pollIntervalMillis(30_000)
                .requestTimeoutMillis(5_000)
                .resourceTimeoutMillis(20_000)
                .collectContextMode(CollectContextMode.SHAPE_ONLY)
                .customHeaders(() -> Collections.singletonMap("X-Token", "t"))
                .logSink((level, message) -> {})
                .build();
        assertEquals("qf_pk_x", options.getSdkKey());
        assertEquals("quonfig-staging.com", options.getDomain());
        assertEquals(5_000L, options.getRequestTimeoutMillis());
        assertEquals(20_000L, options.getResourceTimeoutMillis());
        assertEquals(CollectContextMode.SHAPE_ONLY, options.getCollectContextMode());
        assertEquals("t", options.getCustomHeaders().headers().get("X-Token"));

        ContextValue[] values = {
            ContextValue.of("s"), ContextValue.of(1L), ContextValue.of(1.5), ContextValue.of(true),
            ContextValue.of(Arrays.asList("x"))
        };
        assertEquals(5, values.length);
        assertTrue(values[1] instanceof ContextValue.IntV);
        assertEquals(64, ContextFingerprintFn.DEFAULT.fingerprint(context()).length());
        assertEquals(QuonfigLogLevel.WARN, QuonfigLogLevel.fromWire("warn"));
        assertEquals("ERROR", QuonfigLogLevel.ERROR.getWireName());
    }

    @Test
    public void gettersStateAndLogging() throws Exception {
        Quonfig q = JavaInteropSupport.readyClient(context());
        try {
            assertTrue(q.isReady());
            assertEquals(QuonfigConfigSource.NETWORK, q.getSource());
            assertEquals(context(), q.getContext());

            assertTrue(q.isEnabled("flag"));
            assertTrue(q.isEnabled("flag", false));
            assertEquals(42L, q.getInt("count", 0L));
            assertEquals(0.5, q.getDouble("ratio", 0.0), 0.0);
            assertEquals("quonfig", q.string("name", "default"));
            List<String> tags = q.stringList("tags", Collections.emptyList());
            assertEquals(Arrays.asList("a", "b"), tags);
            assertEquals(1_500L, q.durationMillis("ttl", 0L));
            @SuppressWarnings("unchecked")
            Map<String, Object> blob = (Map<String, Object>) q.json("blob");
            assertEquals(1L, blob.get("k"));
            EvaluationDetails details = q.details("count", QuonfigValueType.INT);
            assertEquals("static", details.getVariant());
            assertNull(q.details("missing").getValue());

            assertFalse(q.shouldLog(QuonfigLogLevel.INFO, "log-level.app"));
            assertEquals(QuonfigLogLevel.WARN, q.logLevelThreshold("log-level.app"));
            AtomicReference<String> logged = new AtomicReference<>();
            QuonfigLogger logger = new QuonfigLogger(q, "log-level.app", (level, message) -> logged.set(message));
            logger.info("suppressed");
            logger.error(() -> "built lazily");
            assertEquals("built lazily", logged.get());
            new QuonfigLogger(q, "log-level.app").debug("default sink, suppressed");
        } finally {
            CountDownLatch stopped = new CountDownLatch(1);
            q.shutdownAsync(error -> stopped.countDown());
            assertTrue(stopped.await(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void callbacksSubscriptionsAndContextSwitch() throws Exception {
        Quonfig q = JavaInteropSupport.readyClient(context());

        CountDownLatch ready = new CountDownLatch(1);
        QuonfigCancellable readyHandle = q.waitForReadyAsync(ready::countDown);
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        readyHandle.cancel();

        long before = q.getChanges().getValue();
        QuonfigSubscription sub = q.subscribe(() -> {});
        sub.close();
        try (QuonfigSubscription auto = q.subscribe(() -> {})) {
            assertTrue(auto != null);
        }

        CountDownLatch switched = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        QuonfigCancellable handle = q.updateContextAsync(
                new QuonfigContext.Builder().put("user", "key", "u2").build(),
                e -> {
                    error.set(e);
                    switched.countDown();
                });
        assertTrue(switched.await(5, TimeUnit.SECONDS));
        assertNull(error.get());
        handle.cancel();
        assertEquals("u2", ((ContextValue.Str) q.getContext().getContexts().get("user").get("key")).getValue());
        assertTrue("the switch to u2 changed the values", q.getChanges().getValue() > before);

        q.shutdownAsync();
        q.shutdownAsync(null);
    }

    /**
     * Compiled, not run: the Java entry point needs an Android Context, which
     * the JVM tests do not have (the emulator smoke test runs it).
     */
    @SuppressWarnings("unused")
    private static QuonfigCancellable initializeFromJava(android.content.Context appContext) {
        QuonfigOptions options = new QuonfigOptions.Builder("qf_pk_x").build();
        QuonfigCancellable a = Quonfig.initializeAsync(appContext, options, context(), (client, error) -> {
            if (client != null) {
                client.isEnabled("checkout");
            } else if (error instanceof QuonfigInitException.Timeout) {
                error.getMessage();
            }
        });
        a.cancel();
        return Quonfig.initializeAsync(
                appContext, options, context(), (client, error) -> {}, OnInitFailure.CONTINUE, 2_000L);
    }
}
