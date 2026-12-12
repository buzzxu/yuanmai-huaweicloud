package com.yuanmai.cloud.huaweicloud.log.log4j2;

import com.alibaba.fastjson.JSON;
import com.huaweicloud.lts.appender.JavaSDKAppender;
import com.huaweicloud.lts.producer.Callback;
import com.huaweicloud.lts.producer.Producer;
import com.huaweicloud.lts.producer.model.log.LogContent;
import com.huaweicloud.lts.producer.model.log.LogItem;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.Core;
import org.apache.logging.log4j.core.Filter;
import org.apache.logging.log4j.core.Layout;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.appender.AppenderLoggingException;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.config.plugins.Plugin;
import org.apache.logging.log4j.core.config.plugins.PluginAttribute;
import org.apache.logging.log4j.core.config.plugins.PluginElement;
import org.apache.logging.log4j.core.config.plugins.PluginFactory;
import org.apache.logging.log4j.core.time.Instant;

import java.io.PrintWriter;
import java.io.Serializable;
import java.io.StringWriter;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 直接写华为云 LTS 的 log4j2 appender。
 * 凭证缺失或 producer 创建失败时只报 StatusLogger、不抛异常，append 变成空操作：log4j2 先于 Spring 初始化，不能拖垮应用启动。
 */
@Plugin(name = "HuaweiLts", category = Core.CATEGORY_NAME, elementType = Appender.ELEMENT_TYPE, printObject = true)
public class HuaweiLtsAppender extends AbstractAppender {

    private static final String DEFAULT_TIME_FORMAT = "yyyy-MM-dd HH:mm:ss.SSS";
    /** log4j2 默认以 0 调 stop，而 LogProducer.close(0) 会无限等待 mover 线程；LTS 不通时不能卡住停机 */
    private static final long DEFAULT_CLOSE_TIMEOUT_MS = 5_000;
    /** SDK 把超过 1,048,576 字符的内容拆成非 JSON 碎片、超过 5 MB 的直接丢弃，大字段先截断 */
    static final int MAX_FIELD_CHARS = 256 * 1024;

    private final JavaSDKAppender.Builder ltsBuilder;
    private final String accessKeyId;
    private final String accessKeySecret;
    private final String logGroupId;
    private final String logStreamId;
    private final String labels;
    private final DateTimeFormatter formatter;
    private final String[] mdcFields;
    private final Callback callback;
    private final AtomicLong dropped = new AtomicLong();

    private volatile Producer producer;

    HuaweiLtsAppender(String name, Filter filter, Layout<? extends Serializable> layout, boolean ignoreExceptions,
                      JavaSDKAppender.Builder ltsBuilder, String accessKeyId, String accessKeySecret,
                      String logGroupId, String logStreamId, String topic, String source,
                      DateTimeFormatter formatter, String[] mdcFields) {
        super(name, filter, layout, ignoreExceptions, Property.EMPTY_ARRAY);
        this.ltsBuilder = ltsBuilder;
        this.accessKeyId = accessKeyId;
        this.accessKeySecret = accessKeySecret;
        this.logGroupId = logGroupId;
        this.logStreamId = logStreamId;
        Map<String, String> labelMap = new LinkedHashMap<>();
        if (!isBlank(topic)) {
            labelMap.put("topic", topic);
        }
        if (!isBlank(source)) {
            labelMap.put("source", source);
        }
        this.labels = labelMap.isEmpty() ? "{}" : JSON.toJSONString(labelMap);
        this.formatter = formatter;
        this.mdcFields = mdcFields;
        // 发送失败走 appender 的 ErrorHandler（StatusLogger，自带限流），不能走 slf4j，否则失败日志又回灌 LTS
        this.callback = result -> {
            if (!result.isSuccessful()) {
                error("Failed to send log to Huawei LTS, appender=" + getName() + ", logGroupId=" + logGroupId
                        + ", logStreamId=" + logStreamId + ", dropped=" + dropped.incrementAndGet() + ", result=" + result);
            }
        };
    }

