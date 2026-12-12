package com.yuanmai.cloud.huaweicloud.log.log4j2;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.huaweicloud.lts.producer.Callback;
import com.huaweicloud.lts.producer.Producer;
import com.huaweicloud.lts.producer.Result;
import com.huaweicloud.lts.producer.exception.ProducerException;
import com.huaweicloud.lts.producer.model.log.LogContent;
import com.huaweicloud.lts.producer.model.log.LogItem;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.ConfigurationSource;
import org.apache.logging.log4j.core.config.xml.XmlConfiguration;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.time.MutableInstant;
import org.apache.logging.log4j.message.ParameterizedMessage;
import org.apache.logging.log4j.util.SortedArrayStringMap;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class HuaweiLtsAppenderTest {

    private static HuaweiLtsAppender appender(String ak, String sk, String topic, String source, String mdcFields) {
        return HuaweiLtsAppender.createAppender("lts", null, PatternLayout.newBuilder().withPattern("%-5level %msg").build(),
                true, "project", "cn-east-2", "group", "stream", ak, sk, topic, source,
                null, "Asia/Shanghai", mdcFields, false,
                104857600, 0, 8, 524288, 4096, 2000, 3, 100, 100);
    }

    @Test
    void missingCredentialsDisableAppenderWithoutThrowing() {
        for (String ak : new String[]{null, "", " ", "null", "${env:CLOUD_HUAWEI_ACCESS_KEY_ID}"}) {
            HuaweiLtsAppender appender = appender(ak, "sk", null, null, null);
            assertDoesNotThrow(appender::start, "ak=" + ak);
            assertTrue(appender.isStarted());
            assertNull(appender.getProducer(), "ak=" + ak);
            assertDoesNotThrow(() -> appender.append(event(null)));
            assertTrue(appender.stop(1, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(appender.isStopped());
        }
        HuaweiLtsAppender noSecret = appender("ak", "null", null, null, null);
        noSecret.start();
        assertNull(noSecret.getProducer());
        noSecret.stop();
    }

    @Test
    void mapsEventToLogItem() {
        IllegalStateException boom = new IllegalStateException("boom");
        LogEvent event = event(boom);
        LogItem item = appender("ak", "sk", "pay", "shop", "traceId, missing").toLogItem(event);

        assertEquals(JSON.parseObject("{\"topic\":\"pay\",\"source\":\"shop\"}"), JSON.parseObject(item.getLabels()));
        assertEquals(1, item.getContents().size());
        LogContent content = item.getContents().get(0);
        assertEquals(1_700_000_000L * 1_000_000_000L + 123_456_789L, content.getLogTimeNs());

        JSONObject log = JSON.parseObject(content.getLog());
        assertEquals("2023-11-15 06:13:20.123", log.getString("time"));
        assertEquals("ERROR", log.getString("level"));
        assertEquals("main", log.getString("thread"));
        assertEquals("com.example.PayService", log.getString("logger"));
        assertEquals("order 42 paid 9.9", log.getString("message"));
        assertTrue(log.getString("throwable").startsWith("java.lang.IllegalStateException: boom"));
        assertTrue(log.getString("throwable").contains("HuaweiLtsAppenderTest"));
        // PatternLayout 默认 alwaysWriteExceptions，异常栈跟在消息后
        assertTrue(log.getString("log").startsWith("ERROR order 42 paid 9.9" + System.lineSeparator() + "java.lang.IllegalStateException: boom"));
        assertEquals("t-1", log.getString("traceId"));
        assertFalse(log.containsKey("missing"));
        assertFalse(log.containsKey("location"), "location must not be forced");
    }

    @Test
    void emptyLabelsWhenNoTopicOrSource() {
        LogEvent event = event(null);
        LogItem item = appender("ak", "sk", "", null, null).toLogItem(event);
        assertEquals("{}", item.getLabels());
        assertFalse(JSON.parseObject(item.getContents().get(0).getLog()).containsKey("throwable"));
    }

    @Test
    void pluginDiscoveredWithoutPackagesAttribute() throws Exception {
        String xml = """
                <Configuration status="WARN">
                  <Appenders>
                    <HuaweiLts name="lts" projectId="p" logGroupId="g" logStreamId="s" accessKeyId="" accessKeySecret="" topic="t">
                      <PatternLayout pattern="%msg"/>
                    </HuaweiLts>
                  </Appenders>
                  <Loggers><Root level="info"><AppenderRef ref="lts"/></Root></Loggers>
                </Configuration>
                """;
        LoggerContext context = new LoggerContext("plugin-test");
        Configuration config = new XmlConfiguration(context,
                new ConfigurationSource(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))));
        try {
            config.initialize();
            config.start();
            HuaweiLtsAppender appender = assertInstanceOf(HuaweiLtsAppender.class, config.getAppender("lts"));
            assertTrue(appender.isStarted());
            assertNull(appender.getProducer());
        } finally {
            config.stop();
        }
    }

    @Test
    void truncatesOversizedMessageAndThrowable() {
        String big = "x".repeat(HuaweiLtsAppender.MAX_FIELD_CHARS + 10);
        assertEquals("x".repeat(HuaweiLtsAppender.MAX_FIELD_CHARS) + "...[truncated 10 chars]", HuaweiLtsAppender.truncate(big));
        assertEquals("short", HuaweiLtsAppender.truncate("short"));
        assertNull(HuaweiLtsAppender.truncate(null));

        LogEvent event = Log4jLogEvent.newBuilder().setLoggerName("l").setLevel(Level.INFO)
                .setMessage(new org.apache.logging.log4j.message.SimpleMessage(big))
                .setThrown(new IllegalStateException(big)).build();
        JSONObject log = JSON.parseObject(appender("ak", "sk", null, null, null).toLogItem(event).getContents().get(0).getLog());
        assertTrue(log.getString("message").endsWith("...[truncated 10 chars]"));
        assertTrue(log.getString("throwable").contains("...[truncated "));
        assertTrue(log.getString("throwable").length() < HuaweiLtsAppender.MAX_FIELD_CHARS + 100);
    }

    /** 假 Producer：send 交给 onSend，close 交给 onClose，其它方法不该被调用 */
    private static Producer fakeProducer(ThrowingConsumer<Object[]> onSend, ThrowingConsumer<Object[]> onClose) {
        return (Producer) Proxy.newProxyInstance(Producer.class.getClassLoader(), new Class<?>[]{Producer.class}, (p, m, args) -> {
            switch (m.getName()) {
                case "send" -> onSend.accept(args);
                case "close" -> onClose.accept(args);
                default -> throw new UnsupportedOperationException(m.getName());
            }
            return null;
        });
    }

    interface ThrowingConsumer<T> {
        void accept(T t) throws Exception;
    }

    private static HuaweiLtsAppender startedWith(Producer producer) {
        HuaweiLtsAppender appender = appender(null, null, "shop", null, null);
        appender.start();
        ReflectionTestUtils.setField(appender, "producer", producer);
        return appender;
    }

    @Test
    void sendFailureIsCountedAndNotThrown() {
        HuaweiLtsAppender appender = startedWith(fakeProducer(args -> {
            throw new ProducerException("buffer full");
        }, args -> {
        }));
        assertDoesNotThrow(() -> appender.append(event(null)));
        assertDoesNotThrow(() -> appender.append(event(null)));
        assertEquals(2, appender.getDroppedCount());
        appender.stop();
    }

    @Test
    void callbackFailureIsCounted() {
        AtomicReference<Callback> callback = new AtomicReference<>();
        HuaweiLtsAppender appender = startedWith(fakeProducer(args -> callback.set((Callback) args[3]), args -> {
        }));
        appender.append(event(null));
        assertEquals(0, appender.getDroppedCount());

        callback.get().onCompletion(new Result(true, List.of(), 1));
        assertEquals(0, appender.getDroppedCount());
        callback.get().onCompletion(new Result(false, List.of(), 4));
        assertEquals(1, appender.getDroppedCount());
        appender.stop();
    }

    @Test
    void stopIsBoundedWhenCloseHangs() {
        HuaweiLtsAppender appender = startedWith(fakeProducer(args -> {
        }, args -> Thread.sleep(60_000)));
        long start = System.nanoTime();
        boolean stopped = appender.stop(1, TimeUnit.SECONDS);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertFalse(stopped);
        assertTrue(appender.isStopped());
        assertTrue(elapsedMs < 1_500, "elapsed " + elapsedMs + " ms");
        assertNull(appender.getProducer());
    }

    @Test
    void stopReturnsTrueWhenCloseSucceeds() {
        AtomicReference<Object[]> closeArgs = new AtomicReference<>();
        HuaweiLtsAppender appender = startedWith(fakeProducer(args -> {
        }, closeArgs::set));
        assertTrue(appender.stop(0, TimeUnit.MILLISECONDS));
        assertEquals(5_000L, closeArgs.get()[0], "timeout<=0 uses the 5s default budget");
    }

    private static LogEvent event(Throwable thrown) {
        MutableInstant instant = new MutableInstant();
        instant.initFromEpochSecond(1_700_000_000L, 123_456_789);
        SortedArrayStringMap mdc = new SortedArrayStringMap();
        mdc.putValue("traceId", "t-1");
        return Log4jLogEvent.newBuilder()
                .setLoggerName("com.example.PayService")
                .setLevel(Level.ERROR)
                .setThreadName("main")
                .setMessage(new ParameterizedMessage("order {} paid {}", 42, 9.9))
                .setThrown(thrown)
                .setInstant(instant)
                .setContextData(mdc)
                .build();
    }
}
