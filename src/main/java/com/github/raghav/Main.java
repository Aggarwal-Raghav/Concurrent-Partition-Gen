/*
 * Copyright 2025 Raghav Aggarwal
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.github.raghav;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.cli.CommandLine;
import org.apache.commons.cli.DefaultParser;
import org.apache.commons.cli.HelpFormatter;
import org.apache.commons.cli.Options;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.hive.metastore.HiveMetaStoreClient;
import org.apache.hadoop.hive.metastore.api.Database;
import org.apache.hadoop.hive.metastore.api.FieldSchema;
import org.apache.hadoop.hive.metastore.api.NoSuchObjectException;
import org.apache.hadoop.hive.metastore.api.SerDeInfo;
import org.apache.hadoop.hive.metastore.api.StorageDescriptor;
import org.apache.hadoop.hive.metastore.api.Table;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.thrift.TException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class Main {

    private static final Logger LOG = LoggerFactory.getLogger(Main.class);

    private static final String DB = "test_db";
    private static final String TABLE = "test_tbl";
    private static final String PART_COL = "part_col";
    private static final String DB_LOCATION = "/warehouse/tablespace/external/hive/" + DB + ".db";
    private static final int DEFAULT_PARTITIONS = 10_000;
    private static final int THREADS = 16;

    // 2 scalar cols + 8 nested struct cols (each TYPE_NAME ~28 KB <= 32672 per package.jdo)
    // ≈ 225 KB/partition: 9,000 parts ≈ 1.89 GiB (< 2 GiB), 10,000 parts ≈ 2.10 GiB (> 2 GiB limit)
    private static final int STRUCT_TYPE_TARGET_LEN = 28_000;
    private static final String[] FIELD_TYPES = {"string", "bigint", "double", "boolean", "int"};
    private static final String[][] COLUMNS = {
        {"event_id", "string", "Unique identifier assigned to each ingested event record."},
        {"event_timestamp", "string", "UTC ISO-8601 timestamp captured when the event occurred."},
        {"user_profile", buildStructType("user_attr"), "User account attributes and preference signals."},
        {"device_info", buildStructType("device_attr"), "Client hardware, OS, and browser telemetry fields."},
        {"session_context", buildStructType("session_attr"), "Session state and interaction timing metadata."},
        {"payment_details", buildStructType("payment_attr"), "Payment instrument and billing summary attributes."},
        {"attribution", buildStructType("attrib_field"), "Marketing channel and campaign attribution fields."},
        {"geo_context", buildStructType("geo_field"), "Resolved geographic and network location attributes."},
        {"telemetry_metrics", buildStructType("metric_val"), "Runtime latency, throughput, and diagnostic metrics."},
        {"risk_signals", buildStructType("risk_flag"), "Fraud scoring and anomaly detection signal attributes."}
    };

    private static String buildStructType(String fieldPrefix) {
        StringBuilder sb = new StringBuilder(STRUCT_TYPE_TARGET_LEN + 64);
        sb.append("struct<");
        for (int i = 0; ; i++) {
            String field = fieldPrefix + "_" + i + ":" + FIELD_TYPES[i % FIELD_TYPES.length];
            int nextLen = sb.length() + (i > 0 ? 1 : 0) + field.length() + 1; // +1 for closing '>'
            if (nextLen > STRUCT_TYPE_TARGET_LEN) {
                break;
            }
            if (i > 0) {
                sb.append(',');
            }
            sb.append(field);
        }
        return sb.append('>').toString();
    }

    public static void main(String[] args) throws Exception {
        Options options = new Options()
                .addOption("h", "help", false, "Print help")
                .addOption(null, "hms-host", true, "HMS hostname (default: localhost)")
                .addOption(null, "nn-host", true, "NameNode hostname (default: localhost)")
                .addOption(null, "partitions", true, "Number of partitions to create (default: 10000)");

        CommandLine cmd = new DefaultParser().parse(options, args);
        if (cmd.hasOption("help")) {
            new HelpFormatter().printHelp("Concurrent-Partition-Gen", options, true);
            return;
        }

        int partitions = Integer.parseInt(cmd.getOptionValue("partitions", String.valueOf(DEFAULT_PARTITIONS)));
        if (partitions <= 0) {
            throw new IllegalArgumentException("--partitions must be positive: " + partitions);
        }

        Configuration conf = loadConf(cmd);
        initKerberosIfEnabled(conf);

        String tableLocation = createTable(conf);
        createPartitionDirs(conf, tableLocation, partitions);
        LOG.info("Done. Run: MSCK REPAIR TABLE {}.{};", DB, TABLE);
    }

    private static Configuration loadConf(CommandLine cmd) {
        Configuration conf = new Configuration();
        String[] confDirs = {
            System.getenv("HADOOP_CONF_DIR"), System.getenv("HIVE_CONF_DIR"), "/etc/hadoop/conf", "/etc/hive/conf"
        };
        for (String dir : confDirs) {
            if (dir == null || dir.isBlank()) {
                continue;
            }
            for (String file : new String[] {"core-site.xml", "hdfs-site.xml", "hive-site.xml"}) {
                File xml = new File(dir.trim(), file);
                if (xml.isFile()) {
                    conf.addResource(new Path(xml.getAbsolutePath()));
                }
            }
        }

        String fsUri = conf.get("fs.defaultFS");
        if (cmd.hasOption("nn-host") || fsUri == null || fsUri.startsWith("file:")) {
            conf.set("fs.defaultFS", "hdfs://" + cmd.getOptionValue("nn-host", "localhost") + ":9000");
        }
        conf.setIfUnset("fs.hdfs.impl", "org.apache.hadoop.hdfs.DistributedFileSystem");

        String hmsUri = conf.get("metastore.thrift.uris", conf.get("hive.metastore.uris"));
        if (cmd.hasOption("hms-host") || hmsUri == null || hmsUri.isBlank()) {
            hmsUri = "thrift://" + cmd.getOptionValue("hms-host", "localhost") + ":9083";
            conf.set("metastore.thrift.uris", hmsUri);
            conf.set("hive.metastore.uris", hmsUri);
        }

        LOG.info("HMS={}  HDFS={}", hmsUri, conf.get("fs.defaultFS"));
        return conf;
    }

    private static void initKerberosIfEnabled(Configuration conf) throws IOException {
        boolean kerberos = "kerberos".equalsIgnoreCase(conf.get("hadoop.security.authentication"))
                || conf.getBoolean("metastore.sasl.enabled", false)
                || conf.getBoolean("hive.metastore.sasl.enabled", false);
        if (kerberos) {
            UserGroupInformation.setConfiguration(conf);
            UserGroupInformation.getLoginUser(); // uses active kinit ticket cache
        }
    }

    private static String createTable(Configuration conf) throws TException {
        String dbLoc = conf.get("fs.defaultFS") + DB_LOCATION;
        String tableLoc = dbLoc + "/" + TABLE;

        try (HiveMetaStoreClient client = new HiveMetaStoreClient(conf, null, false)) {
            try {
                client.getDatabase(DB);
            } catch (NoSuchObjectException e) {
                client.createDatabase(new Database(DB, "java created database", dbLoc, null));
            }
            if (client.tableExists(DB, TABLE)) {
                String existing = client.getTable(DB, TABLE).getSd().getLocation();
                LOG.info("Table exists; using location: {}", existing);
                return existing;
            }

            Table table = new Table();
            table.setDbName(DB);
            table.setTableName(TABLE);
            table.setTableType("EXTERNAL_TABLE");
            table.putToParameters("EXTERNAL", "TRUE");
            table.addToPartitionKeys(
                    new FieldSchema(PART_COL, "string", "Partition column grouping event directories"));

            StorageDescriptor sd = new StorageDescriptor();
            sd.setLocation(tableLoc);
            sd.setInputFormat("org.apache.hadoop.hive.ql.io.parquet.MapredParquetInputFormat");
            sd.setOutputFormat("org.apache.hadoop.hive.ql.io.parquet.MapredParquetOutputFormat");
            for (String[] col : COLUMNS) {
                sd.addToCols(new FieldSchema(col[0], col[1], col[2]));
            }

            SerDeInfo serde = new SerDeInfo();
            serde.setSerializationLib("org.apache.hadoop.hive.ql.io.parquet.serde.ParquetHiveSerDe");
            sd.setSerdeInfo(serde);
            table.setSd(sd);

            client.createTable(table);
            LOG.info("Created table {}.{} at {}", DB, TABLE, tableLoc);
            return tableLoc;
        }
    }

    private static void createPartitionDirs(Configuration conf, String tableLocation, int partitions)
            throws IOException {
        FileSystem fs = new Path(tableLocation).getFileSystem(conf);
        fs.mkdirs(new Path(tableLocation));

        long start = System.currentTimeMillis();
        AtomicInteger next = new AtomicInteger();
        AtomicInteger created = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        String prefix = tableLocation + "/" + PART_COL + "=pc";

        try (ExecutorService executor = Executors.newFixedThreadPool(THREADS)) {
            List<CompletableFuture<Void>> futures = new ArrayList<>(THREADS);
            for (int t = 0; t < THREADS; t++) {
                futures.add(CompletableFuture.runAsync(
                        () -> {
                            int i;
                            while ((i = next.getAndIncrement()) < partitions) {
                                Path dir = new Path(prefix + i);
                                try {
                                    if (fs.mkdirs(dir)) {
                                        int done = created.incrementAndGet();
                                        if (done % 1000 == 0 || done == partitions) {
                                            LOG.info(
                                                    "Progress: {}/{} dirs created ({} ms)",
                                                    done,
                                                    partitions,
                                                    System.currentTimeMillis() - start);
                                        }
                                    } else {
                                        failed.incrementAndGet();
                                    }
                                } catch (IOException e) {
                                    failed.incrementAndGet();
                                    LOG.error("Failed mkdirs {}: {}", dir, e.getMessage());
                                }
                            }
                        },
                        executor));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        }

        LOG.info("Created {} dirs in {} ms", created.get(), System.currentTimeMillis() - start);
        if (failed.get() > 0) {
            throw new IOException("Failed to create " + failed.get() + " partition directories");
        }
    }
}