    @Override
    public void start() {
        if (isBlank(accessKeyId) || isBlank(accessKeySecret)) {
            LOGGER.error("HuaweiLts appender [{}] disabled: accessKeyId/accessKeySecret not configured", getName());
        } else if (isBlank(logGroupId) || isBlank(logStreamId)) {
            LOGGER.error("HuaweiLts appender [{}] disabled: logGroupId/logStreamId not configured", getName());
        } else {
            try {
                producer = ltsBuilder.builder().getProducer();
            } catch (Throwable e) {
                LOGGER.error("HuaweiLts appender [{}] disabled: failed to create LTS producer", getName(), e);
            }
        }
        super.start();
    }

    @Override
    public void append(LogEvent event) {
        Producer current = producer;
        if (current == null) {
            return;
        }
        try {
            List<LogItem> items = new ArrayList<>(1);
            items.add(toLogItem(event));
            current.send(logGroupId, logStreamId, items, callback);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            handleAppendFailure(event, e);
        } catch (Exception e) {
            handleAppendFailure(event, e);
        }
    }

    private void handleAppendFailure(LogEvent event, Exception e) {
        error("Failed to send log to Huawei LTS, appender=" + getName() + ", logStreamId=" + logStreamId
                + ", dropped=" + dropped.incrementAndGet(), event, e);
        if (!ignoreExceptions()) {
            throw new AppenderLoggingException(e);
        }
    }

    LogItem toLogItem(LogEvent event) {
        Instant instant = event.getInstant();
        Map<String, String> log = new LinkedHashMap<>();
        log.put("time", formatter.format(java.time.Instant.ofEpochSecond(instant.getEpochSecond(), instant.getNanoOfSecond())));
        log.put("level", event.getLevel().name());
        log.put("thread", event.getThreadName());
        log.put("logger", event.getLoggerName());
        // 不强制计算位置：只有 logger 配了 includeLocation 才有
        StackTraceElement location = event.getSource();
        if (location != null) {
            log.put("location", location.toString());
        }
        log.put("message", event.getMessage() == null ? null : truncate(event.getMessage().getFormattedMessage()));
        Throwable thrown = event.getThrown();
        if (thrown != null) {
            StringWriter writer = new StringWriter();
            thrown.printStackTrace(new PrintWriter(writer));
            log.put("throwable", truncate(writer.toString()));
        }
        if (getLayout() != null) {
            log.put("log", String.valueOf(getLayout().toSerializable(event)));
        }
        for (String field : mdcFields) {
            Object value = event.getContextData().getValue(field);
            if (value != null) {
                log.put(field, String.valueOf(value));
            }
        }
        long logTimeNs = instant.getEpochSecond() * 1_000_000_000L + instant.getNanoOfSecond();
        LogItem item = new LogItem();
        item.setLabels(labels);
        List<LogContent> contents = new ArrayList<>(1);
        contents.add(new LogContent(logTimeNs, JSON.toJSONString(log)));
        item.setContents(contents);
        return item;
    }

    static String truncate(String value) {
        if (value == null || value.length() <= MAX_FIELD_CHARS) {
            return value;
        }
        // 不在代理对中间截断
        int end = Character.isHighSurrogate(value.charAt(MAX_FIELD_CHARS - 1)) ? MAX_FIELD_CHARS - 1 : MAX_FIELD_CHARS;
        return value.substring(0, end) + "...[truncated " + (value.length() - end) + " chars]";
    }

