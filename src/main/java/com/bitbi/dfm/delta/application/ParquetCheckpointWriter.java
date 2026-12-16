package com.bitbi.dfm.delta.application;

import com.bitbi.dfm.delta.grpc.v2.Value;
import com.bitbi.dfm.site.domain.TableSchema;
import com.bitbi.dfm.site.domain.TableSchema.ColumnDefinition;
import com.google.protobuf.ByteString;
import org.apache.avro.Conversions;
import org.apache.avro.LogicalType;
import org.apache.avro.LogicalTypes;
import org.apache.avro.Schema;
import org.apache.avro.data.TimeConversions;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.column.ParquetProperties;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.OutputFile;
import org.apache.parquet.io.PositionOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Renders a checkpoint table's folded state to a typed Parquet snapshot for Power BI egress
 * (Delta Client v2 — 022, Task 4, CR §12).
 *
 * <p>The Parquet schema is typed from {@code site_schemas} via {@link ParquetSchemaMapper}; each wire
 * {@link Value} is coerced to its <em>declared</em> column type rather than its oneof case, because
 * dates, timestamps and decimals arrive as ISO / decimal <b>strings</b> (client FR-004) and must be
 * parsed by the schema. Logical types (decimal, date, timestamp-micros) are written through the
 * standard Avro conversions ({@link #logicalTypeModel()}); a reader using the same model reads exact
 * {@link BigDecimal}/{@link LocalDate}/{@link Instant} values back. Writing is Hadoop-free
 * ({@link OutputFile} + {@link PlainParquetConfiguration}), mirroring the T4.1 smoke proof.</p>
 *
 * <p>A checkpoint snapshot streams to a local file ({@link #writeParquet}, issue #112) so the peak
 * is one row-group buffer rather than the whole table; the small, seal-bounded per-segment egress
 * slice still renders in memory ({@link #write}).</p>
 *
 * @author Data Forge Team
 * @version 1.0.0
 */
public final class ParquetCheckpointWriter {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ParquetCheckpointWriter.class);

    private static final CompressionCodecName CODEC = CompressionCodecName.SNAPPY;

    /**
     * Data page v1 and the v1 encodings, set explicitly (issue #408): Bit BI's decoder reads neither
     * data page v2 nor the DELTA encodings, and a checkpoint snapshot is what its {@code /snapshot}
     * serves. parquet-mr defaults to this today; the constant keeps a library upgrade from changing
     * the files silently. Pinned by a test that reads the encodings back from a written file.
     */
    static final ParquetProperties.WriterVersion WRITER_VERSION = ParquetProperties.WriterVersion.PARQUET_1_0;

    private ParquetCheckpointWriter() {
    }

    /**
     * Stream the rows to a local Parquet file typed from the table schema.
     *
     * <p>Nothing but the current Parquet row group is held in heap (issue #112): the rows are
     * traversed, not collected, and the encoded file goes straight to {@code output}. The traversal
     * happens twice only when the table declares decimal columns whose envelope must be measured
     * losslessly before the schema is fixed.</p>
     *
     * @param output        the local file to write (truncated if it exists)
     * @param tableName     table name (Parquet record name)
     * @param tableSchema   the stored PG schema for the table
     * @param rows          each row's column → wire value (present columns only; absent = null cell)
     * @param maxBytes      refuse to put more than this many bytes on local disk
     * @param rowGroupBytes the configured row-group budget ({@link DeltaParquetProperties})
     * @param lease         this file's share of the shared scratch directory (issue #150)
     * @throws ArtifactSizeLimitExceededException as soon as the next write would cross {@code maxBytes}
     * @throws ScratchBudgetExceededException     when the shared scratch directory has no room
     */
    public static DecimalDegradeTally writeParquet(Path output, String tableName, TableSchema tableSchema,
                                    Iterable<Map<String, Value>> rows, long maxBytes, long rowGroupBytes,
                                    ScratchLease lease) {
        return writeParquet(output, tableName, tableSchema, rows, row -> row, row -> null,
                maxBytes, rowGroupBytes, lease);
    }

    /**
     * {@link #writeParquet(Path, String, TableSchema, Iterable, long, long, ScratchLease)} over rows
     * of any shape, each read for its cells and for the client's row hash (issue #369) — the form the
     * folded path uses, whose rows are {@link ChangelogFold.FoldedRow}s.
     *
     * @param cells   a row's column → wire value (present columns only; absent = null cell)
     * @param rowHash a row's 32-byte hash, or {@code null} for none
     */
    static <R> DecimalDegradeTally writeParquet(Path output, String tableName, TableSchema tableSchema,
                                                Iterable<R> rows,
                                                Function<? super R, Map<String, Value>> cells,
                                                Function<? super R, ByteString> rowHash,
                                                long maxBytes, long rowGroupBytes, ScratchLease lease) {
        Iterable<Map<String, Value>> cellRows = () -> {
            java.util.Iterator<R> source = rows.iterator();
            return new java.util.Iterator<>() {
                @Override
                public boolean hasNext() {
                    return source.hasNext();
                }

                @Override
                public Map<String, Value> next() {
                    return cells.apply(source.next());
                }
            };
        };
        Schema avro = widenDecimalsToFit(ParquetSchemaMapper.toAvroSchema(tableName, tableSchema), cellRows);
        DecimalDegradeTally nonFinite;
        try (OpenTable table = openTable(output, tableName, tableSchema, avro, maxBytes, rowGroupBytes, lease)) {
            for (R row : rows) {
                table.write(cells.apply(row), rowHash.apply(row));
            }
            nonFinite = table.tally();
        }
        warnDegraded(tableName, nonFinite);
        return nonFinite;
    }

    /**
     * One table's Parquet file, open and fed row by row — what {@link #writeParquet} is composed of,
     * and the form the bootstrap build needs (issue #292).
     *
     * <p>That build has no per-table row collection to iterate: the rows of every table arrive
     * interleaved from a single pass over the locally written frame, so a group of tables is open at
     * once and each record is routed to its table. Rendering it through anything but the pieces
     * {@code writeParquet} uses would be a second renderer, and the two artifacts of one site would
     * eventually disagree about the same cell — so the schema, the coercion and the degradation
     * tally here are literally the ones the general path uses.</p>
     *
     * <p>The Avro schema is passed in rather than derived here, because the decimal envelope
     * ({@link DecimalEnvelope}) can only be closed once every row has been seen — which for the
     * streaming caller is a pass of its own, before any writer is opened.</p>
     *
     * @param output        the local file to write (truncated if it exists)
     * @param tableName     table name, for the failure message
     * @param tableSchema   the stored PG schema, which drives coercion by declared type
     * @param avro          the record schema to write, decimals already widened
     * @param maxBytes      refuse to put more than this many bytes on local disk
     * @param rowGroupBytes the configured row-group budget
     * @param lease         this file's share of the shared scratch directory (issue #150)
     * @return the open writer; the caller closes it and reports {@link OpenTable#tally()}
     */
    static OpenTable openTable(Path output, String tableName, TableSchema tableSchema, Schema avro,
                               long maxBytes, long rowGroupBytes, ScratchLease lease) {
        return new OpenTable(output, tableName, tableSchema, avro, maxBytes, rowGroupBytes, lease);
    }

    /** See {@link #openTable}. */
    static final class OpenTable implements AutoCloseable {

        private final String tableName;
        private final TableSchema tableSchema;
        private final Schema avro;
        private final DecimalDegradeTally nonFinite = new DecimalDegradeTally();
        private final ParquetWriter<GenericRecord> writer;
        private long rowCount;

        private OpenTable(Path output, String tableName, TableSchema tableSchema, Schema avro,
                          long maxBytes, long rowGroupBytes, ScratchLease lease) {
            this.tableName = tableName;
            this.tableSchema = tableSchema;
            this.avro = avro;
            try {
                this.writer = AvroParquetWriter.<GenericRecord>builder(
                                new FileOutputFile(output, maxBytes, lease))
                        .withSchema(avro)
                        .withDataModel(logicalTypeModel())
                        .withConf(new PlainParquetConfiguration())
                        .withRowGroupSize(rowGroupBytes)
                        .withCompressionCodec(CODEC)
                        .withWriterVersion(WRITER_VERSION)
                        .build();
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to write Parquet file for table " + tableName, e);
            }
        }

        void write(Map<String, Value> row) {
            write(row, null);
        }

        /** Write one row with the client's row hash (issue #369), {@code null} for none. */
        void write(Map<String, Value> row, ByteString rowHash) {
            try {
                writer.write(toRecord(avro, tableSchema, row, rowHash, nonFinite));
                rowCount++;
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to write Parquet file for table " + tableName, e);
            }
        }

        /** How many rows this writer was fed — the row count the {@code checkpoints} row records. */
        long rowCount() {
            return rowCount;
        }

        /** The degradation tally so far; complete once every row has been written. */
        DecimalDegradeTally tally() {
            return nonFinite;
        }

        @Override
        public void close() {
            try {
                writer.close();
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to write Parquet file for table " + tableName, e);
            }
        }
    }

    /**
     * Write pre-built Avro records to an in-memory Parquet file (shared by the checkpoint and
     * delta writers).
     */
    static byte[] write(Schema avro, List<GenericRecord> records, String tableName, long rowGroupBytes) {
        InMemoryOutputFile output = new InMemoryOutputFile();
        try (ParquetWriter<GenericRecord> writer = AvroParquetWriter.<GenericRecord>builder(output)
                .withSchema(avro)
                .withDataModel(logicalTypeModel())
                .withConf(new PlainParquetConfiguration())
                .withRowGroupSize(rowGroupBytes)
                .withCompressionCodec(CODEC)
                .withWriterVersion(WRITER_VERSION)
                .build()) {
            for (GenericRecord record : records) {
                writer.write(record);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write Parquet file for table " + tableName, e);
        }
        return output.toByteArray();
    }

    /**
     * Coerce a wire value to the (possibly nullable-union) field schema's declared type.
     */
    static Object coerceValue(Value value, Schema fieldSchema) {
        return coerceValue(value, fieldSchema, new DecimalDegradeTally());
    }

    /**
     * As {@link #coerceValue(Value, Schema)}, counting the cells this pipeline cannot store under
     * their declared type (issue #215).
     *
     * <p>The single coercion seam both Parquet writers share, which is why the tally is threaded
     * here rather than duplicated in each. A non-finite {@code numeric} -- {@code NaN},
     * {@code +/-Infinity}, all legal in PostgreSQL -- has no Parquet DECIMAL representation, so the
     * cell is written NULL; counting it here is what keeps that from being silent, since the value
     * is otherwise indistinguishable in the file from a column that really was NULL.</p>
     *
     * @param value       the wire value
     * @param fieldSchema the Avro field schema to coerce into
     * @param nonFinite   tally incremented once per degraded cell
     * @return the coerced value, or {@code null} when absent, NULL or unrepresentable
     */
    static Object coerceValue(Value value, Schema fieldSchema, DecimalDegradeTally nonFinite) {
        if (value != null && ValueMapper.isUnrepresentable(value)) {
            // NaN, +/-Infinity and a token BigDecimal cannot parse are all written NULL, whatever
            // the destination (issue #215).
            //
            // A destination-aware rule preserves more -- a bare `numeric` maps to Avro STRING and
            // could carry the token verbatim, `double precision` maps to DOUBLE and holds NaN
            // natively -- and is deliberately NOT done here. It was tried in review round 2 and
            // taken back out: it made the Parquet writers disagree with the SQL path about the same
            // cell (checkpoint keeps the value, delta stream nulls it), and the coercion changes it
            // required narrowed a non-finite into a bigint column as 0. Its own ticket.
            if (ValueMapper.isMalformedDecimal(value)) {
                nonFinite.malformed();
            } else {
                nonFinite.nonFinite();
            }
            return null;
        }
        return coerce(value, branch(fieldSchema), nonFinite);
    }

    static Schema widenDecimalsToFit(Schema recordSchema, Iterable<Map<String, Value>> rows) {
        DecimalEnvelope envelope = decimalEnvelope(recordSchema);
        if (!envelope.measuresAnything()) {
            return recordSchema;
        }
        for (Map<String, Value> row : rows) {
            envelope.observe(row);
        }
        return envelope.widened();
    }

    /**
     * The incremental form of {@link #widenDecimalsToFit}: observe rows one at a time, then close
     * the envelope (issue #292).
     *
     * <p>{@code widenDecimalsToFit} traverses the rows twice — once to measure, once to write —
     * which the general path affords by holding the table's rows in the fold. The bootstrap build
     * holds nothing: it measures every table in one pass over the local frame and writes them in the
     * passes after it, so measuring has to be something a caller can drive record by record. Both
     * paths reach it through this one accumulator, so a schema widened on one is the schema widened
     * on the other.</p>
     */
    static DecimalEnvelope decimalEnvelope(Schema recordSchema) {
        return new DecimalEnvelope(recordSchema);
    }

    /** See {@link #decimalEnvelope}. */
    static final class DecimalEnvelope {

        private final Schema recordSchema;
        private final Map<String, LogicalTypes.Decimal> declared = new java.util.LinkedHashMap<>();
        private final Map<String, Integer> needed = new java.util.LinkedHashMap<>();

        private DecimalEnvelope(Schema recordSchema) {
            this.recordSchema = recordSchema;
            for (Schema.Field field : recordSchema.getFields()) {
                if (branch(field.schema()).getLogicalType() instanceof LogicalTypes.Decimal decimal) {
                    declared.put(field.name(), decimal);
                    needed.put(field.name(), decimal.getPrecision());
                }
            }
        }

        /** Whether this table declares a decimal column at all — if not, no pass is worth making. */
        boolean measuresAnything() {
            return !declared.isEmpty();
        }

        void observe(Map<String, Value> row) {
            for (Map.Entry<String, LogicalTypes.Decimal> column : declared.entrySet()) {
                Value value = row.get(column.getKey());
                Object java = value == null ? null : ValueMapper.toJava(value);
                if (java == null) {
                    continue;
                }
                BigDecimal measurable = toBigDecimal(java);
                if (measurable == null) {
                    continue;
                }
                needed.merge(column.getKey(), measurable
                        .setScale(column.getValue().getScale(), RoundingMode.HALF_UP).precision(), Math::max);
            }
        }

        /** The record schema with every declared decimal wide enough for what was observed. */
        Schema widened() {
            return ParquetCheckpointWriter.widen(recordSchema, declared, needed);
        }
    }

    private static Schema widen(Schema recordSchema,
                                Map<String, LogicalTypes.Decimal> declared,
                                Map<String, Integer> needed) {
        Map<String, Integer> widened = null;
        for (Map.Entry<String, LogicalTypes.Decimal> column : declared.entrySet()) {
            LogicalTypes.Decimal decimal = column.getValue();
            int asked = needed.get(column.getKey());
            int precision = ParquetSchemaMapper.cappedDecimalPrecision(asked);
            if (precision > decimal.getPrecision()) {
                if (widened == null) {
                    widened = new java.util.LinkedHashMap<>();
                }
                widened.put(column.getKey(), precision);
                if (asked > precision) {
                    log.warn("Column {} of table {} declared decimal({},{}) but its data needs precision {} — "
                                    + "widening the Parquet type to the cap of {}; a value needing more is "
                                    + "written NULL (check the declared schema against the data, issue #382)",
                            column.getKey(), recordSchema.getName(), decimal.getPrecision(),
                            decimal.getScale(), asked, precision);
                } else {
                    log.warn("Column {} of table {} declared decimal({},{}) but its data needs precision {} — "
                                    + "widening the Parquet type (check the declared schema against the data)",
                            column.getKey(), recordSchema.getName(), decimal.getPrecision(),
                            decimal.getScale(), precision);
                }
            }
        }
        if (widened == null) {
            return recordSchema;
        }
        List<Schema.Field> fields = new java.util.ArrayList<>(recordSchema.getFields().size());
        for (Schema.Field field : recordSchema.getFields()) {
            Schema fieldSchema = field.schema();
            Integer precision = widened.get(field.name());
            if (precision != null) {
                LogicalTypes.Decimal decimal = (LogicalTypes.Decimal) branch(fieldSchema).getLogicalType();
                Schema wider = LogicalTypes.decimal(precision, decimal.getScale())
                        .addToSchema(Schema.create(Schema.Type.BYTES));
                fieldSchema = fieldSchema.getType() == Schema.Type.UNION
                        ? Schema.createUnion(Schema.create(Schema.Type.NULL), wider)
                        : wider;
            }
            fields.add(new Schema.Field(field.name(), fieldSchema, field.doc(), field.defaultVal()));
        }
        return Schema.createRecord(recordSchema.getName(), recordSchema.getDoc(),
                recordSchema.getNamespace(), recordSchema.isError(), fields);
    }

    /**
     * Avro data model carrying the logical-type conversions used on both write and read, so decimal /
     * date / timestamp-micros columns round-trip as typed Java values.
     */
    public static GenericData logicalTypeModel() {
        GenericData model = new GenericData();
        model.addLogicalTypeConversion(new Conversions.DecimalConversion());
        model.addLogicalTypeConversion(new TimeConversions.DateConversion());
        model.addLogicalTypeConversion(new TimeConversions.TimestampMicrosConversion());
        return model;
    }

    private static GenericRecord toRecord(Schema avro, TableSchema tableSchema, Map<String, Value> row,
                                          ByteString rowHash, DecimalDegradeTally nonFinite) {
        GenericRecord record = new GenericData.Record(avro);
        for (ColumnDefinition column : tableSchema.columns()) {
            Schema fieldType = branch(avro.getField(column.name()).schema());
            Value cell = row.get(column.name());
            record.put(column.name(), coerceValue(cell, fieldType, nonFinite));
        }
        // Every schema ParquetSchemaMapper builds has the column; a caller-built one may not.
        if (avro.getField(ParquetSchemaMapper.ROW_HASH_COLUMN) != null) {
            record.put(ParquetSchemaMapper.ROW_HASH_COLUMN, RowHash.hex(rowHash));
        }
        return record;
    }

    private static Object coerce(Value value, Schema type,
                                 DecimalDegradeTally nonFinite) {
        Object java = value == null ? null : ValueMapper.toJava(value);
        if (java == null) {
            return null;
        }
        LogicalType logical = type.getLogicalType();
        if (logical instanceof LogicalTypes.Decimal decimal) {
            BigDecimal exact = toBigDecimal(java);
            if (exact == null) {
                // Present, but with no DECIMAL representation: stored NULL and reported by the
                // caller's tally rather than thrown (issue #215). Reached by a non-finite double or
                // an unparseable string bound for a decimal column -- routes the wire-case check
                // cannot see, which is why the guard lives at the destination type.
                // Classified by the token, not by the Java type it arrived as: a legal PostgreSQL
                // NaN sent as a string_value is still non_finite, and calling it "malformed" would
                // page someone to chase a client defect that does not exist.
                if (java instanceof CharSequence text
                        && ValueMapper.isNonFiniteDecimal(Value.newBuilder()
                                .setDecimalValue(text.toString()).build())) {
                    nonFinite.nonFinite();
                } else if (java instanceof Double || java instanceof Float) {
                    nonFinite.nonFinite();
                } else {
                    nonFinite.malformed();
                }
                return null;
            }
            BigDecimal scaled = exact.setScale(decimal.getScale(), RoundingMode.HALF_UP);
            if (scaled.precision() > decimal.getPrecision()) {
                // More digits than the column is typed at. Every writer widens its decimal columns
                // to the data before writing (PR #55), so the only value that reaches this is one
                // the widening could not take: past ParquetSchemaMapper.MAX_DECIMAL_PRECISION
                // (issue #382). Written NULL and counted, like a non-finite value, instead of a
                // column every exact reader would refuse with the whole file.
                nonFinite.overflow();
                return null;
            }
            return scaled;
        }
        if (logical instanceof LogicalTypes.Date) {
            return toLocalDate(java);
        }
        if (logical instanceof LogicalTypes.TimestampMicros) {
            return toInstant(java);
        }
        return switch (type.getType()) {
            case LONG -> toNumber(java).longValue();
            case INT -> toNumber(java).intValue();
            case FLOAT -> toNumber(java).floatValue();
            case DOUBLE -> toNumber(java).doubleValue();
            case BOOLEAN -> (java instanceof Boolean b) ? b : toBoolean(java.toString());
            case BYTES -> ByteBuffer.wrap(toBytes(java));
            default -> java.toString();
        };
    }

    /**
     * One line per rendered table, not per cell: the workload that produces these writes them
     * continuously (a PostgreSQL numeric column cycling through NaN / +/-Infinity), so a line per
     * value would bury the log. The two reasons are reported separately because their remedies
     * differ -- see {@link DecimalDegradeTally}.
     */
    static void warnDegraded(String tableName, DecimalDegradeTally tally) {
        if (tally.nonFiniteCount() > 0) {
            log.warn("Table {}: {} decimal cell(s) written as NULL -- the value is NaN or "
                    + "+/-Infinity, which Parquet DECIMAL cannot represent (issue #215)",
                    tableName, tally.nonFiniteCount());
        }
        if (tally.overflowCount() > 0) {
            log.warn("Table {}: {} decimal cell(s) written as NULL -- the value needs more than {} "
                    + "digits at the column's scale, which no Parquet decimal column of this pipeline "
                    + "carries (check the declared schema against the data, issue #382)",
                    tableName, tally.overflowCount(), ParquetSchemaMapper.MAX_DECIMAL_PRECISION);
        }
        if (tally.malformedCount() > 0) {
            log.warn("Table {}: {} decimal cell(s) written as NULL -- the token could not be parsed "
                    + "as a decimal at all, which is a client defect rather than a value this "
                    + "pipeline cannot store (issue #215)",
                    tableName, tally.malformedCount());
        }
    }

    private static Schema branch(Schema schema) {
        if (schema.getType() == Schema.Type.UNION) {
            return schema.getTypes().stream()
                    .filter(t -> t.getType() != Schema.Type.NULL)
                    .findFirst().orElseThrow();
        }
        return schema;
    }

    /**
     * Coerce a boolean sent as text. Accepts PostgreSQL's canonical forms and common variants;
     * {@code Boolean.parseBoolean} returned {@code false} for everything except "true", silently
     * turning a "t"/"f"/"1"/"0" column all-false (review r4). Unrecognized text throws (like the
     * strict date/decimal coercions), so CheckpointService's per-table catch skips just that table.
     */
    private static boolean toBoolean(String text) {
        return switch (text.trim().toLowerCase()) {
            case "t", "true", "1", "y", "yes" -> true;
            case "f", "false", "0", "n", "no" -> false;
            default -> throw new IllegalArgumentException("Not a boolean: '" + text + "'");
        };
    }

    /**
     * The decimal a column of that declared type can hold, or {@code null} when the value has no
     * DECIMAL representation at all (issue #215, review round 1).
     *
     * <p>The check belongs here rather than at the wire type: a non-finite value reaches a decimal
     * column by more routes than {@code decimal_value}. Protobuf {@code double} carries
     * {@code NaN} and {@code +/-Infinity} natively, and a {@code string_value} of {@code "NaN"} is
     * equally possible, so guarding only the decimal token left both of those throwing out of the
     * writer and costing the table its file -- the exact blast radius #215 exists to close.</p>
     *
     * <p>Package-private for {@link ParquetSchemaMapper#overflowsParquetDecimal}, which must read a
     * value the way the writers do (issue #393).</p>
     */
    static BigDecimal toBigDecimal(Object java) {
        if (java instanceof BigDecimal bd) {
            return bd;
        }
        if (java instanceof Double d && !Double.isFinite(d)) {
            return null;
        }
        if (java instanceof Float f && !Float.isFinite(f)) {
            return null;
        }
        if (java instanceof CharSequence text) {
            try {
                return new BigDecimal(text.toString());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return new BigDecimal(java.toString());
    }

    private static Number toNumber(Object java) {
        if (java instanceof Number n) {
            return n;
        }
        return new BigDecimal(java.toString());
    }

    private static byte[] toBytes(Object java) {
        if (java instanceof byte[] bytes) {
            return bytes;
        }
        return java.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static LocalDate toLocalDate(Object java) {
        if (java instanceof LocalDate d) {
            return d;
        }
        if (java instanceof Number n) {
            return LocalDate.ofEpochDay(n.longValue());
        }
        return LocalDate.parse(java.toString());
    }

    private static Instant toInstant(Object java) {
        if (java instanceof Instant i) {
            return i;
        }
        String text = java.toString();
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException ignored) {
            // fall through to offset / local parsing
        }
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException ignored) {
            // fall through to local-as-UTC parsing
        }
        return LocalDateTime.parse(text).toInstant(ZoneOffset.UTC);
    }

    /**
     * Parquet {@link OutputFile} backed by a {@link ByteArrayOutputStream} — keeps the materialized
     * snapshot in memory so it can be handed straight to S3 (no temp file, no Hadoop FS).
     */
    private static final class InMemoryOutputFile implements OutputFile {

        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        @Override
        public PositionOutputStream create(long blockSizeHint) {
            return positionStream();
        }

        @Override
        public PositionOutputStream createOrOverwrite(long blockSizeHint) {
            buffer.reset();
            return positionStream();
        }

        @Override
        public boolean supportsBlockSize() {
            return false;
        }

        @Override
        public long defaultBlockSize() {
            return 0L;
        }

        byte[] toByteArray() {
            return buffer.toByteArray();
        }

        private PositionOutputStream positionStream() {
            return new PositionOutputStream() {
                private long pos = 0L;

                @Override
                public long getPos() {
                    return pos;
                }

                @Override
                public void write(int b) {
                    buffer.write(b);
                    pos++;
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    buffer.write(b, off, len);
                    pos += len;
                }
            };
        }
    }
}
