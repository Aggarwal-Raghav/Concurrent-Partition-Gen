# Concurrent-Partition-Gen

Creates `test_db.test_tbl` (external table at `/warehouse/tablespace/external/hive/test_db.db/test_tbl`) in HMS (Hive 4.3.0-SNAPSHOT / master) and concurrently creates partition directories in HDFS (default **10,000**) so `MSCK REPAIR TABLE` crosses the 2 GiB Thrift limit on batch 4 (`batch.size = 3000`).

The table is stored as Parquet with 10 realistically commented columns (2 scalar columns + 8 nested `struct<...>` columns, each `TYPE_NAME` ~28 KB within the 32,672-char JDO limit and comments within the 256-char JDO limit) ≈ 225 KB per Thrift `Partition` (~1.89 GiB at 9,000 partitions, ~2.10 GiB at 10,000 partitions).

Cluster XML configs (`core-site.xml`, `hdfs-site.xml`, `hive-site.xml`) are auto-loaded from `$HADOOP_CONF_DIR`, `$HIVE_CONF_DIR`, `/etc/hadoop/conf`, and `/etc/hive/conf`. On Kerberized clusters, run `kinit` first and the active ticket cache is picked up automatically.

## Build

```bash
mvn clean package
```

## Usage

```bash
# Local defaults (localhost:9083, localhost:9000):
java -jar target/Concurrent-Partition-Gen-1.0-SNAPSHOT-jar-with-dependencies.jar

# Remote cluster node (run kinit first if Kerberized):
kinit user@REALM
java -jar Concurrent-Partition-Gen-1.0-SNAPSHOT-jar-with-dependencies.jar \
  --hms-host hms1.example.com \
  --nn-host nn1.example.com \
  --partitions 10000
```

Then run:

```sql
MSCK REPAIR TABLE test_db.test_tbl;
```

