package sqlancer.clickhouse.transport;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.clickhouse.client.api.data_formats.RowBinaryWithNamesAndTypesFormatReader;
import com.clickhouse.client.api.data_formats.internal.BinaryStreamReader;
import com.clickhouse.client.api.query.QuerySettings;
import com.clickhouse.data.ClickHouseColumn;

import sqlancer.IgnoreMeException;
import sqlancer.Main;
import sqlancer.clickhouse.ClickHouseProvider.ClickHouseGlobalState;
import sqlancer.common.query.ExpectedErrors;
import sqlancer.common.query.SQLQueryAdapter;

public final class ClickHouseTypedResult {

    public enum Relation {
        BAG, ORDERED, SUBBAG, DISTINCT
    }

    public static final class IncompleteComparison extends IgnoreMeException {
        private static final long serialVersionUID = 1L;
        private final String reason;

        private IncompleteComparison(String reason) {
            this.reason = reason;
        }

        @Override
        public String getMessage() {
            return "Incomplete ClickHouse comparison: " + reason;
        }
    }

    private record Row(List<ByteBuffer> cells) {
        String describe(List<String> types) {
            List<String> values = new ArrayList<>();
            for (int i = 0; i < cells.size(); i++) {
                ByteBuffer cell = cells.get(i);
                values.add(types.get(i) + ":0x"
                        + HexFormat.of().formatHex(cell.array(), cell.position(), cell.limit()));
            }
            return values.toString();
        }
    }

    private final String query;
    private final List<String> types;
    private final List<Row> rows;

    private ClickHouseTypedResult(String query, List<String> types, List<Row> rows) {
        this.query = query;
        this.types = types;
        this.rows = rows;
    }

    public static ClickHouseTypedResult read(String query, ExpectedErrors errors, ClickHouseGlobalState state)
            throws SQLException {
        if (state.getOptions().logEachSelect()) {
            state.getState().logStatement(query);
            state.getLogger().writeCurrent(query);
            try {
                state.getLogger().getCurrentFileWriter().flush();
            } catch (IOException e) {
                throw new AssertionError(query, e);
            }
        }
        try (Statement statement = state.getConnection().createStatement()) {
            if (!(statement.getConnection() instanceof ClickHouseTransportConnection connection)) {
                throw new IncompleteComparison("no RowBinary transport");
            }
            ClickHouseTypedResult result = connection.getTransport().executeTypedQuery(query);
            Main.nrSuccessfulActions.incrementAndGet();
            return result;
        } catch (IncompleteComparison e) {
            Main.nrUnsuccessfulActions.incrementAndGet();
            if (state.getOptions().logEachSelect()) {
                state.getLogger().writeCurrent("-- " + e.getMessage());
            }
            throw e;
        } catch (SQLException e) {
            Main.nrUnsuccessfulActions.incrementAndGet();
            new SQLQueryAdapter(query, errors).checkException(e);
            throw new IgnoreMeException();
        }
    }

    static ClickHouseTypedResult parse(String query, InputStream input) throws IOException {
        byte[] bytes = input.readAllBytes();
        try {
            return new ExactReader(new ByteArrayInputStream(bytes)).readRows(query, bytes);
        } catch (IncompleteComparison e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            var failure = new IncompleteComparison("invalid RowBinary result: " + e.getMessage());
            failure.initCause(e);
            throw failure;
        }
    }

    private static final class ExactReader extends RowBinaryWithNamesAndTypesFormatReader {

        private final ByteArrayInputStream body;

        ExactReader(ByteArrayInputStream body) {
            super(body, new QuerySettings().setUseTimeZone("UTC"), new BinaryStreamReader.DefaultByteBufferAllocator());
            this.body = body;
        }

