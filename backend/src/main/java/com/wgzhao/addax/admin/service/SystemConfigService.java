package com.wgzhao.addax.admin.service;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.wgzhao.addax.admin.redis.WorkerHeartbeatService;
import jakarta.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

import static com.wgzhao.addax.admin.common.Constants.shortSdf;

@Service
@AllArgsConstructor
@Slf4j
public class SystemConfigService
{
    // No local cache: read templates/config on demand from Redis keys with prefix
    private static final String REDIS_CONFIG_PREFIX = "system:config:"; // full key = prefix + CONFIG_KEY
    private static final String REDIS_CONFIG_CHANNEL = "system:config:reload";
    private static final DateTimeFormatter DATE_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final DictService dictService;
    private final StringRedisTemplate redisTemplate;
    private final Environment env;
    private final ObjectMapper objectMapper;

    @PostConstruct
    public void initConfig()
    {
        // Ensure Redis has configuration; if not, bootstrap from dict
        try {
            Boolean exists = redisTemplate.hasKey(REDIS_CONFIG_PREFIX + "RDBMS_READER_TEMPLATE");
            if (!exists) {
                reloadFromDictAndBroadcast();
            }
        }
        catch (Exception e) {
            log.warn("Failed to read redis config key, falling back to bootstrap: {}", e.getMessage());
            reloadFromDictAndBroadcast();
        }
        log.info("SystemConfigService: configuration initialized");
    }

    // Build config from dict, write to redis hash and publish reload event
    public synchronized void reloadFromDictAndBroadcast()
    {
        Map<String, Object> tmp = buildConfigFromDict();
        try {
            // Convert all values to JSON/string and store each as a separate Redis key under prefix
            for (Map.Entry<String, Object> e : tmp.entrySet()) {
                Object val = e.getValue();
                if (val == null) {
                    continue;
                }
                String s;
                if (val instanceof String) {
                    s = (String) val;
                }
                else {
                    try {
                        s = objectMapper.writeValueAsString(val);
                    }
                    catch (Exception ex) {
                        s = val.toString();
                    }
                }
                try {
                    redisTemplate.opsForValue().set(REDIS_CONFIG_PREFIX + e.getKey(), s);
                }
                catch (Exception ex) {
                    log.warn("Failed to set redis key for {}: {}", e.getKey(), ex.getMessage());
                }
            }
            // publish a simple reload notification
            redisTemplate.convertAndSend(REDIS_CONFIG_CHANNEL, String.valueOf(System.currentTimeMillis()));
        }
        catch (Exception e) {
            log.error("Failed to write config to redis hash: {}", e.getMessage());
        }
    }

    private Map<String, Object> buildConfigFromDict()
    {
        Map<String, Object> tmp = new HashMap<>();
        String bizDateStr = dictService.getBizDate();
        tmp.put("BIZ_DATE", bizDateStr);
        LocalDate bizDate = LocalDate.parse(bizDateStr, shortSdf);
        tmp.put("BIZ_DATE_AS_DATE", bizDate);
        tmp.put("CUR_DATETIME", LocalDateTime.now().format(DATE_TIME_FMT));
        tmp.put("SWITCH_TIME", dictService.getSwitchTime());
        tmp.put("CONCURRENT_LIMIT", dictService.getConcurrentLimit());
        tmp.put("NODE_WEIGHTS", dictService.getNodeWeightsJson());
        tmp.put("ADDAX_HOME", dictService.getAddaxHome());
        tmp.put("SCHEMA_REFRESH_TIMEOUT", dictService.getSchemaRefreshTimeout());
        tmp.put("RDBMS_READER_TEMPLATE", dictService.getRdbmsReaderTemplate());
        tmp.put("HDFS_WRITER_TEMPLATE", dictService.getHdfsWriterTemplate());
        tmp.put("RDBMS_WRITER_TEMPLATE", dictService.getRdbmsWriterTemplate());
        tmp.put("RDBMS2HDFS_JOB_TEMPLATE", dictService.getRdbms2HdfsJobTemplate());
        tmp.put("RDBMS2RDBMS_JOB_TEMPLATE", dictService.getRdbms2RdbmsJobTemplate());
        tmp.put("L2TD", dictService.bizDateAdd(bizDateStr, -1));
        return tmp;
    }

