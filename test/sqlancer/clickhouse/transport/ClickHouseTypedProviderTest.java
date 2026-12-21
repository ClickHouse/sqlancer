package sqlancer.clickhouse.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import com.sun.net.httpserver.HttpServer;

import sqlancer.MainOptions;
import sqlancer.Randomly;
import sqlancer.SQLConnection;
import sqlancer.clickhouse.ClickHouseOptions;
import sqlancer.clickhouse.ClickHouseProvider;
import sqlancer.clickhouse.ClickHouseProvider.ClickHouseGlobalState;
import sqlancer.clickhouse.ClickHouseSchema;
import sqlancer.clickhouse.ClickHouseSchema.ClickHouseColumn;
import sqlancer.clickhouse.ClickHouseSchema.ClickHouseLancerDataType;
import sqlancer.clickhouse.ClickHouseSchema.ClickHouseTable;
import sqlancer.clickhouse.oracle.keycond.ClickHouseKeyConditionOracle;
import sqlancer.clickhouse.oracle.readorder.ClickHouseReadInOrderToggleOracle;
import sqlancer.clickhouse.transport.ClickHouseTypedResult.IncompleteComparison;
import sqlancer.common.oracle.TestOracle;

class ClickHouseTypedProviderTest {

    record Result(List<String> types, String hex) {
        byte[] binary() {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(types.size());
            for (int i = 0; i < types.size(); i++) {
                writeString(out, "c" + i);
            }
            types.forEach(type -> writeString(out, type));
            out.writeBytes(HexFormat.of().parseHex(hex));
            return out.toByteArray();
        }

        private static void writeString(ByteArrayOutputStream out, String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            assertTrue(bytes.length < 128);
            out.write(bytes.length);
            out.writeBytes(bytes);
        }
    }

    record Fixture(String name, Result left, Result right, boolean equal) {
        Fixture(String name, String type, String left, String right, boolean equal) {
            this(name, new Result(List.of(type), left), new Result(List.of(type), right), equal);
        }
    }

    static Stream<Fixture> fixtures() {
        return Stream.of(new Fixture("reordered bag", "UInt8", "010102", "020101", true),
                new Fixture("redistributed duplicates", "UInt8", "010102", "010202", false),
                new Fixture("integer", "UInt64", "01e40b5402000000", "02e40b5402000000", false),
                new Fixture("nanosecond", "DateTime64(9, 'UTC')", "155939655279c317", "165939655279c317", false),
                new Fixture("integer ticks", "Int64", "155939655279c317", "165939655279c317", false),
                new Fixture("numeric string", "String", "03303031", "0131", false),
                new Fixture("trailing zero", "String", "03312e30", "0131", false),
                new Fixture("binary string", "String", "01ff", "01fe", false),
                new Fixture("SQL NULL vs literal", "Nullable(String)", "01", "00025c4e", false),
                new Fixture("decimal scale", new Result(List.of("Decimal(9, 2)"), "64000000"),
                        new Result(List.of("Decimal(9, 3)"), "e8030000"), false),
                new Fixture("empty result schema", new Result(List.of("UInt8"), ""), new Result(List.of("Int8"), ""),
                        false),
                new Fixture("missing column", new Result(List.of("UInt8", "String"), "010141"),
                        new Result(List.of("UInt8"), "01"), false),
                new Fixture("second column", new Result(List.of("UInt8", "String"), "010141"),
                        new Result(List.of("UInt8", "String"), "010142"), false));
    }

    static Stream<Fixture> edgeCases() {
        return Stream.of(new Fixture("empty results", "UInt8", "", "", true),
                new Fixture("empty vs nonempty", "UInt8", "", "01", false),
                new Fixture("empty string vs NULL", "Nullable(String)", "0000", "01", false),
                new Fixture("nullable reordered", "Nullable(String)", "01000000025c4e", "00025c4e010000", true),
                new Fixture("adjacent decimals", "Decimal(18, 8)", "4eefb8a3ee586002", "4fefb8a3ee586002", false),
                new Fixture("variable length prefix", "String", "8001" + "61".repeat(128),
                        "8001" + "61".repeat(127) + "62", false),
                new Fixture("low cardinality", "LowCardinality(Nullable(String))", "01000161", "00016101", true),
                new Fixture("UInt256", "UInt256", "ff".repeat(32), "fe" + "ff".repeat(31), false),
                new Fixture("time zone", new Result(List.of("DateTime64(9, 'UTC')"), "155939655279c317"),
                        new Result(List.of("DateTime64(9, 'Europe/Paris')"), "155939655279c317"), false),
                new Fixture("signed zero", "Float64", "0000000000000000", "0000000000000080", false),
                new Fixture("infinities", "Float64", "000000000000f07f", "000000000000f0ff", false),
                new Fixture("same NaN", "Float32", "0100c07f", "0100c07f", true),
                new Fixture("NaN payload", "Float32", "0100c07f", "0200c07f", false),
                new Fixture("one ULP", "Float32", "0000803f", "0100803f", false),
                new Fixture("unsigned overflow", "UInt64", "ffffffffffffffff", "feffffffffffffff", false),
                new Fixture("fixed string", "FixedString(3)", "410000", "410020", false),
                new Fixture("tuple boundary", "Tuple(String, String)", "0161026263", "0261620163", false),
                new Fixture("nested NULL", "Array(Nullable(String))", "02010000", "02000001", false),
                new Fixture("nested reordering", "Array(UInt8)", "020102", "020201", false),
                new Fixture("duplicate map keys", "Map(String, UInt8)", "02016101016102", "02016103016102", false));
    }

