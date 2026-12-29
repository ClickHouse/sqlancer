package sqlancer.clickhouse.oracle.tlp;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import sqlancer.ComparatorHelper;
import sqlancer.Randomly;
import sqlancer.clickhouse.ClickHouseErrors;
import sqlancer.clickhouse.ClickHouseProvider;
import sqlancer.clickhouse.ClickHouseVisitor;
import sqlancer.clickhouse.ast.ClickHouseAggregate;
import sqlancer.clickhouse.ast.ClickHouseAliasOperation;
import sqlancer.clickhouse.ast.ClickHouseRawText;

public class ClickHouseTLPAggregateOracle extends ClickHouseTLPBase {

    public ClickHouseTLPAggregateOracle(ClickHouseProvider.ClickHouseGlobalState state) {
        super(state);
        ClickHouseErrors.addExpectedExpressionErrors(errors);
    }

    @Override
    public void check() throws SQLException {
        super.check();
        ClickHouseAggregate.ClickHouseAggregateFunction windowFunction = Randomly.fromOptions(
                ClickHouseAggregate.ClickHouseAggregateFunction.MIN,
                ClickHouseAggregate.ClickHouseAggregateFunction.MAX,
                ClickHouseAggregate.ClickHouseAggregateFunction.SUM);

        ClickHouseAggregate aggregate = new ClickHouseAggregate(gen.generateExpressionWithColumns(columns, 6),
                windowFunction);
        select.setFetchColumns(Arrays.asList(aggregate));

        String originalQuery = ClickHouseVisitor.asString(select);
        originalQuery += " SETTINGS aggregate_functions_null_for_empty = 1";

        select.setFetchColumns(Arrays.asList(new ClickHouseAliasOperation(aggregate, "aggr")));

        select.setWhereClause(predicate);

        String metamorphicText = "SELECT " + aggregate.getFunc().toString() + "(aggr) FROM (";
        metamorphicText += ClickHouseVisitor.asString(select) + " UNION ALL ";
        select.setWhereClause(negatedPredicate);
        metamorphicText += ClickHouseVisitor.asString(select) + " UNION ALL ";
        select.setWhereClause(isNullPredicate);
        metamorphicText += ClickHouseVisitor.asString(select);
        metamorphicText += ")";
        metamorphicText += " SETTINGS aggregate_functions_null_for_empty = 1";
        List<String> firstResult = ComparatorHelper.getResultSetFirstColumnAsString(originalQuery, errors, state);

        List<String> secondResult = ComparatorHelper.getResultSetFirstColumnAsString(metamorphicText, errors, state);

        state.getState().getLocalState()
                .log("--" + originalQuery + "\n--" + metamorphicText + "\n-- " + firstResult + "\n-- " + secondResult
                        + "\n--first size " + firstResult.size() + "\n--second size " + secondResult.size());

        if (windowFunction == ClickHouseAggregate.ClickHouseAggregateFunction.SUM && !firstResult.equals(secondResult)
                && differsOnlyByRoundingError(aggregate, firstResult, secondResult)) {
            return;
        }

        ComparatorHelper.assumeResultSetsAreEqual(firstResult, secondResult, originalQuery,
                Collections.singletonList(metamorphicText), state,
                ComparatorHelper.ComparisonMode.ULP_TOLERANT_MULTISET);
    }

    private boolean differsOnlyByRoundingError(ClickHouseAggregate sum, List<String> result,
            List<String> partitionedResult) throws SQLException {
        if (result.size() != 1 || partitionedResult.size() != 1) {
            return false;
        }
        String argument = ClickHouseVisitor.asString(sum.getExpr());
        String difference = "abs(toFloat64OrNull('" + result.get(0) + "') - toFloat64OrNull('"
                + partitionedResult.get(0) + "'))";
        String roundingErrorBound = "count(" + argument + ") * pow(2, -52) * sum(abs(toFloat64(" + argument + ")))";
        select.setWhereClause(null);
        select.setFetchColumns(Arrays.asList(
                new ClickHouseRawText("toTypeName(" + ClickHouseVisitor.asString(sum) + ") LIKE '%Float%' AND isFinite("
                        + difference + ") AND " + difference + " <= " + roundingErrorBound)));
        return ComparatorHelper.getResultSetFirstColumnAsString(ClickHouseVisitor.asString(select), errors, state)
                .equals(List.of("1"));
    }

}
