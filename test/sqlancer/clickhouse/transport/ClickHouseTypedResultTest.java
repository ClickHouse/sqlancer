package sqlancer.clickhouse.transport;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import sqlancer.clickhouse.transport.ClickHouseTypedProviderTest.Result;
import sqlancer.clickhouse.transport.ClickHouseTypedResult.IncompleteComparison;
import sqlancer.clickhouse.transport.ClickHouseTypedResult.Relation;

class ClickHouseTypedResultTest {

    private static ClickHouseTypedResult parse(Result result) throws IOException {
        return ClickHouseTypedResult.parse("SELECT fixture", new ByteArrayInputStream(result.binary()));
    }

    @TestFactory
    Stream<DynamicTest> compareDirectly() {
        return Stream.concat(ClickHouseTypedProviderTest.fixtures(), ClickHouseTypedProviderTest.edgeCases())
                .map(f -> DynamicTest.dynamicTest(f.name(), () -> {
                    var left = parse(f.left());
                    var right = parse(f.right());
                    if (f.equal()) {
                        left.assertMatches(right, Relation.BAG);
                    } else {
                        assertThrows(AssertionError.class, () -> left.assertMatches(right, Relation.BAG));
                    }
                }));
    }

    @Test
    void multiplicitiesAndFirstDelta() throws IOException {
        var left = parse(new Result(List.of("UInt8"), "010102"));
        var right = parse(new Result(List.of("UInt8"), "010202"));
        var difference = assertThrows(AssertionError.class, () -> left.assertMatches(right, Relation.BAG));
        assertTrue(difference.getMessage().contains("[UInt8:0x01] counts 2 vs 1, [UInt8:0x02] counts 1 vs 2"));
        left.assertMatches(right, Relation.DISTINCT);
        assertThrows(AssertionError.class, () -> left.assertMatches(right, Relation.SUBBAG));
        var subset = parse(new Result(List.of("UInt8"), "0201"));
        subset.assertMatches(left, Relation.SUBBAG);
        subset.assertMatches(right, Relation.SUBBAG);
    }

    @Test
    void orderOnlyWhenRequested() throws IOException {
        var left = parse(new Result(List.of("UInt8", "String"), "010161010162"));
        var right = parse(new Result(List.of("UInt8", "String"), "010162010161"));
        left.assertMatches(right, Relation.BAG);
        left.assertMatches(left, Relation.ORDERED);
        var difference = assertThrows(AssertionError.class, () -> left.assertMatches(right, Relation.ORDERED));
        assertTrue(
                difference.getMessage().contains("row 1: [UInt8:0x01, String:0x0161] vs [UInt8:0x01, String:0x0162]"));
        var shorter = parse(new Result(List.of("UInt8", "String"), "010161"));
        assertThrows(AssertionError.class, () -> left.assertMatches(shorter, Relation.ORDERED));
    }

    @Test
    void incompleteResultsAreNeverMatches() {
        for (var invalid : List.of(new Result(List.of(), ""), new Result(List.of(""), ""),
                new Result(List.of("Dynamic"), ""), new Result(List.of("Array(Variant(UInt8, String))"), ""),
                new Result(List.of("Nullable(String)"), "0200"), new Result(List.of("UInt64"), "ff"),
                new Result(List.of("String"), "0341"), new Result(List.of("UInt8", "UInt8"), "01"))) {
            assertThrows(IncompleteComparison.class, () -> parse(invalid), invalid::toString);
        }
    }
}