        private static void validate(ClickHouseColumn column) {
            if (column.getOriginalTypeName() == null || column.getOriginalTypeName().isBlank()) {
                throw new IncompleteComparison("missing type");
            }
            switch (column.getDataType()) {
            case Bool, UInt8, UInt16, UInt32, UInt64, UInt128, UInt256, Int8, Int16, Int32, Int64, Int128, Int256,
                    Float32, Float64, Decimal, Decimal32, Decimal64, Decimal128, Decimal256, String, FixedString, Date,
                    Date32, DateTime, DateTime32, DateTime64, Time, Time64, Enum8, Enum16, IPv4, IPv6, UUID:
                return;
            case Tuple, Array, Map:
                column.getNestedColumns().forEach(ExactReader::validate);
                return;
            default:
                throw new IncompleteComparison("unsupported type " + column.getOriginalTypeName());
            }
        }

        ClickHouseTypedResult readRows(String query, byte[] bytes) throws IOException {
            if (getSchema() == null || getSchema().getColumns().isEmpty()) {
                throw new IncompleteComparison("missing schema");
            }
            List<ClickHouseColumn> columns = getSchema().getColumns();
            columns.forEach(ExactReader::validate);
            List<Row> rows = new ArrayList<>();
            while (body.available() != 0) {
                List<ByteBuffer> cells = new ArrayList<>(columns.size());
                for (ClickHouseColumn column : columns) {
                    int start = bytes.length - body.available();
                    binaryStreamReader.skipValue(column);
                    int length = bytes.length - body.available() - start;
                    if (length <= 0 || column.isNullable() && bytes[start] != 0 && bytes[start] != 1) {
                        throw new IncompleteComparison("invalid value for " + column.getOriginalTypeName());
                    }
                    cells.add(ByteBuffer.wrap(bytes, start, length));
                }
                rows.add(new Row(cells));
            }
            List<String> types = columns.stream().map(ClickHouseColumn::getOriginalTypeName).toList();
            return new ClickHouseTypedResult(query, types, rows);
        }
    }

    public void assertMatches(ClickHouseTypedResult other, Relation relation) {
        Objects.requireNonNull(relation);
        if (!types.equals(other.types)) {
            throw mismatch(other, relation, "schema " + types + " vs " + other.types);
        }
        if (relation == Relation.ORDERED) {
            for (int i = 0; i < Math.max(rows.size(), other.rows.size()); i++) {
                Row left = i < rows.size() ? rows.get(i) : null;
                Row right = i < other.rows.size() ? other.rows.get(i) : null;
                if (!Objects.equals(left, right)) {
                    throw mismatch(other, relation,
                            "row " + (i + 1) + ": " + describe(left) + " vs " + describe(right));
                }
            }
            return;
        }
        Map<Row, Integer> left = counts(relation);
        Map<Row, Integer> right = other.counts(relation);
        Row missing = firstExcess(left, right);
        Row extra = relation == Relation.SUBBAG ? null : firstExcess(right, left);
        if (missing != null || extra != null) {
            String detail = missing == null ? "" : delta(missing, left, right);
            if (extra != null) {
                detail += (missing == null ? "" : ", ") + delta(extra, left, right);
            }
            throw mismatch(other, relation, detail);
        }
    }

    private String describe(Row row) {
        return row == null ? "<missing>" : row.describe(types);
    }

    private Map<Row, Integer> counts(Relation relation) {
        Map<Row, Integer> counts = new LinkedHashMap<>();
        for (Row row : rows) {
            if (relation == Relation.DISTINCT) {
                counts.put(row, 1);
            } else {
                counts.merge(row, 1, Integer::sum);
            }
        }
        return counts;
    }

    private static Row firstExcess(Map<Row, Integer> a, Map<Row, Integer> b) {
        for (var entry : a.entrySet()) {
            if (entry.getValue() > b.getOrDefault(entry.getKey(), 0)) {
                return entry.getKey();
            }
        }
        return null;
    }

    private String delta(Row row, Map<Row, Integer> left, Map<Row, Integer> right) {
        return describe(row) + " counts " + left.getOrDefault(row, 0) + " vs " + right.getOrDefault(row, 0);
    }

    private AssertionError mismatch(ClickHouseTypedResult other, Relation relation, String detail) {
        return new AssertionError(String.format("ClickHouse %s mismatch: %s%nLeft (%d rows): %s%nRight (%d rows): %s",
                relation, detail, rows.size(), query, other.rows.size(), other.query));
    }
}