    private enum Check {
        BAG, ORDERED, INCOMPLETE
    }

    @TestFactory
    Stream<DynamicTest> keyConditionThroughClientV2() {
        return fixtures().map(f -> DynamicTest.dynamicTest(f.name(), () -> check(f, Check.BAG)));
    }

    @TestFactory
    Stream<DynamicTest> keyConditionEdgeCases() {
        return edgeCases().map(f -> DynamicTest.dynamicTest(f.name(), () -> check(f, Check.BAG)));
    }

    @TestFactory
    Stream<DynamicTest> incompleteProviderResults() {
        Result valid = new Result(List.of("UInt8"), "01");
        return Stream
                .of(new Result(List.of(""), ""), new Result(List.of("Dynamic"), ""),
                        new Result(List.of("UInt64"), "ff"))
                .map(invalid -> DynamicTest.dynamicTest(invalid.toString(),
                        () -> check(new Fixture("incomplete", valid, invalid, false), Check.INCOMPLETE)));
    }

    @Test
    void orderedReadThroughClientV2() throws Exception {
        check(new Fixture("permutation under total order", "UInt8", "0102", "0201", false), Check.ORDERED);
    }

    private static void check(Fixture fixture, Check check) throws Exception {
        boolean ordered = check == Check.ORDERED;
        var requests = new ConcurrentLinkedQueue<String>();
        var replies = new ConcurrentLinkedQueue<>(List.of(fixture.left.binary(), fixture.right.binary()));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] response = replies.remove();
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try (var transport = new ClickHouseClientV2Transport("127.0.0.1", server.getAddress().getPort(), "default", "",
                "default", Map.of(), 2000, 2000)) {
            var state = state(transport, fixture.left.types);
            if (ordered) {
                state.setRandomly(new Randomly(40L));
            }
            TestOracle<ClickHouseGlobalState> oracle = ordered ? new ClickHouseReadInOrderToggleOracle(state)
                    : new ClickHouseKeyConditionOracle(state);
            if (check == Check.INCOMPLETE) {
                assertThrows(IncompleteComparison.class, oracle::check);
            } else if (fixture.equal) {
                oracle.check();
            } else {
                AssertionError difference = assertThrows(AssertionError.class, oracle::check);
                assertTrue(difference.getMessage().contains(ordered ? "ORDERED mismatch" : "BAG mismatch"),
                        difference::getMessage);
            }
            assertEquals(2, requests.size());
            for (String request : requests) {
                assertTrue(request.contains("FORMAT RowBinaryWithNamesAndTypes"), request);
                if (ordered) {
                    assertTrue(request.contains("ORDER BY") && !request.contains("toString"), request);
                }
                String projection = request.substring(0, request.indexOf(" FROM "));
                for (int i = 0; i < fixture.left.types.size(); i++) {
                    assertTrue(projection.contains("c" + i), request);
                }
            }
        } finally {
            server.stop(0);
        }
    }

    private static ClickHouseGlobalState state(ClickHouseTransport transport, List<String> types) {
        List<ClickHouseColumn> columns = new ArrayList<>();
        for (String type : types) {
            columns.add(
                    new ClickHouseColumn("c" + columns.size(), new ClickHouseLancerDataType(type), false, false, null));
        }
        ClickHouseTable table = new ClickHouseTable("t", columns, List.of(), false, "MergeTree");
        columns.forEach(column -> column.setTable(table));
        var state = new ClickHouseGlobalState() {
            @Override
            public ClickHouseSchema getSchema() {
                return new ClickHouseSchema(List.of(table));
            }
        };
        state.setState(new ClickHouseProvider().getStateToReproduce("default"));
        state.getState().createLocalState();
        state.setConnection(new SQLConnection(new ClickHouseTransportConnection(transport)));
        state.setMainOptions(new MainOptions() {
            @Override
            public boolean logEachSelect() {
                return false;
            }
        });
        var options = new ClickHouseOptions();
        options.indexHintEmission = false;
        state.setDbmsSpecificOptions(options);
        state.setClickHouseOptions(options);
        state.setRandomly(new Randomly(42L));
        return state;
    }
}