    public String getBizDate()
    {
        try {
            String value = redisTemplate.opsForValue().get(REDIS_CONFIG_PREFIX + "BIZ_DATE");
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        catch (Exception e) {
            log.warn("Failed to read BIZ_DATE from redis: {}", e.getMessage());
        }
        return dictService.getBizDate();
    }

    public LocalDate getBizDateAsDate()
    {
        try {
            String s =  redisTemplate.opsForValue().get(REDIS_CONFIG_PREFIX + "BIZ_DATE_AS_DATE");
            if (s != null) {
                return objectMapper.readValue(s, LocalDate.class);
            }
        }
        catch (Exception e) {
           log.error("Failed to parse BIZ_DATE_AS_DATE from redis: {}", e.getMessage());
        }
        return LocalDate.parse(dictService.getBizDate(), shortSdf);
    }

    public String getSwitchTime()
    {
        try {
            String value = redisTemplate.opsForValue().get(REDIS_CONFIG_PREFIX + "SWITCH_TIME");
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        catch (Exception e) {
            log.warn("Failed to read SWITCH_TIME from redis: {}", e.getMessage());
        }
        return dictService.getSwitchTime();
    }

    public LocalTime getSwitchTimeAsTime()
    {
        String switchTime = getSwitchTime();
        return LocalTime.parse(switchTime, DateTimeFormatter.ofPattern("HH:mm"));
    }

    public int getConcurrentLimit()
    {
        try {
            String s = redisTemplate.opsForValue().get(REDIS_CONFIG_PREFIX + "CONCURRENT_LIMIT");
            if (s != null) {
                return Integer.parseInt(s);
            }
        }
        catch (Exception e) {
            log.warn("Failed to read CONCURRENT_LIMIT from redis: {}", e.getMessage());
        }
        return dictService.getConcurrentLimit();
    }

    /**
     * Node-level concurrency weight factor in range [0.0, 1.0] for this node's host name.
     * The per-host map in system settings wins; the WEIGHT env / node.concurrency.weight
     * property remains as the fallback for hosts without an entry, defaulting to 1.0.
     */
    public double getNodeConcurrencyWeight()
    {
        return getNodeConcurrencyWeight(WorkerHeartbeatService.localHostName());
    }

    public double getNodeConcurrencyWeight(String host)
    {
        Double configured = getNodeWeights().get(host);
        if (configured != null) {
            return clampWeight(configured, 1.0);
        }
        try {
            String fallback = env.getProperty("node.concurrency.weight");
            if (fallback != null) {
                return clampWeight(Double.parseDouble(fallback), 1.0);
            }
        }
        catch (Exception e) {
            log.warn("Failed to read node.concurrency.weight fallback: {}", e.getMessage());
        }
        return 1.0;
    }

    private Map<String, Double> getNodeWeights()
    {
        String raw = null;
        try {
            raw = redisTemplate.opsForValue().get(REDIS_CONFIG_PREFIX + DictService.NODE_WEIGHTS_KEY);
        }
        catch (Exception e) {
            log.warn("Failed to read NODE_WEIGHTS from redis: {}", e.getMessage());
        }
        // Redis keys may be missing right after an upgrade from a build that predates this item;
        // reading the dict row keeps the configured weights effective without waiting for a reload.
        if (raw == null || raw.isBlank()) {
            raw = dictService.getNodeWeightsJson();
        }
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Double> parsed = objectMapper.readValue(raw, new TypeReference<Map<String, Double>>() {});
            return parsed == null ? Map.of() : parsed;
        }
        catch (Exception e) {
            log.warn("Failed to parse NODE_WEIGHTS from config: {}", e.getMessage());
            return Map.of();
        }
    }

    private static double clampWeight(double value, double fallback)
    {
        if (!Double.isFinite(value)) {
            return fallback;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }

    /**
     * 获取 schema 刷新超时时间（秒），默认为 600 秒
     *
     * @return 超时时间（秒）
     */
    public int getSchemaRefreshTimeoutSeconds()
    {
        try {
            String s = redisTemplate.opsForValue().get(REDIS_CONFIG_PREFIX + "SCHEMA_REFRESH_TIMEOUT");
            if (s != null) {
                return Integer.parseInt(s);
            }
        }
        catch (Exception e) {
            log.warn("Failed to read SCHEMA_REFRESH_TIMEOUT from redis: {}", e.getMessage());
        }
        return 600;
    }

    public String getRdbmsReaderTemplate()
    {
        try {
            String s = redisTemplate.opsForValue().get(REDIS_CONFIG_PREFIX + "RDBMS_READER_TEMPLATE");
            if (s != null && !s.isEmpty()) {
                return s;
            }
        }
        catch (Exception e) {
            log.warn("Failed to read RDBMS_READER_TEMPLATE from redis: {}", e.getMessage());
        }
        return dictService.getRdbmsReaderTemplate();
    }

    public String getHdfsWriterTemplate()
    {
        try {
            String s = redisTemplate.opsForValue().get(REDIS_CONFIG_PREFIX + "HDFS_WRITER_TEMPLATE");
            if (s != null && !s.isEmpty()) {
                return s;
            }
        }
        catch (Exception e) {
            log.warn("Failed to read HDFS_WRITER_TEMPLATE from redis: {}", e.getMessage());
        }
        return dictService.getHdfsWriterTemplate();
    }

    public String getRdbms2HdfsJobTemplate()
    {
        try {
            String s = redisTemplate.opsForValue().get(REDIS_CONFIG_PREFIX + "RDBMS2HDFS_JOB_TEMPLATE");
            if (s != null && !s.isEmpty()) {
                return s;
            }
        }
        catch (Exception e) {
            log.warn("Failed to read RDBMS2HDFS_JOB_TEMPLATE from redis: {}", e.getMessage());
        }
        return dictService.getRdbms2HdfsJobTemplate();
    }

    public String getRdbms2RdbmsJobTemplate()
    {
        try {
            String s = redisTemplate.opsForValue().get(REDIS_CONFIG_PREFIX + "RDBMS2RDBMS_JOB_TEMPLATE");
            if (s != null && !s.isEmpty()) {
                return s;
            }
        }
        catch (Exception e) {
            log.warn("Failed to read RDBMS2RDBMS_JOB_TEMPLATE from redis: {}", e.getMessage());
        }
        return dictService.getRdbms2RdbmsJobTemplate();
    }

    /**
     * Backwards-compatible alias used by existing callers. This will reload from dict and broadcast to other instances.
     */
    public void loadConfig()
    {
        reloadFromDictAndBroadcast();
    }

    public Map<String, String> getBizDateValues()
    {
        return getBizDateValuesForDate(getBizDateAsDate());
    }

    /**
     * Build the date variable map for an arbitrary business date. Every value is frozen into the
     * job JSON by the generator; {@code biz_*} follows {@code targetDate} and {@code curr_*} is the
     * generation clock.
     *
     * @param targetDate the business date to compute {@code biz_*} variables for
     * @return variable map with same keys as {@link #getBizDateValues()}
     */
    public Map<String, String> getBizDateValuesForDate(LocalDate targetDate)
    {
        return getDateValuesForDate(targetDate, LocalDateTime.now());
    }

    /**
     * {@code biz_*} and {@code curr_*} for an explicit generation clock. A day-cut refresh round
     * pins one clock so every table it touches freezes the same instant.
     */
    public Map<String, String> getDateValuesForDate(LocalDate targetDate, LocalDateTime clock)
    {
        Map<String, String> values = new HashMap<>();
        values.putAll(dateFamily("biz", targetDate, clock));
        values.putAll(clockFamily(clock));
        return values;
    }

    /**
     * Every date family for a run context. {@code biz_*} follows the run's effective date, so
     * existing templates keep working unchanged; the explicit calendars are escapes for templates
     * and partition bindings that deliberately cross calendars.
     */
    public Map<String, String> getDateValues(RunDateContext context, LocalDateTime clock)
    {
        Map<String, String> values = new HashMap<>();
        values.putAll(dateFamily("biz", context.effective(), clock));
        values.putAll(dateFamily("nature", context.natural(), clock));
        values.putAll(dateFamily("work", context.work(), clock));
        values.putAll(dateFamily("trade", context.trade(), clock));
        values.putAll(clockFamily(clock));
        return values;
    }

    private Map<String, String> dateFamily(String prefix, LocalDate targetDate, LocalDateTime clock)
    {
        Map<String, String> values = new HashMap<>();
        values.put(prefix + "_date_short", targetDate.format(DateTimeFormatter.ofPattern("yyyyMMdd")));
        values.put(prefix + "_date_dash", targetDate.format(DateTimeFormatter.ISO_LOCAL_DATE));

        values.put(prefix + "_year", String.valueOf(targetDate.getYear()));
        values.put(prefix + "_month", String.format("%02d", targetDate.getMonthValue()));
        values.put(prefix + "_short_month", String.format("%d", targetDate.getMonthValue()));
        values.put(prefix + "_day", String.format("%02d", targetDate.getDayOfMonth()));
        values.put(prefix + "_short_day", String.format("%d", targetDate.getDayOfMonth()));
        values.put(prefix + "_ym", targetDate.format(DateTimeFormatter.ofPattern("yyyyMM")));
        values.put(prefix + "_short_ym", targetDate.format(DateTimeFormatter.ofPattern("yyyyM")));

        LocalDateTime dt = targetDate.atTime(clock.toLocalTime());
        values.put(prefix + "_datetime_short", dt.format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")));
        values.put(prefix + "_datetime_dash", dt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        values.put(prefix + "_datetime_0_dash", dt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd 00:00:00")));
        values.put(prefix + "_datetime_0_short", dt.format(DateTimeFormatter.ofPattern("yyyyMMdd000000")));
        return values;
    }

    /**
     * Generation clock, not the target date. These values are frozen into the job JSON, so they
     * record when the task content was generated.
     */
    private Map<String, String> clockFamily(LocalDateTime now)
    {
        Map<String, String> values = new HashMap<>();
        values.put("curr_date_short", now.format(DateTimeFormatter.ofPattern("yyyyMMdd")));
        values.put("curr_date_dash", now.format(DateTimeFormatter.ISO_LOCAL_DATE));
        values.put("curr_datetime_short", now.format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")));
        values.put("curr_datetime_dash", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        values.put("curr_datetime_0_dash", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd 00:00:00")));
        values.put("curr_datetime_0_short", now.format(DateTimeFormatter.ofPattern("yyyyMMdd000000")));
        return values;
    }
}