    @Override
    public boolean stop(long timeout, TimeUnit timeUnit) {
        setStopping();
        boolean stopped = super.stop(timeout, timeUnit, false);
        Producer current = producer;
        producer = null;
        if (current != null) {
            long budget = timeout > 0 ? timeUnit.toMillis(timeout) : DEFAULT_CLOSE_TIMEOUT_MS;
            // LogProducer.close(budget) 各阶段失败时会复用剩余时间，总耗时可到预算的两倍；放到守护线程里硬性限时
            boolean[] closed = {false};
            Thread closer = new Thread(() -> {
                try {
                    current.close(budget);
                    closed[0] = true;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Throwable e) {
                    LOGGER.error("Failed to close HuaweiLts appender [{}]", getName(), e);
                }
            }, "HuaweiLts-close-" + getName());
            closer.setDaemon(true);
            closer.start();
            try {
                closer.join(budget);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (closer.isAlive()) {
                LOGGER.error("HuaweiLts appender [{}] not closed within {} ms, unsent logs dropped", getName(), budget);
            }
            // join 建立 happens-before，线程结束后读 closed[0] 安全
            stopped &= !closer.isAlive() && closed[0];
        }
        setStopped();
        return stopped;
    }

    Producer getProducer() {
        return producer;
    }

    long getDroppedCount() {
        return dropped.get();
    }

    @PluginFactory
    public static HuaweiLtsAppender createAppender(
            @PluginAttribute("name") String name,
            @PluginElement("Filter") Filter filter,
            @PluginElement("Layout") Layout<? extends Serializable> layout,
            @PluginAttribute(value = "ignoreExceptions", defaultBoolean = true) boolean ignoreExceptions,
            @PluginAttribute("projectId") String projectId,
            @PluginAttribute(value = "regionName", defaultString = "cn-east-2") String regionName,
            @PluginAttribute("logGroupId") String logGroupId,
            @PluginAttribute("logStreamId") String logStreamId,
            @PluginAttribute(value = "accessKeyId", sensitive = true) String accessKeyId,
            @PluginAttribute(value = "accessKeySecret", sensitive = true) String accessKeySecret,
            @PluginAttribute("topic") String topic,
            @PluginAttribute("source") String source,
            @PluginAttribute("timeFormat") String timeFormat,
            @PluginAttribute("timeZone") String timeZone,
            @PluginAttribute("mdcFields") String mdcFields,
            @PluginAttribute(value = "enableLocalTest", defaultBoolean = false) boolean enableLocalTest,
            // 以下默认值与 HuaweicloudLogProducer 一致；maxBlockMs=0：LTS 不可用时丢日志，不阻塞异步 logger
            @PluginAttribute(value = "totalSizeInBytes", defaultInt = 104857600) int totalSizeInBytes,
            @PluginAttribute(value = "maxBlockMs", defaultLong = 0) long maxBlockMs,
            @PluginAttribute(value = "ioThreadCount", defaultInt = 8) int ioThreadCount,
            @PluginAttribute(value = "batchSizeThresholdInBytes", defaultInt = 524288) int batchSizeThresholdInBytes,
            @PluginAttribute(value = "batchCountThreshold", defaultInt = 4096) int batchCountThreshold,
            @PluginAttribute(value = "lingerMs", defaultInt = 2000) int lingerMs,
            @PluginAttribute(value = "retries", defaultInt = 3) int retries,
            @PluginAttribute(value = "baseRetryBackoffMs", defaultLong = 100) long baseRetryBackoffMs,
            @PluginAttribute(value = "maxRetryBackoffMs", defaultLong = 100) long maxRetryBackoffMs) {
        JavaSDKAppender.Builder ltsBuilder = JavaSDKAppender.custom()
                .setProjectId(projectId)
                .setAccessKeyId(accessKeyId)
                .setAccessKeySecret(accessKeySecret)
                .setRegionName(regionName)
                .setTotalSizeInBytes(totalSizeInBytes)
                .setMaxBlockMs(maxBlockMs)
                .setIoThreadCount(ioThreadCount)
                .setBatchSizeThresholdInBytes(batchSizeThresholdInBytes)
                .setBatchCountThreshold(batchCountThreshold)
                .setLingerMs(lingerMs)
                .setRetries(retries)
                .setBaseRetryBackoffMs(baseRetryBackoffMs)
                .setMaxRetryBackoffMs(maxRetryBackoffMs)
                .setEnableLocalTest(enableLocalTest);
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern(isBlank(timeFormat) ? DEFAULT_TIME_FORMAT : timeFormat)
                .withZone(isBlank(timeZone) ? ZoneId.systemDefault() : ZoneId.of(timeZone));
        String[] fields = isBlank(mdcFields) ? new String[0] : mdcFields.trim().split("\\s*,\\s*");
        return new HuaweiLtsAppender(name, filter, layout, ignoreExceptions, ltsBuilder, accessKeyId, accessKeySecret,
                logGroupId, logStreamId, topic, source, formatter, fields);
    }

    /** 空串、"null"（与 HuaweicloudLogProducer 的 @Value 默认值一致）、未解析的 ${...} 都视为未配置 */
    static boolean isBlank(String value) {
        return value == null || value.isBlank() || "null".equals(value) || value.contains("${");
    }
}
